package monster.mycontact.proxy

import monster.mycontact.android.e2e.B64
import monster.mycontact.android.e2e.Ctx
import monster.mycontact.android.e2e.Json
import monster.mycontact.android.e2e.Lists
import monster.mycontact.android.e2e.Log
import monster.mycontact.crypto.Aead
import monster.mycontact.crypto.Tokens
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Shared phonebooks the account is a member of (e2e-spec §7.9), read only: the member's key (in a box signed by one of
 * the phonebook's managers, as the app's Phonebooks.openAsMember checks it), the settings and the members' parts, merged
 * as the server and the web merge them for display (Phonebooks.merged / phonebooks.js merged). The app's Phonebooks
 * keeps its reading private and writes as it reads (my part, upkeep), so the reading is ported here, unchanged in its
 * checks.
 */
object PhonebookReader {
    private const val TAG = "proxy.Phonebooks"

    class Merged(val uid: String, val contact: JSONObject)

    class Book(val id: String, val name: String, val entries: List<Merged>)

    private fun s(v: Any?): String = if (v == null || v == JSONObject.NULL) "" else v.toString()

    /** As the app's Phonebooks.cleanName: control characters out, trimmed, at most 64 characters; else null. */
    fun cleanName(value: Any?, max: Int = MAX_NAME): String? {
        val t = (value as? String)?.replace(CONTROL, "")?.trim() ?: return null
        return if (t.isEmpty() || t.length > max) null else t
    }

    private const val MAX_NAME = 64
    private val CONTROL = Regex("[\\u0000-\\u001f\\u007f-\\u009f]")

    /** The active phonebooks of the list, opened; one that does not open is left out (logged). */
    fun read(c: Ctx, list: JSONObject): List<Book> {
        val active = Lists.arr(list, "pb").filter { it.optString("st") == "active" }
        if (active.isEmpty()) return emptyList()
        val rows = Json.objects(c.v2("phonebooks/get", JSONObject().put("ids", Json.array(active.map { s(it.opt("id")) }))).optJSONArray("phonebooks"))
            .associateBy { s(it.opt("id")) }
        val out = ArrayList<Book>()
        for (entry in active) {
            val id = s(entry.opt("id"))
            try {
                val opened = openAsMember(c, list, entry, rows[id]) ?: continue
                val parts = Json.objects(c.v2("phonebooks/parts/get", JSONObject().put("id", id)).optJSONArray("parts")).mapNotNull { row ->
                    try {
                        Part(row.getString("part"), s(row.opt("updated")),
                            Lists.parse(Aead.open(opened.key, B64.dec(row.getString("data")), Tokens.phonebookPartAad(id, row.getString("part")))))
                    } catch (e: Exception) {
                        null // sealed with an older key, until its member is present again
                    }
                }
                out.add(Book(id, cleanName(opened.settings.opt("n")) ?: "Phonebook", merged(opened.settings, parts)))
            } catch (e: Exception) {
                Log.w(TAG, "A phonebook does not open", e)
            }
        }
        return out
    }

    private class Opened(val key: ByteArray, val settings: JSONObject)

    /**
     * The members of the settings that count as signers of my key (as the app's Phonebooks.signerCandidates): managers I know, i.e.
     * in entry.mk (the managers my list saw), the one who invited me (entry.by), or me. An entry without mk does not
     * let any member the server names as manager sign (security review of the local proxy).
     */
    internal fun signerCandidates(entry: JSONObject, members: List<JSONObject>, userId: String): List<JSONObject> {
        val known = (Json.strings(entry.optJSONArray("mk")) + listOf(s(entry.opt("by")), userId)).filter { it.isNotEmpty() }.toSet()
        return members.filter { it.optBoolean("mg") && s(it.opt("u")) in known }
    }


    /** As the app's Phonebooks.openAsMember: my key must come from one of its managers (or from me). */
    private fun openAsMember(c: Ctx, list: JSONObject, entry: JSONObject, row: JSONObject?): Opened? {
        val slot = s(entry.opt("s"))
        if (row == null || slot.isEmpty()) return null
        val wrap = Json.str(row.optJSONObject("keys"), "m:$slot") ?: return null
        val id = row.getString("id")
        val context = "pb-member:$id:$slot"
        val box = Lists.openBox(c, list, context, B64.dec(wrap))
        val key = box.opened.plaintext()
        val settings = Lists.parse(Aead.open(key, B64.dec(row.getString("data")), Tokens.phonebookAad(id)))
        val members = Json.objects(settings.optJSONArray("m"))
        val mine = members.firstOrNull { s(it.opt("s")) == slot }
        if (mine == null || s(mine.opt("u")) != c.userId) return null
        if (box.opened.signed()) {
            val candidates = signerCandidates(entry, members, c.userId)
            val found = Lists.bundles(c, list, candidates.map { s(it.opt("u")) })
            val myBundles = Lists.myIdentities(list, c.keys.identity).map { it.bundle() }
            var signer: String? = null
            loop@ for (m in candidates) {
                val u = s(m.opt("u"))
                val signers = if (u == c.userId) myBundles else listOfNotNull(found[u]?.takeIf { !it.changed }?.bundle)
                for (bundle in signers) {
                    try {
                        box.opened.verifiedBy(bundle, context, box.fp)
                        signer = u
                        break@loop
                    } catch (e: Exception) {
                        // someone else
                    }
                }
            }
            if (signer == null) throw SecurityException("the key of phonebook $id is not from one of its managers")
        } else if (entry.has("sg")) {
            throw SecurityException("the key of phonebook $id is not signed")
        }
        return Opened(key, settings)
    }

