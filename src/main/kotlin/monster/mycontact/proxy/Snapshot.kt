package monster.mycontact.proxy

import monster.mycontact.android.e2e.B64
import monster.mycontact.android.e2e.Json
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** An address book served: one of the account's (list ab, kind "book") or a shared phonebook ("phonebook"). */
class AddressBook(val id: String, val name: String, val kind: String) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("n", name).put("k", kind)

    companion object {
        fun fromJson(o: JSONObject) = AddressBook(o.getString("id"), o.optString("n"), o.optString("k", "book"))

        /** Collection ids go into paths and DNs: address book UUIDs, "pb-" + a phonebook's UUID. */
        val ID = Regex("^[A-Za-z0-9-]{1,64}$")
    }
}

/**
 * One contact as served: [name] its file name in the collections ("r-<owner>.vcf", "o-<id>.vcf", "me.vcf",
 * "<uid>.vcf" in a phonebook), the contact (API format, ready to render), its photo (an id of [Snapshot.photos]), the
 * collections it is in and its categories (the names of its address books).
 */
class Card(val name: String, val uid: String, val contact: JSONObject, val photo: String?, val collections: List<String>, val categories: List<String>) {
    /** Changes with everything that goes into the vCard. */
    val etag: String by lazy {
        val text = Json.canonical(contact) + "\n" + (photo ?: "") + "\n" + categories.joinToString("\n")
        "\"" + MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).copyOf(9).let { B64.url(it) } + "\""
    }

    fun toJson(): JSONObject = JSONObject().put("name", name).put("uid", uid).put("c", contact).put("ph", photo ?: JSONObject.NULL)
        .put("in", Json.array(collections)).put("cat", Json.array(categories))

    companion object {
        fun fromJson(o: JSONObject) = Card(o.getString("name"), o.getString("uid"), o.getJSONObject("c"), Json.str(o, "ph"),
            Json.strings(o.optJSONArray("in")), Json.strings(o.optJSONArray("cat")))
    }
}

/** What the proxy serves, opened: the state of one sync. Immutable once made. */
class Snapshot(
    val at: Long,
    val userId: String,
    /** The account's display name (its own card's). */
    val title: String,
    val collections: List<AddressBook>,
    val cards: List<Card>,
    /** Photo id → its type and bytes. */
    val photos: Map<String, VCards.Photo>,
    /** Pinned key fingerprints the proxy learnt (user id → fp), kept for the next sync (local-proxy-draft.md §4). */
    val pins: Map<String, String>,
    /** What did not open in this sync (shown on the status page). */
    val problems: List<String> = emptyList(),
) {
    fun collection(id: String) = collections.firstOrNull { it.id == id }

    fun cardsIn(collection: String): List<Card> = cards.filter { collection in it.collections }

    fun photoOf(card: Card): VCards.Photo? = card.photo?.let { photos[it] }

    fun toJson(): JSONObject {
        val ph = JSONObject()
        for ((id, p) in photos) ph.put(id, JSONObject().put("t", p.type).put("d", B64.enc(p.data)))
        return JSONObject().put("at", at).put("user", userId).put("title", title)
            .put("collections", JSONArray(collections.map { it.toJson() })).put("cards", JSONArray(cards.map { it.toJson() }))
            .put("photos", ph).put("pins", JSONObject(pins)).put("problems", Json.array(problems))
    }

    companion object {
        fun fromJson(o: JSONObject): Snapshot {
            val ph = o.optJSONObject("photos") ?: JSONObject()
            val photos = LinkedHashMap<String, VCards.Photo>()
            for (id in ph.keySet()) ph.optJSONObject(id)?.let { photos[id] = VCards.Photo(B64.dec(it.getString("d")), it.optString("t", "image/jpeg")) }
            val pins = LinkedHashMap<String, String>()
            o.optJSONObject("pins")?.let { p -> for (k in p.keySet()) Json.str(p, k)?.let { pins[k] = it } }
            return Snapshot(o.getLong("at"), o.getString("user"), o.optString("title"),
                Json.objects(o.optJSONArray("collections")).map { AddressBook.fromJson(it) },
                Json.objects(o.optJSONArray("cards")).map { Card.fromJson(it) }, photos, pins, Json.strings(o.optJSONArray("problems")))
        }
    }
}

/**
 * The proxy's own sync tokens (RFC 6578): a counter that rises with every change it sees between two snapshots, and
 * per collection the counter at which each card last changed or went. A token older than what is kept (or from another
 * epoch: a new state folder, another account) is refused, and the client loads the collection again.
 */
