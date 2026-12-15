package monster.mycontact.android.sync

import org.json.JSONArray
import org.json.JSONObject

/**
 * Own contacts (docs/sharing-model.md §7.7): matching, merging and conflict handling. The same rules are in the web
 * client (src/composables/ownContacts.js); keep them in step.
 */
object OwnMerge {

    private val LISTS = listOf("p", "m", "a", "w", "o", "e", "sm", "im", "ba", "pa", monster.mycontact.android.e2e.PublicKeys.LIST, "lg", "bk", "tx", "rl", "wl", "sz")
    private val FIELDS = listOf("n", "nk", "nt", "lk", "raw", "ph", "rh") + LISTS

    /** Digits without "00" or a leading trunk "0": "+49 40 5550" -> "49405550", "040 5550" -> "405550". */
    fun phoneKey(number: String?): String? {
        val digits = (number ?: "").filter { it.isDigit() }.removePrefix("00").removePrefix("0")
        return digits.takeIf { it.length >= 6 }
    }

    /** Same number: the shorter one (at least 6 digits) ends the longer one, so the country code may be missing. */
    fun samePhone(a: String?, b: String?): Boolean {
        val x = phoneKey(a) ?: return false
        val y = phoneKey(b) ?: return false
        return if (x.length >= y.length) x.endsWith(y) else y.endsWith(x)
    }

    fun mailKey(address: String?): String? = address?.trim()?.lowercase()?.takeIf { it.contains('@') }

    private fun JSONArray?.objs(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private class Reach(val phones: List<String>, val mails: List<String>)

    private fun reach(c: JSONObject): Reach {
        val cp = c.optJSONArray("cp").objs()
        val phones = (c.optJSONArray("p").objs().map { it.optString("n") } + cp.map { it.optString("p") }).filter { phoneKey(it) != null }
        val mails = (c.optJSONArray("m").objs().map { it.optString("a") } + cp.map { it.optString("m") }).mapNotNull { mailKey(it) }
        return Reach(phones, mails)
    }

    /** True if the two contacts share a phone number or mail address. */
    fun matches(a: JSONObject, b: JSONObject): Boolean {
        val x = reach(a)
        val y = reach(b)
        return x.mails.any { it in y.mails } || x.phones.any { p -> y.phones.any { samePhone(p, it) } }
    }

    private fun norm(v: String?) = (v ?: "").trim().lowercase()

    private fun entryKey(list: String, e: JSONObject): String = when (list) {
        "m" -> mailKey(e.optString("a")) ?: e.optString("a")
        "a" -> listOf("s", "pc", "c").joinToString("|") { norm(e.optString(it)) }
        "w" -> norm(e.optString("u")).removePrefix("https://").removePrefix("http://").removeSuffix("/")
        "o" -> norm(e.optString("c"))
        // one birthday; other dates are the same with the same type, label and day
        "e" -> if (e.optString("t") == "Birthday") "Birthday" else listOf("t", "l", "d").joinToString("|") { e.optString(it) }
        "sm" -> norm(e.optString("u"))
        "im" -> e.optString("t") + "|" + norm(e.optString("h"))
        "ba" -> monster.mycontact.android.e2e.Contact.normalizeIban(e.optString("ib")).ifEmpty { e.toString() }
        "pa" -> e.optString("t") + "|" + norm(e.optString("v"))
        // a key is the same key by its fingerprint
        monster.mycontact.android.e2e.PublicKeys.LIST -> monster.mycontact.android.e2e.PublicKeys.normalizeFp(e.optString("fp")).ifEmpty { e.toString() }
        // docs/profile-more-draft.md: languages by code, links by address, identifiers by type and value, relations by
        // type, label and name, sizes by type and label
        "lg" -> e.optString("c").lowercase()
        "bk", "wl" -> norm(e.optString("u"))
        "tx" -> e.optString("t") + "|" + monster.mycontact.android.e2e.Contact.normalizeVat(e.optString("v"))
        "rl" -> listOf(e.optString("t"), e.optString("l"), norm(e.optString("nm"))).joinToString("|")
        "sz" -> e.optString("t") + "|" + e.optString("l")
        else -> e.toString()
    }

    private fun contains(list: String, entries: List<JSONObject>, e: JSONObject): Boolean =
        if (list == "p") entries.any { samePhone(it.optString("n"), e.optString("n")) || it.optString("n") == e.optString("n") }
        else entries.any { entryKey(list, it) == entryKey(list, e) }

    private fun copy(o: JSONObject) = JSONObject(o.toString())

    /** Adds to target what only extra has: missing name parts, nickname, entries; notes are joined. */
    fun mergeInto(target: JSONObject, extra: JSONObject): JSONObject {
        val out = copy(target)
        val n = out.optJSONObject("n") ?: JSONObject()
        extra.optJSONObject("n")?.let { en -> en.keys().forEach { k -> if (n.optString(k).isEmpty()) n.put(k, en.optString(k)) } }
        if (n.length() > 0) out.put("n", n)
        if (out.optString("nk").isEmpty() && extra.optString("nk").isNotEmpty()) out.put("nk", extra.optString("nk"))
        if (!out.has("rh") && extra.has("rh")) out.put("rh", extra.get("rh"))
        if (!out.has("ph") && extra.has("ph") && !out.has("lk")) out.put("ph", extra.get("ph"))
        // the image of a vCard being imported (Vcard.parseVcards): stored by the save if the contact has no photo
        if (!out.has("ph") && !out.has("photo") && extra.has("photo") && !out.has("lk")) out.put("photo", extra.get("photo"))
        val note = extra.optString("nt")
        if (note.isNotEmpty() && !out.optString("nt").contains(note)) out.put("nt", listOf(out.optString("nt"), note).filter { it.isNotEmpty() }.joinToString("\n\n").take(4000))
        for (list in LISTS) {
            val entries = out.optJSONArray(list).objs().toMutableList()
            for (e in extra.optJSONArray(list).objs()) if (!contains(list, entries, e)) entries += e
            if (entries.isNotEmpty()) out.put(list, JSONArray(entries))
        }
        val raw = LinkedHashSet<String>()
        out.optJSONArray("raw")?.let { r -> for (i in 0 until r.length()) raw += r.optString(i) }
        extra.optJSONArray("raw")?.let { r -> for (i in 0 until r.length()) raw += r.optString(i) }
        if (raw.isNotEmpty()) out.put("raw", JSONArray(raw.toList()))
        return out
    }

    /** What an own contact adds to a received one: entries the shared data does not have, nickname and note. */
    fun withoutShared(own: JSONObject, shared: JSONObject): JSONObject {
        val out = copy(own)
        out.remove("n")
        if (shared.has("rh")) out.remove("rh")
        val cp = shared.optJSONArray("cp").objs()
        for (list in LISTS) {
            val have = shared.optJSONArray(list).objs().toMutableList()
            if (list == "p") cp.filter { it.optString("p").isNotEmpty() }.forEach { have += JSONObject().put("n", it.optString("p")) }
            if (list == "m") cp.filter { it.optString("m").isNotEmpty() }.forEach { have += JSONObject().put("a", it.optString("m")) }
            val rest = out.optJSONArray(list).objs().filterNot { contains(list, have, it) }
            if (rest.isEmpty()) out.remove(list) else out.put(list, JSONArray(rest))
        }
        return out
    }

    fun hasOwnData(c: JSONObject): Boolean =
        c.optString("nk").isNotEmpty() || c.optString("nt").isNotEmpty() || c.has("rh") || LISTS.any { (c.optJSONArray(it)?.length() ?: 0) > 0 } ||
            (c.optJSONArray("raw")?.length() ?: 0) > 0

    private fun same(a: Any?, b: Any?): Boolean = canonical(a) == canonical(b)

    /** JSON with sorted keys, so field order does not count as a change. */
    private fun canonical(v: Any?): String = when (v) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> v.keys().asSequence().sorted().joinToString(",", "{", "}") { "\"$it\":" + canonical(v.opt(it)) }
        is JSONArray -> (0 until v.length()).joinToString(",", "[", "]") { canonical(v.opt(it)) }
        is String -> JSONObject.quote(v)
        else -> v.toString()
    }