    class Part(val id: String, val updated: String, val data: JSONObject)

    private fun digits(number: String): String {
        val d = number.filter { it in '0'..'9' }
        return if (d.length > 9) d.substring(d.length - 9) else d
    }

    private fun mailOf(m: JSONObject): String = s(m.opt("a")).ifEmpty { s(m.opt("e")) }

    fun uid(key: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return "mycontact-pb-" + hash.copyOf(12).joinToString("") { "%02x".format(it) }
    }

    private class G(val key: String, val contact: JSONObject, val parts: LinkedHashSet<String>) {
        var merged: G? = null
        fun root(): G {
            var g = this
            while (g.merged != null) g = g.merged!!
            return g
        }
    }

    private fun union(into: JSONArray, from: JSONArray?, keyOf: (Any?) -> String) {
        val have = (0 until into.length()).map { keyOf(into.opt(it)) }.toMutableSet()
        for (i in 0 until (from?.length() ?: 0)) {
            val x = from!!.opt(i)
            if (have.add(keyOf(x))) into.put(Json.copyAny(x))
        }
    }

    /**
     * The merged phonebook (the server's Phonebooks.merged): a contact received from the same owner by several members
     * once (the newest part wins); same number or mail address: one entry with all numbers. With labels on, an entry
     * gets the labels of the members it came from, unless every member has it.
     */
    fun merged(settings: JSONObject, parts: List<Part>): List<Merged> {
        val labelOfPart = Json.objects(settings.optJSONArray("m")).associate { s(it.opt("p")) to (cleanName(it.opt("l")) ?: "") }
        val opened = parts.filter { it.id in labelOfPart }.sortedByDescending { it.updated }
        val byOwner = HashMap<String, G>()
        val all = ArrayList<G>()
        for (p in opened) {
            for (e in Json.objects(p.data.optJSONArray("e"))) {
                val k = s(e.opt("k"))
                if (k.startsWith("r-") && byOwner.containsKey(k)) {
                    byOwner.getValue(k).parts.add(p.id)
                    continue
                }
                // what members contribute is checked as received views are, tolerantly (security review 2026-12-15)
                val contact = monster.mycontact.android.e2e.Contact.cleanPhonebookEntry(e.opt("c")) ?: continue
                val g = G(if (k.startsWith("r-")) k else p.id + ":" + k, contact, linkedSetOf(p.id))
                all.add(g)
                if (k.startsWith("r-")) byOwner[k] = g
            }
        }
        val seen = HashMap<String, G>()
        for (g in all) {
            val keys = ArrayList<String>()
            for (p in Json.objects(g.contact.optJSONArray("p"))) digits(s(p.opt("n"))).takeIf { it.length >= 6 }?.let { keys.add("p:$it") }
            for (m in Json.objects(g.contact.optJSONArray("e"))) mailOf(m).trim().lowercase().takeIf { it.isNotEmpty() }?.let { keys.add("e:$it") }
            for (k in keys) {
                val other = seen[k]
                if (other == null) seen[k] = g else if (other.root() !== g.root()) g.root().merged = other.root()
            }
        }
        val groups = LinkedHashMap<G, MutableList<G>>()
        for (g in all) groups.getOrPut(g.root()) { ArrayList() }.add(g)
        val labels = settings.optBoolean("lb")
        val result = ArrayList<Merged>()
        for ((r, list) in groups) {
            val c = Json.copy(r.contact)
            val from = LinkedHashSet<String>()
            var first = r.key
            for (g in list) {
                from.addAll(g.parts)
                if (g.key < first) first = g.key
                if (g === r) continue
                fun arr(f: String) = c.optJSONArray(f) ?: JSONArray().also { c.put(f, it) }
                union(arr("p"), g.contact.optJSONArray("p")) { digits(s((it as? JSONObject)?.opt("n"))) }
                union(arr("e"), g.contact.optJSONArray("e")) { (it as? JSONObject)?.let { m -> mailOf(m).lowercase() } ?: "" }
                union(arr("cp"), g.contact.optJSONArray("cp")) { Json.canonical(it) }
            }
            for (f in listOf("p", "e", "cp")) if (c.optJSONArray(f)?.length() == 0) c.remove(f)
            if (labels && from.size < labelOfPart.size) {
                val names = from.map { labelOfPart[it].orEmpty() }.filter { it.isNotBlank() }.distinct()
                if (names.isNotEmpty()) label(c, names.joinToString(", "))
            }
            result.add(Merged(uid(first), c))
        }
        return result.sortedBy { VCards.displayName(it.contact).lowercase() }
    }

    private fun label(c: JSONObject, labels: String) {
        val n = c.optJSONObject("n") ?: JSONObject().also { c.put("n", it) }
        val suffix = " ($labels)"
        for (f in listOf("c", "f", "g")) {
            if (s(n.opt(f)).isNotBlank()) {
                n.put(f, s(n.opt(f)).trim() + suffix)
                return
            }
        }
        if (s(c.opt("nk")).isNotBlank()) c.put("nk", s(c.opt("nk")).trim() + suffix)
    }
}