class ChangeLog(val epoch: String, private var seq: Long, private var floor: Long, private val cols: MutableMap<String, Col>) {

    class Col(val cards: MutableMap<String, Pair<String, Long>>, val gone: MutableMap<String, Long>)

    @Synchronized
    fun token(): String = "$PREFIX$epoch-$seq"

    /** Takes in a new snapshot: what changed gets the next counter. True if anything changed. */
    @Synchronized
    fun advance(s: Snapshot, now: Long = System.currentTimeMillis()): Boolean {
        val next = seq + 1
        var changed = false
        val seen = HashSet<String>()
        for (c in s.collections) {
            seen.add(c.id)
            val col = cols.getOrPut(c.id) { Col(LinkedHashMap(), LinkedHashMap()) }
            val current = s.cardsIn(c.id).associateBy { it.name }
            for ((name, card) in current) {
                val before = col.cards[name]
                if (before == null || before.first != card.etag) {
                    col.cards[name] = card.etag to next
                    col.gone.remove(name)
                    changed = true
                }
            }
            for (name in col.cards.keys.toList()) {
                if (name !in current) {
                    col.cards.remove(name)
                    col.gone[name] = next
                    changed = true
                }
            }
        }
        // a collection the account no longer has: its cards are gone (a client still syncing it gets 404 anyway)
        for (id in cols.keys.toList()) if (id !in seen) {
            cols.remove(id)
            changed = true
        }
        if (changed) seq = next
        prune()
        return changed
    }

    /** Keeps at most MAX_GONE tombstones per collection; dropping one raises the floor (older tokens are refused). */
    private fun prune() {
        for (col in cols.values) {
            while (col.gone.size > MAX_GONE) {
                val oldest = col.gone.minByOrNull { it.value } ?: break
                col.gone.remove(oldest.key)
                floor = maxOf(floor, oldest.value)
            }
        }
    }

    /** The counter of a token, or null if it cannot be used (unknown form, other epoch, older than kept, future). */
    @Synchronized
    fun since(token: String): Long? {
        if (!token.startsWith(PREFIX)) return null
        val rest = token.removePrefix(PREFIX)
        val dash = rest.lastIndexOf('-')
        if (dash < 0 || rest.substring(0, dash) != epoch) return null
        val n = rest.substring(dash + 1).toLongOrNull() ?: return null
        return if (n < floor || n > seq) null else n
    }

    /** Names in [collection] changed after [since] (still there) and gone after it. */
    @Synchronized
    fun changes(collection: String, since: Long): Pair<List<String>, List<String>> {
        val col = cols[collection] ?: return emptyList<String>() to emptyList()
        return col.cards.filter { it.value.second > since }.keys.toList() to col.gone.filter { it.value > since }.keys.toList()
    }

    @Synchronized
    fun toJson(): JSONObject {
        val c = JSONObject()
        for ((id, col) in cols) {
            val cards = JSONObject()
            for ((n, v) in col.cards) cards.put(n, JSONArray().put(v.first).put(v.second))
            c.put(id, JSONObject().put("cards", cards).put("gone", JSONObject(col.gone)))
        }
        return JSONObject().put("epoch", epoch).put("seq", seq).put("floor", floor).put("cols", c)
    }

    companion object {
        const val PREFIX = "data:,mcp1-"
        const val MAX_GONE = 2000

        fun fresh(): ChangeLog {
            val bytes = ByteArray(6).also { java.security.SecureRandom().nextBytes(it) }
            return ChangeLog(B64.url(bytes).replace('-', 'x').replace('_', 'y'), 0, 0, LinkedHashMap())
        }

        fun fromJson(o: JSONObject): ChangeLog {
            val cols = LinkedHashMap<String, Col>()
            val c = o.optJSONObject("cols") ?: JSONObject()
            for (id in c.keySet()) {
                val x = c.getJSONObject(id)
                val cards = LinkedHashMap<String, Pair<String, Long>>()
                x.optJSONObject("cards")?.let { k -> for (n in k.keySet()) k.getJSONArray(n).let { a -> cards[n] = a.getString(0) to a.getLong(1) } }
                val gone = LinkedHashMap<String, Long>()
                x.optJSONObject("gone")?.let { g -> for (n in g.keySet()) gone[n] = g.getLong(n) }
                cols[id] = Col(cards, gone)
            }
            return ChangeLog(o.getString("epoch"), o.getLong("seq"), o.optLong("floor"), cols)
        }
    }
}
