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
 * One contact as served: [name] its file name in the collections ("r-<owner>.vcf", "o-<id>.vcf" or the name a CardDAV
 * client gave it when it made the contact here, "me.vcf", "<uid>.vcf" in a phonebook), the contact (API format, ready
 * to render), its photo (an id of [Snapshot.photos]), the collections it is in and its categories (the names of its
 * address books). An own contact (one the proxy may change, OwnWrites) also has [ownId], its [version] on the server
 * (compare-and-set) and [stored], the contact as stored (with what the vCard does not show: b, lk, ph, raw lines).
 */
class Card(val name: String, val uid: String, val contact: JSONObject, val photo: String?, val collections: List<String>, val categories: List<String>,
           val ownId: String? = null, val version: Long = 0, val stored: JSONObject? = null) {
    /** Changes with everything that goes into the vCard. */
    val etag: String by lazy {
        val text = Json.canonical(contact) + "\n" + (photo ?: "") + "\n" + categories.joinToString("\n")
        "\"" + MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).copyOf(9).let { B64.url(it) } + "\""
    }

    fun toJson(): JSONObject = JSONObject().put("name", name).put("uid", uid).put("c", contact).put("ph", photo ?: JSONObject.NULL)
        .put("in", Json.array(collections)).put("cat", Json.array(categories))
        .also { o -> if (ownId != null) o.put("own", ownId).put("v", version).put("s", stored ?: JSONObject.NULL) }

    companion object {
        fun fromJson(o: JSONObject) = Card(o.getString("name"), o.getString("uid"), o.getJSONObject("c"), Json.str(o, "ph"),
            Json.strings(o.optJSONArray("in")), Json.strings(o.optJSONArray("cat")), Json.str(o, "own"), o.optLong("v"), o.optJSONObject("s"))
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
    /**
     * Cards whose contact could not be read in this sync and whose last state is kept (card name → since when), at
     * most [KEEP_UNREADABLE] long.
     */
    val kept: Map<String, Long> = emptyMap(),
    /** Mailboxes whose key came signed in this sync (not stored here: the proxy keeps them in State.Trust). */
    val signed: Set<String> = emptySet(),
    /**
     * Own contact id → the card name a CardDAV client gave it when it made the contact through the proxy (its href
     * stays valid); other own contacts are "o-<id>.vcf".
     */
    val hrefs: Map<String, String> = emptyMap(),
) {
    fun collection(id: String) = collections.firstOrNull { it.id == id }

    /** The own contact [id]'s card, or null. */
    fun ownCard(id: String) = cards.firstOrNull { it.ownId == id }

    /** This snapshot with other cards, photos and names (after a write through the proxy; [at] stays: the last sync's time). */
    fun with(cards: List<Card>, photos: Map<String, VCards.Photo>, hrefs: Map<String, String>) =
        Snapshot(at, userId, title, collections, cards, photos, pins, problems, kept, signed, hrefs)

    fun cardsIn(collection: String): List<Card> = cards.filter { collection in it.collections }

    fun photoOf(card: Card): VCards.Photo? = card.photo?.let { photos[it] }

    fun toJson(): JSONObject {
        val ph = JSONObject()
        for ((id, p) in photos) ph.put(id, JSONObject().put("t", p.type).put("d", B64.enc(p.data)))
        return JSONObject().put("at", at).put("user", userId).put("title", title)
            .put("collections", JSONArray(collections.map { it.toJson() })).put("cards", JSONArray(cards.map { it.toJson() }))
            .put("photos", ph).put("pins", JSONObject(pins)).put("problems", Json.array(problems)).put("kept", JSONObject(kept))
            .put("hrefs", JSONObject(hrefs))
    }

    companion object {
        /** How long the last state of a contact that cannot be read is kept (then it is left out until it can). */
        const val KEEP_UNREADABLE = 30L * 86_400_000L

        fun fromJson(o: JSONObject): Snapshot {
            val ph = o.optJSONObject("photos") ?: JSONObject()
            val photos = LinkedHashMap<String, VCards.Photo>()
            for (id in ph.keySet()) ph.optJSONObject(id)?.let { photos[id] = VCards.Photo(B64.dec(it.getString("d")), it.optString("t", "image/jpeg")) }
            val pins = LinkedHashMap<String, String>()
            o.optJSONObject("pins")?.let { p -> for (k in p.keySet()) Json.str(p, k)?.let { pins[k] = it } }
            val kept = LinkedHashMap<String, Long>()
            o.optJSONObject("kept")?.let { k -> for (n in k.keySet()) kept[n] = k.optLong(n) }
            val hrefs = LinkedHashMap<String, String>()
            o.optJSONObject("hrefs")?.let { h -> for (k in h.keySet()) Json.str(h, k)?.let { hrefs[k] = it } }
            return Snapshot(o.getLong("at"), o.getString("user"), o.optString("title"),
                Json.objects(o.optJSONArray("collections")).map { AddressBook.fromJson(it) },
                Json.objects(o.optJSONArray("cards")).map { Card.fromJson(it) }, photos, pins, Json.strings(o.optJSONArray("problems")), kept,
                hrefs = hrefs)
        }
    }
}