    private fun describe(field: String, value: Any?): String = when {
        value == null || value == JSONObject.NULL -> "–"
        field == "n" && value is JSONObject -> listOf("p", "g", "m", "f", "s", "c").mapNotNull { value.optString(it).ifEmpty { null } }.joinToString(" ")
        value is JSONArray -> (0 until value.length()).joinToString("; ") { i ->
            when (val e = value.opt(i)) {
                is JSONObject -> e.keys().asSequence().mapNotNull { k -> (e.opt(k) as? String)?.ifEmpty { null } }.joinToString(" ")
                else -> e.toString()
            }
        }
        else -> value.toString()
    }

    /**
     * Three-way merge after a lost compare-and-set: base = what this side started from, mine = its result, theirs =
     * what is stored now. Changed on one side only: that side; on both: mine wins (the later write) and theirs is kept
     * in the note, so nothing is lost silently.
     */
    fun threeWay(base: JSONObject, mine: JSONObject, theirs: JSONObject, label: String): JSONObject {
        val out = JSONObject()
        val kept = ArrayList<String>()
        for (f in FIELDS) {
            val b = base.opt(f)
            val m = mine.opt(f)
            val t = theirs.opt(f)
            val value = when {
                same(m, b) -> t
                same(t, b) || same(t, m) -> m
                else -> {
                    // a photo: mine (the one replaced is deleted by the save)
                    if (f == "ph") Unit
                    else if (f != "nt") kept += describe(f, t)
                    else if (t is String && t.isNotEmpty() && !(m as? String ?: "").contains(t)) kept += t
                    m
                }
            }
            if (value != null && value != JSONObject.NULL) out.put(f, value)
        }
        if (kept.isNotEmpty()) out.put("nt", listOf(out.optString("nt"), "$label: ${kept.joinToString("; ")}").filter { it.isNotEmpty() }.joinToString("\n\n").take(4000))
        return out
    }
}