/**
 * The proxy's own sync tokens (RFC 6578): a counter that rises with every change it sees between two snapshots, and
 * per collection the counter at which each card last changed or went. A token older than what is kept (or from another
 * epoch: a new state folder, another account) is refused, and the client loads the collection again.
 *
 * A gone card's name (which holds a contact's account id) is kept as a tombstone for at most [GONE_DAYS] days (and at
 * most [MAX_GONE] per collection); a client that syncs less often loads the collection anew.
 */
class ChangeLog(val epoch: String, private var seq: Long, private var floor: Long, private val cols: MutableMap<String, Col>) {

    /** [gone]: name → the counter it went at; [goneAt]: name → when. */
    class Col(val cards: MutableMap<String, Pair<String, Long>>, val gone: MutableMap<String, Long>, val goneAt: MutableMap<String, Long> = LinkedHashMap())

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
                    col.goneAt.remove(name)
                    changed = true
                }
            }
            for (name in col.cards.keys.toList()) {
                if (name !in current) {
                    col.cards.remove(name)
                    col.gone[name] = next
                    col.goneAt[name] = now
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
        prune(now)
        return changed
    }

    /**
     * Drops tombstones older than [GONE_DAYS] and keeps at most MAX_GONE per collection; dropping one raises the
     * floor (older tokens are refused).
     */
    private fun prune(now: Long) {
        val oldest = now - GONE_DAYS * 86_400_000L
        for (col in cols.values) {
            for (name in col.gone.keys.toList()) {
                val at = col.goneAt.getOrPut(name) { now }
                if (at < oldest) {
                    floor = maxOf(floor, col.gone.remove(name) ?: 0)
                    col.goneAt.remove(name)
                }
            }
            while (col.gone.size > MAX_GONE) {
                val first = col.gone.minByOrNull { it.value } ?: break
                col.gone.remove(first.key)
                col.goneAt.remove(first.key)
                floor = maxOf(floor, first.value)
            }
        }
    }

    /** Drops expired tombstones without a new snapshot (a copy kept while the server is out of reach). */
    @Synchronized
    fun expire(now: Long = System.currentTimeMillis()) = prune(now)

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
            c.put(id, JSONObject().put("cards", cards).put("gone", JSONObject(col.gone)).put("goneAt", JSONObject(col.goneAt)))
        }
        return JSONObject().put("epoch", epoch).put("seq", seq).put("floor", floor).put("cols", c)
    }

    companion object {
        const val PREFIX = "data:,mcp1-"
        const val MAX_GONE = 2000
        const val GONE_DAYS = 30L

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
                val goneAt = LinkedHashMap<String, Long>()
                x.optJSONObject("goneAt")?.let { g -> for (n in g.keySet()) if (n in gone) goneAt[n] = g.getLong(n) }
                cols[id] = Col(cards, gone, goneAt)
            }
            return ChangeLog(o.getString("epoch"), o.getLong("seq"), o.optLong("floor"), cols)
        }
    }
}
