package monster.mycontact.android.e2e

import monster.mycontact.crypto.AccountKeys
import monster.mycontact.crypto.Aead
import monster.mycontact.crypto.Tokens
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/**
 * Own contacts and address books (sharing-model §7.6, §7.7; docs/e2e-spec.md §7.6), as the web's src/e2e/own.js: own
 * contacts are blobs sealed with a key derived from AK (compare-and-set per contact, tombstones for syncing devices);
 * address books live in the connection list, an own contact's memberships in the contact itself (b; earlier in the
 * list's ob, still read; see "address books inside the contact" below). Same answers as the server's OwnContacts and
 * AddressBooks. Deleted own contacts stay restorable for 30 days (listDeleted, restoreOwn). The local proxy compiles
 * this file: what it uses for writing is listed under "for the local proxy".
 */
object Own {
    const val MAX_CONTACTS = 10_000
    const val MAX_BLOB = 64 * 1024
    const val MAX_IMPORT = 1000
    const val MAX_BOOKS = 50
    const val MAX_BOOK_NAME = 64
    private const val MAX_ENTRIES = 50
    private const val CHANGED = 5
    private const val MAX_HIDDEN = 200
    private const val MAX_HIDDEN_VALUE = 800
    private const val TAG = "e2e.Own"

    private val LISTS: Map<String, Map<String, Int>> = linkedMapOf(
        "p" to linkedMapOf("t" to 32, "l" to 64, "n" to 40),
        "m" to linkedMapOf("t" to 32, "l" to 64, "a" to 254),
        "a" to linkedMapOf("t" to 32, "l" to 64, "s" to 200, "pc" to 20, "c" to 100, "r" to 100, "co" to 100, "po" to 100, "ge" to 24),
        "w" to linkedMapOf("t" to 32, "l" to 64, "u" to 512),
        "o" to linkedMapOf("c" to 100, "d" to 100, "j" to 100, "ti" to 100),
        "e" to linkedMapOf("t" to 32, "l" to 64, "d" to 10),
        // docs/profile-fields-draft.md: social media, messengers, bank accounts, payment handles
        "sm" to linkedMapOf("t" to 32, "l" to 64, "u" to 200),
        "im" to linkedMapOf("t" to 32, "l" to 64, "h" to 100),
        "ba" to linkedMapOf("t" to 32, "l" to 64, "ib" to 34, "bi" to 11, "ho" to 100, "bn" to 100),
        "pa" to linkedMapOf("t" to 32, "l" to 64, "v" to 200),
        // public keys (docs/pgp-keys-draft.md): ky, the armor or PEM, keeps its line breaks; checked as in a profile
        PublicKeys.LIST to linkedMapOf("t" to 32, "l" to 64, "fp" to 64, "u" to 200),
        // docs/profile-more-draft.md: languages, booking links, business identifiers, relations, wishlist links, sizes
        "lg" to linkedMapOf("c" to 35, "lv" to 16),
        "bk" to linkedMapOf("l" to 64, "u" to 200),
        "tx" to linkedMapOf("t" to 32, "l" to 64, "v" to 64, "co" to 2),
        "rl" to linkedMapOf("t" to 32, "l" to 64, "nm" to 100),
        "wl" to linkedMapOf("l" to 64, "u" to 200),
        "sz" to linkedMapOf("t" to 32, "l" to 64, "v" to 32, "sy" to 16),
    )
    private val NAME = linkedMapOf("g" to 100, "f" to 100, "m" to 100, "p" to 50, "s" to 50, "c" to 100, "pg" to 100, "pf" to 100, "pr" to 32)
    private const val MAX_DATES = 10
    private val UUID_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", RegexOption.IGNORE_CASE)
    private val PHOTO_KEY = Regex("^[A-Za-z0-9+/]{43}=$") // base64 of a 32-byte key
    private val PHOTO_TYPES = setOf("image/jpeg", "image/png")

    /** A photo reference as an own contact may hold it (e2e-spec §7.6), or null (the web's cleanPhoto). */
    fun cleanPhoto(ph: Any?): JSONObject? {
        if (ph !is JSONObject) return null
        val id = ph.opt("id") as? String ?: return null
        val k = ph.opt("k") as? String ?: return null
        if (!UUID_RE.matches(id) || !PHOTO_KEY.matches(k)) return null
        val t = ph.opt("t") as? String
        return JSONObject().put("id", id.lowercase()).put("k", k).put("t", if (t in PHOTO_TYPES) t else "image/jpeg")
    }

    private fun strings(v: Any?): List<String> = if (v is JSONArray) Json.strings(v).distinct() else emptyList()

    // ------------------------------------------------------------------ cleaning (OwnContacts.clean)

    private fun control(ch: Char, multiline: Boolean) = (ch in '\u0000'..'\u001f' || ch in '\u007f'..'\u009f') && !(multiline && ch == '\n')

    /** JavaScript's \s, and everything up to the space. */
    private fun trimmable(ch: Char) = ch <= ' ' || Character.isWhitespace(ch) || ch == '\u00A0' || ch == '\uFEFF' || ch == '\u2007' || ch == '\u202F'

    /** Control characters out (newlines too, unless multiline), trimmed; null if longer than max. */
    private fun text(value: Any?, max: Int, multiline: Boolean): String? {
        if (value !is String) return ""
        val s = value.filterNot { control(it, multiline) }.trim(::trimmable)
        return if (s.length > max) null else s
    }

    private fun copy(from: JSONObject?, to: JSONObject, fields: Map<String, Int>): Boolean {
        for ((field, max) in fields) {
            val value = text(from?.opt(field), max, false) ?: return false
            if (value.isNotEmpty()) to.put(field, value)
        }
        return true
    }

    /** An own contact's reachability ({tz?, d?}), or null. */
    private fun cleanReachability(raw: Any?): JSONObject? {
        if (raw !is JSONObject) return null
        val out = JSONObject()
        if (Contact.validTimeZone(raw.opt("tz"))) out.put("tz", raw.get("tz"))
        val h = (raw.opt("d") as? JSONArray)?.let { Contact.cleanHours(JSONObject().put("d", it)) }
        val days = h?.optJSONArray("d")
        if (h != null && days != null && (0 until days.length()).any { ((days.opt(it) as? JSONArray)?.length() ?: 0) > 0 } && Contact.validHours(h)) out.put("d", days)
        return if (out.length() > 0) out else null
    }

    /** The contact with only what is allowed, or null if it is invalid (too long, no name, a wrong birthday, over 64 KiB). */
    fun clean(contact: Any?): JSONObject? {
        if (contact !is JSONObject) return null
        val result = JSONObject()
        val n = JSONObject()
        result.put("n", n)
        if (!copy(contact.optJSONObject("n") ?: JSONObject(), n, NAME)) return null
        contact.optJSONObject("n")?.opt("ad")?.let { if (it in Contact.ADDRESS_FORMS) n.put("ad", it) }
        for (key in listOf("nk", "nt")) {
            val value = text(contact.opt(key), if (key == "nt") 4000 else 100, key == "nt") ?: return null
            if (value.isNotEmpty()) result.put(key, value)
        }
        var preferred = false
        for ((list, fields) in LISTS) {
            val entries = contact.opt(list) as? JSONArray ?: continue
            if (entries.length() > MAX_ENTRIES) return null
            val out = JSONArray()
            for (i in 0 until entries.length()) {
                val entry = entries.opt(i) as? JSONObject ?: return null
                val e = JSONObject()
                if (!copy(entry, e, fields)) return null
                if (list == PublicKeys.LIST) {
                    val ky = text(entry.opt("ky"), PublicKeys.MAX_ARMOR, true) ?: return null
                    if (ky.isNotEmpty()) e.put("ky", ky)
                    // a key that does not check (or a private one) is left out, the contact stays
                    if (out.length() >= PublicKeys.MAX || PublicKeys.problem(e) != null) continue
                    PublicKeys.checkKey(e)
                    out.put(e)
                    continue
                }
                if (e.has("ge") && !Geo.valid(e.optString("ge"))) e.remove("ge") // a position that is not one: left out
                val size = e.length()
                val empty = size == 0 || (size <= 2 && e.has("t") && (size == 1 || e.has("l")))
                if (empty) continue
                // the preferred channel (docs/profile-more-draft.md §1): one entry of p, m, im
                if (list in Contact.PREFERRABLE && entry.opt("pf") == true && !preferred) {
                    e.put("pf", true)
                    preferred = true
                }
                out.put(e)
            }
            if (list == "e") {
                val dates = Json.objects(out)
                if (dates.size > MAX_DATES || dates.count { it.optString("t") == "Birthday" } > 1) return null
                for (e in dates) if (e.optString("t") !in Contact.DATE_TYPES || !Contact.validDate(e.optString("d").trim())) return null
            }
            if (out.length() > 0) result.put(list, out)
        }
        // reachability as read from a vCard (TZ, X-REACHABLE): a time zone and hours, each left out when not valid
        cleanReachability(contact.opt("rh"))?.let { result.put("rh", it) }
        (contact.opt("raw") as? JSONArray)?.let { raw ->
            if (raw.length() > 200) return null
            val out = JSONArray()
            for (i in 0 until raw.length()) {
                val value = text(raw.opt(i), 2000, false) ?: return null
                // never a private key, not even as a line of the card (security review 2026-12-14 A4)
                if (value.isNotEmpty() && !PublicKeys.holdsPrivateKey(value)) out.put(value)
            }
            if (out.length() > 0) result.put("raw", out)
        }
        val lk = contact.opt("lk")
        if (lk != null && lk != JSONObject.NULL) {
            if (lk !is String || !UUID_RE.matches(lk)) return null
            result.put("lk", lk.lowercase())
        }
        // the shared entries the user does not want to see (OwnMerge.shown): only with a link, invalid ones are left out
        if (result.has("lk")) {
            val hd = ArrayList<JSONObject>()
            for (h in Json.objects(contact.optJSONArray("hd")).take(MAX_HIDDEN)) {
                val l = h.opt("l") as? String ?: continue
                val v = text(h.opt("v"), MAX_HIDDEN_VALUE, false) ?: continue
                if (v.isNotEmpty() && l in monster.mycontact.android.sync.OwnMerge.HIDEABLE && hd.none { it.optString("l") == l && it.optString("v") == v })
                    hd += JSONObject().put("l", l).put("v", v)
            }
            if (hd.isNotEmpty()) result.put("hd", Json.array(hd))
        }
        // additions to a received contact show that contact's photo; an invalid reference is left out
        if (!result.has("lk")) cleanPhoto(contact.opt("ph"))?.let { result.put("ph", it) }
        val named = n.has("g") || n.has("f") || n.has("c") || result.has("nk") || result.has("o") || result.has("p") || result.has("m") ||
            (result.has("lk") && result.length() > 2)
        if (!named) return null
        cleanBooks(contact.opt("b"))?.let { result.put("b", it) } // its address books, after the check above: b names nobody
        if (Json.canonical(result).toByteArray(Charsets.UTF_8).size > MAX_BLOB) return null
        return result
    }

    // ------------------------------------------------------------------ address books inside the contact (§11.2)
    //
    // An own contact carries its address books in its own sealed blob: b: [bookId…] (docs/local-proxy-draft.md §11.2
    // in the API repo). Before, they lived in the connection list (ob: {id: [bookId…]}), which a proxy key never writes.
    // Readers take b when the contact has it, else the list's ob entry; a contact linked to a received one shows that
    // one's books (ol). Every write by a full client puts b in, and the list's ob entry of a contact that carries b is
    // dropped on the next list write (Lists.noteConverted). Same rules as the web's src/e2e/ownbooks.js; shared vectors
    // in OwnBooksTest and the web's test/e2e/ownbooks.test.js.

    private val BOOK_ID = Regex("^[A-Za-z0-9_-]{1,64}$")

    /** The b of a contact as cleaning keeps it: distinct book ids, at most 50; null if the contact has none. */
    fun cleanBooks(b: Any?): JSONArray? {
        if (b !is JSONArray) return null
        return Json.array(strings(b).filter { BOOK_ID.matches(it) }.take(MAX_BOOKS))
    }

    /** Ids of the address books the list knows. */
    fun knownBooks(list: JSONObject?): Set<String> = Json.objects(list?.optJSONArray("ab")).mapNotNull { it.opt("id") as? String }.toSet()

    /** True if the contact carries its address books itself. */
    fun carriesBooks(contact: JSONObject?): Boolean = contact?.opt("b") is JSONArray

    /** True if an own contact still has its books only in the list (it is converted when a full client writes it). */
    fun needsConversion(contact: JSONObject?): Boolean = !carriesBooks(contact)

    private fun linkedIn(list: JSONObject?, id: String): JSONObject? {
        val owner = list?.optJSONObject("ol")?.let { Json.str(it, id) } ?: return null
        return Json.objects(list.optJSONArray("in")).firstOrNull { it.opt("o")?.toString() == owner }
    }

    /**
     * The address books an own contact is in: those of the received contact it is linked to, else its own b (only books
     * the list still knows: a deleted book stays in b until the contact is written again), else the list's ob entry.
     */
    fun contactBooks(list: JSONObject?, id: String, contact: JSONObject?): List<String> {
        linkedIn(list, id)?.let { return strings(it.opt("b")) }
        if (carriesBooks(contact)) {
            val known = knownBooks(list)
            return strings(contact!!.opt("b")).filter { it in known }
        }
        return strings(list?.optJSONObject("ob")?.opt(id))
    }

    /** A copy of the contact carrying these books (only books the list knows), as every full client writes it. */
    fun withBooks(list: JSONObject?, contact: JSONObject, books: List<String>): JSONObject {
        val known = knownBooks(list)
        return Json.copy(contact).put("b", Json.array(books.distinct().filter { it in known }))
    }

    /** The contact without b (for the phone, exports and phonebooks: the books travel beside it). */
    fun withoutBooks(contact: JSONObject): JSONObject = if (contact.has("b")) Json.copy(contact).also { it.remove("b") } else contact

    /** Drops the list's ob entries of these own contacts (they carry b now); true if the list changed. */
    fun dropConverted(list: JSONObject, ids: Collection<String>): Boolean {
        val ob = list.optJSONObject("ob") ?: return false
        var changed = false
        for (id in ids) if (ob.has(id)) {
            ob.remove(id)
            changed = true
        }
        return changed
    }

    // ------------------------------------------------------------------ storage

    private fun ownKey(c: Ctx) = AccountKeys.derive(c.keys.accountKey, "own-contacts")

    /** Writes an own contact under a given id (a key change, restoring a backup); false if the id is taken. */
    fun putOwn(c: Ctx, id: String, contact: JSONObject): Boolean = put(c, id, contact, 0).rc == 0

    private fun seal(c: Ctx, id: String, contact: JSONObject): String =
        B64.enc(Aead.seal(ownKey(c), Lists.json(contact), Tokens.ownContactAad(c.userId, id)))

    fun open(c: Ctx, id: String, data: String): JSONObject =
        Lists.parse(Aead.open(ownKey(c), B64.dec(data), Tokens.ownContactAad(c.userId, id)))

    class Row(val id: String, val version: Long, val updated: Any?, val contact: JSONObject)

    // b of the contacts last read, per account ("user/id"): effectiveOwnBooks(list, id) without the contact reads it
    private val booksSeen = java.util.concurrent.ConcurrentHashMap<String, JSONArray>()
    // the account of the list is not in it: the last Ctx that read own contacts names it (one account per process
    // in the proxy; the app passes the contact)
    @Volatile private var lastUser: String? = null
    @Suppress("UNUSED_PARAMETER")
    private fun keyOf(list: JSONObject, id: String) = (lastUser ?: "") + "/" + id

    private fun remember(c: Ctx, id: String, contact: JSONObject) {
        lastUser = c.userId
        val b = contact.opt("b") as? JSONArray
        if (b != null) booksSeen[c.userId + "/" + id] = b else booksSeen.remove(c.userId + "/" + id)
    }

    private const val MAX_PAGES = 4000

    /**
     * The own contacts of a sync come in pages (4 MiB of sealed data each): an answer with ownMore is followed by
     * calls with the same cursor as sent before, no mailboxes and ownAfter, until one has no ownMore. Returns the
     * first answer with the ownUpserts and ownDeletes of all pages (its cursor is the one to keep); a full sync is
     * complete only with the last page, so nothing is handed on before. cursor: what the first call sent.
     */
    fun withAllPages(c: Ctx, cursor: Any?, first: JSONObject): JSONObject {
        var more = Json.str(first, "ownMore") ?: return first
        val upserts = first.optJSONArray("ownUpserts") ?: JSONArray().also { first.put("ownUpserts", it) }
        val deletes = first.optJSONArray("ownDeletes") ?: JSONArray().also { first.put("ownDeletes", it) }
        var pages = 0
        while (true) {
            if (++pages > MAX_PAGES) throw IllegalStateException("too many pages of own contacts")
            val r = c.v2("sync", JSONObject().put("cursor", cursor ?: JSONObject.NULL).put("mailboxes", JSONArray()).put("ownAfter", more))
            r.optJSONArray("ownUpserts")?.let { a -> for (i in 0 until a.length()) upserts.put(a.get(i)) }
            r.optJSONArray("ownDeletes")?.let { a -> for (i in 0 until a.length()) deletes.put(a.get(i)) }
            val next = Json.str(r, "ownMore") ?: break
            if (next == more) throw IllegalStateException("the pages of own contacts do not go on") // a server that repeats one would loop
            more = next
        }
        first.remove("ownMore")
        return first
    }

    /** All own contacts (the full sync's own part). */
    fun rows(c: Ctx): List<Row> {
        val r = withAllPages(c, null, c.v2("sync", JSONObject().put("mailboxes", JSONArray())))
        val out = ArrayList<Row>()
        for (row in Json.objects(r.optJSONArray("ownUpserts"))) {
            try {
                out.add(Row(row.getString("id"), row.optLong("version"), row.opt("updated"), open(c, row.getString("id"), row.getString("data"))))
            } catch (e: Exception) {
                Log.w(TAG, "An own contact does not open", e)
            }
        }
        for (row in out) remember(c, row.id, row.contact)
        Lists.noteConverted(c, out.filter { carriesBooks(it.contact) }.map { it.id })
        return out
    }

    // ------------------------------------------------------------------ for the local proxy (phase 3, §11.4)
    //
    // What the proxy needs to write own contacts, so that it does not copy code (it compiles this file):
    //   Own.parseVcard(text)                  vCard text (3.0/4.0) → own contacts, cleaned as an import (photo: contact.photo {t, data})
    //   Own.forBook(list, contact, bookId)    the contact cleaned and carrying b = [bookId] (a PUT into /dav/books/<id>/)
    //   Own.contactBooks(list, id, contact)   the books a contact is in (b, else the list's ob; linked: the received one's)
    //   Own.sealContact(c, id, contact)       the sealed blob (base64) as own/put takes it
    //   Own.put(c, id, contact, version)      own/put: Written(rc, version); rc 0 = written (version = the new one),
    //                                         rc 5 = changed meanwhile (version = the current one); version 0 creates
    //   Own.delete(c, id, version)            own/delete: Written(rc, version, gone); rc 5 as above; a key over its
    //                                         daily limit gets ApiException 409 "limit"
    //   Own.rows(c), Own.open(c, id, data)    reading (the trash: Own.listDeleted)
    // None of these write the connection list (a proxy key never does).

    /** The answer of own/put or own/delete: rc 0 = done (version: the new one), 5 = changed meanwhile (the current one). */
    class Written(val rc: Int, val version: Long, val gone: Boolean = false) {
        val ok get() = rc == 0
        val changed get() = rc == CHANGED
    }

    /** The sealed blob of an own contact for this id (base64), as own/put takes it. */
    fun sealContact(c: Ctx, id: String, contact: JSONObject): String = seal(c, id, contact)

    /** own/put with this version (0 creates; a tombstone's version restores). Remembers b for the readers here. */
    fun put(c: Ctx, id: String, contact: JSONObject, version: Long): Written {
        val r = c.v2("own/put", JSONObject().put("id", id).put("data", seal(c, id, contact)).put("version", version))
        val w = Written(r.optInt("rc", -1), r.optLong("version"))
        if (w.ok) {
            remember(c, id, contact)
            if (carriesBooks(contact)) Lists.noteConverted(c, listOf(id))
        }
        return w
    }

    /** own/delete with this version (compare-and-set); gone: there was no such contact (any more). */
    fun delete(c: Ctx, id: String, version: Long): Written {
        val r = c.v2("own/delete", JSONObject().put("id", id).put("version", version))
        return Written(r.optInt("rc", -1), r.optLong("version"), r.optBoolean("gone"))
    }

    /** Own contacts from vCard text, cleaned as an import (null entries left out); a card's photo stays in contact.photo. */
    fun parseVcard(text: String): List<JSONObject> = Vcard.parseVcards(text).contacts.mapNotNull { raw ->
        clean(raw)?.also { cleaned ->
            cleaned.remove("b")
            raw.optJSONObject("photo")?.let { cleaned.put("photo", it) }
        }
    }

    /** The contact cleaned (null if invalid) and carrying b = [bookId] (only if the list knows that book). */
    fun forBook(list: JSONObject?, contact: JSONObject, bookId: String): JSONObject? {
        val cleaned = clean(contact) ?: return null
        return withBooks(list, cleaned, listOf(bookId))
    }

    // ------------------------------------------------------------------ address books (AddressBooks)

    private fun ob(list: JSONObject): JSONObject = list.optJSONObject("ob") ?: JSONObject().also { list.put("ob", it) }
    private fun ol(list: JSONObject): JSONObject = list.optJSONObject("ol") ?: JSONObject().also { list.put("ol", it) }
    private fun bookIds(list: JSONObject) = Lists.arr(list, "ab").map { it.optString("id") }.toSet()
    private fun autoBooks(list: JSONObject) = Lists.arr(list, "ab").filter { it.optBoolean("auto") }.map { it.optString("id") }
    private fun bump(list: JSONObject) {
        list.put("abv", list.optLong("abv", 0) + 1)
    }

    private fun removeOwn(list: JSONObject, id: String) {
        ob(list).remove(id)
        ol(list).remove(id)
    }

    /** Notes the photo of a deleted own contact (list opd): it stays while the contact is in the trash (cleanPhotos). */
    private fun notePhoto(list: JSONObject, id: String, ph: JSONObject?) {
        val photo = Json.str(ph, "id") ?: return
        val opd = list.optJSONArray("opd") ?: JSONArray().also { list.put("opd", it) }
        if (Json.objects(opd).none { it.optString("o") == id }) opd.put(JSONObject().put("o", id).put("p", photo).put("t", Instant.now().toString()))
    }

    /**
     * Upkeep: photos of deleted own contacts go once the contacts have left the trash for good (the 30 days are over, or
     * gone from own/deleted), never one a live contact or the profile still points to. Photos of contacts deleted
     * elsewhere (another device, a proxy key) are noted from the trash first (list opd: [{o: contact, p: photo, t}]). A
     * restored contact's entry is dropped and its photo stays. As the web's own.cleanPhotos. Returns how many went.
     */
    fun cleanPhotos(c: Ctx): Int {
        if (!Lists.canWrite(c)) return 0
        val trash = c.v2("own/deleted")
        val items = Json.objects(trash.optJSONArray("items"))
        val inTrash = items.map { it.optString("id") }.toSet()
        val all = rows(c)
        val live = all.map { it.id }.toSet()
        val used = all.mapNotNull { Json.str(it.contact.optJSONObject("ph"), "id") }.toMutableSet()
        runCatching { Store.loadProfile(c).photo }.getOrNull()?.let { p -> Json.str(p, "id")?.let { used.add(it) } }
        val list = Lists.load(c)
        val opd = Json.objects(list.optJSONArray("opd"))
        val noted = opd.map { it.optString("o") }.toSet()
        val fresh = ArrayList<JSONObject>()
        for (x in items) {
            val id = x.optString("id")
            val data = Json.str(x, "data") ?: continue
            if (id in noted) continue
            val ph = runCatching { cleanPhoto(open(c, id, data).opt("ph")) }.getOrNull() ?: continue
            fresh.add(JSONObject().put("o", id).put("p", ph.getString("id")).put("t", x.opt("deletedAt") ?: Instant.now().toString()))
        }
        val more = trash.optBoolean("more")
        val done = opd.filter { it.optString("o") in live || (!more && it.optString("o") !in inTrash) }
        var deleted = 0
        for (e in done) {
            if (e.optString("o") in live || e.optString("p") in used) continue
            Photos.deletePhoto(c, JSONObject().put("id", e.optString("p")))
            deleted++
        }
        if (fresh.isNotEmpty() || done.isNotEmpty()) {
            val drop = done.map { it.optString("o") }.toSet()
            Lists.update(c) { l ->
                val kept = Json.objects(l.optJSONArray("opd")).filter { it.optString("o") !in drop }
                val have = kept.map { it.optString("o") }.toSet()
                val next = kept + fresh.filter { it.optString("o") !in have }
                if (next.isEmpty()) l.remove("opd") else l.put("opd", Json.array(next))
            }
        }
        return deleted
    }

    private fun linkedEntry(list: JSONObject, id: String): JSONObject? = Json.str(ol(list), id)?.let { Lists.find(list, "in", "o", it) }

    /** Records the link of an own contact (its address books are written into the contact, linkBooks). */
    private fun setLink(list: JSONObject, id: String, owner: String?) {
        if (owner == null) ol(list).remove(id) else ol(list).put(id, owner)
    }

    /** A new link takes the received contact's address books: those, or null if the link is not new. */
    private fun linkBooks(list: JSONObject, id: String, owner: String?): List<String>? {
        if (owner == null || Json.str(list.optJSONObject("ol"), id) == owner) return null
        return Lists.find(list, "in", "o", owner)?.let { strings(it.opt("b")) }
    }

    /**
     * The address books of an own contact ([contactBooks]). Without the contact, its b as last read here (rows, put)
     * counts, so a caller that has only the id (the proxy's Syncer) reads both forms too.
     */
    fun effectiveOwnBooks(list: JSONObject, id: String, contact: JSONObject? = null): List<String> {
        val known = contact ?: booksSeen[keyOf(list, id)]?.let { JSONObject().put("b", it) }
        return contactBooks(list, id, known)
    }


    private fun item(row: Row, list: JSONObject) = JSONObject().put("id", row.id).put("version", row.version).put("updated", row.updated ?: JSONObject.NULL)
        .put("contact", withoutBooks(row.contact)).put("books", Json.array(contactBooks(list, row.id, row.contact)))

    private fun state(c: Ctx, list: JSONObject, all: List<Row>? = null): JSONObject {
        val rowsNow = all ?: rows(c)
        val own = rowsNow.associate { it.id to contactBooks(list, it.id, it.contact) }
        val books = Lists.arr(list, "ab").map { book ->
            val id = book.optString("id")
            var count = Lists.arr(list, "in").count { strings(it.opt("b")).contains(id) }
            for (row in rowsNow) if (linkedEntry(list, row.id) == null && own.getValue(row.id).contains(id)) count++
            JSONObject().put("id", id).put("name", book.opt("n")).put("auto", book.optBoolean("auto")).put("count", count)
        }
        val contacts = JSONObject()
        for (e in Lists.arr(list, "in")) contacts.put(e.optString("o"), Json.array(strings(e.opt("b"))))
        val ownOut = JSONObject()
        for ((o, b) in own) ownOut.put(o, Json.array(b))
        val tg = list.optJSONObject("tg") ?: JSONObject()
        val targets = Json.objects(c.t.post("/api/devices/list", JSONObject()).optJSONArray("devices")).map { d ->
            val t = tg.optJSONObject(d.optString("deviceId"))
            val all = t == null || t.opt("all") != false
            val out = JSONObject().put("device", d.opt("deviceId")).put("platform", d.opt("platform"))
            d.opt("lastSeen")?.takeIf { it != JSONObject.NULL && it != "" }?.let { out.put("lastSeen", it) }
            out.put("all", all).put("books", if (all) JSONArray() else Json.array(strings(t!!.opt("b"))))
        }
        return JSONObject().put("books", Json.array(books)).put("contacts", contacts).put("own", ownOut).put("targets", Json.array(targets))
            .put("version", list.optLong("abv", 0))
    }

    /** Changes the list: problemOf(list) returns an error code or null; answers with the new state. */
    private fun change(c: Ctx, problemOf: (JSONObject) -> String?): JSONObject {
        var problem: String? = null
        val list = Lists.update(c) { l ->
            problem = problemOf(l)
            if (problem == null) bump(l)
        }
        problem?.let { throw refuse(if (it.endsWith("not_found")) 404 else 400, it) }
        return state(c, list)
    }

    private fun bookName(raw: Any?): String {
        val name = Contact.cleanText(if (raw == null || raw == JSONObject.NULL) "" else raw.toString()) ?: ""
        return if (name.length > MAX_BOOK_NAME) "" else name
    }

    fun listBooks(c: Ctx, body: JSONObject) = state(c, Lists.load(c))

    fun createBook(c: Ctx, body: JSONObject): JSONObject {
        val name = bookName(body.opt("name"))
        if (name.isEmpty()) throw refuse(400, "invalid_name")
        return change(c) { list ->
            if (list.getJSONArray("ab").length() >= MAX_BOOKS) "too_many"
            else {
                list.getJSONArray("ab").put(JSONObject().put("id", UUID.randomUUID().toString()).put("n", name).put("auto", truthy(body.opt("auto"))))
                null
            }
        }
    }

    fun updateBook(c: Ctx, body: JSONObject): JSONObject {
        val name = if (body.has("name")) bookName(body.opt("name")) else null
        if (name == "") throw refuse(400, "invalid_name")
        return change(c) { list ->
            val book = Lists.find(list, "ab", "id", body.opt("id"))
            if (book == null) "book_not_found"
            else {
                if (name != null) book.put("n", name)
                if (body.has("auto")) book.put("auto", truthy(body.opt("auto")))
                null
            }
        }
    }

    /** Deletes an address book; own contacts keep its id in b until they are written again (readers skip unknown books). */
    fun deleteBook(c: Ctx, body: JSONObject): JSONObject = change(c) { list ->
        val id = Json.str(body, "id")
        if (!Lists.remove(list, "ab", "id", body.opt("id"))) "book_not_found"
        else {
            fun drop(o: JSONObject, key: String) {
                (o.opt(key) as? JSONArray)?.let { a -> o.put(key, Json.array((0 until a.length()).map { a.opt(it) }.filter { it != id })) }
            }
            for (e in Lists.arr(list, "in")) drop(e, "b")
            val own = ob(list)
            for (o in own.keys().asSequence().toList()) drop(own, o)
            val tg = list.optJSONObject("tg")
            if (tg != null) for (k in tg.keys().asSequence().toList()) tg.optJSONObject(k)?.let { drop(it, "b") }
            null
        }
    }

    /**
     * Writes the address books booksOf(list, row) into these own contacts (b), compare-and-set: a contact changed
     * meanwhile is read again and written again (at most 3 rounds). Returns {id: new version} of those written.
     */
    private fun writeBooks(c: Ctx, ids: Collection<String>, booksOf: (JSONObject, Row) -> List<String>): Map<String, Long> {
        val done = LinkedHashMap<String, Long>()
        var pending = ids.distinct()
        var round = 0
        while (round < 3 && pending.isNotEmpty()) {
            val list = Lists.load(c)
            val byId = rows(c).associateBy { it.id }
            val again = ArrayList<String>()
            for (id in pending) {
                val row = byId[id] ?: continue
                val w = put(c, id, withBooks(list, row.contact, booksOf(list, row)), row.version)
                when {
                    w.ok -> done[id] = w.version
                    w.changed -> again.add(id)
                    else -> throw refuse(409, "conflict")
                }
            }
            pending = again
            round++
        }
        if (pending.isNotEmpty()) throw refuse(409, "conflict")
        return done
    }

    /**
     * {owners?, own?, add, remove}: received contacts' books change in the list, own contacts' in the contacts (b). The
     * state, with versions: {own contact id: its new version}.
     */
    fun assignBooks(c: Ctx, body: JSONObject): JSONObject {
        val owners = strings(body.opt("owners")).toSet()
        val ownIds = strings(body.opt("own")).toSet()
        val add = strings(body.opt("add"))
        val remove = strings(body.opt("remove"))
        if (owners.isEmpty() && ownIds.isEmpty()) throw refuse(400, "invalid_request")
        var versions: Map<String, Long> = emptyMap()
        if (ownIds.isNotEmpty()) {
            val valid = bookIds(Lists.load(c))
            if (!(add + remove).all { it in valid }) throw refuse(404, "book_not_found")
            versions = writeBooks(c, ownIds) { list, row -> contactBooks(list, row.id, row.contact).filter { it !in remove } + add }
        }
        val result = change(c) { list ->
            val valid = bookIds(list)
            if (!(add + remove).all { it in valid }) "book_not_found"
            else {
                var found = versions.size
                for (e in Lists.arr(list, "in")) {
                    if (e.optString("o") !in owners) continue
                    found++
                    e.put("b", Json.array((strings(e.opt("b")).filter { it !in remove } + add).distinct()))
                }
                dropConverted(list, ownIds)
                if (found == 0) "contact_not_found" else null
            }
        }
        val v = JSONObject()
        for ((id, version) in versions) v.put(id, version)
        return result.put("versions", v)
    }

    /**
     * Upkeep: own contacts whose address books are still only in the list get them written into the contact (b), at
     * most [limit] per run (a slow phone does a few each time); then their ob entries go. Never while acting with view
     * only. Returns how many.
     */
    fun convertBooks(c: Ctx, limit: Int = 20): Int {
        if (!Lists.canWrite(c)) return 0
        val list = Lists.load(c)
        val all = rows(c)
        val done = ArrayList<String>()
        for (row in all.filter { needsConversion(it.contact) }.take(limit)) {
            if (put(c, row.id, withBooks(list, row.contact, contactBooks(list, row.id, row.contact)), row.version).ok) done.add(row.id) // else: the next run
        }
        val carried = all.filter { carriesBooks(it.contact) }.map { it.id }.toSet() + done
        val ob = list.optJSONObject("ob")
        if (ob != null && ob.keys().asSequence().any { it in carried }) Lists.update(c, null) // drops their ob entries
        return done.size
    }

    fun setTarget(c: Ctx, body: JSONObject): JSONObject {
        val device = Json.str(body, "device") ?: ""
        if (!UUID_RE.matches(device)) throw refuse(400, "invalid_request")
        val all = body.opt("all") != false
        val books = strings(body.opt("books"))
        val devices = Json.objects(c.t.post("/api/devices/list", JSONObject()).optJSONArray("devices"))
        // a device of mine, or one of my app passwords (a program reading by CardDAV)
        val mine = devices.any { it.optString("deviceId") == device } ||
            Json.objects(c.v2("apppasswords/list").optJSONArray("passwords")).any { it.optString("id") == device }
        if (!mine) throw refuse(404, "device_not_found")
        return change(c) { list ->
            val valid = bookIds(list)
            if (!books.all { it in valid }) "book_not_found"
            else {
                val tg = list.optJSONObject("tg") ?: JSONObject().also { list.put("tg", it) }
                if (all) tg.remove(device) else tg.put(device, JSONObject().put("all", false).put("b", Json.array(books)))
                null
            }
        }
    }

    private fun truthy(v: Any?) = v != null && v != JSONObject.NULL && v != false && v != 0 && v != ""

    // ------------------------------------------------------------------ own contacts (OwnContacts)

    fun listOwn(c: Ctx, body: JSONObject): JSONObject {
        val list = Lists.load(c)
        return JSONObject().put("contacts", Json.array(rows(c).map { item(it, list) })).put("max", MAX_CONTACTS)
    }

    private fun requestedBooks(body: JSONObject): List<String>? = if (body.has("books")) strings(body.opt("books")) else null

    /**
     * The photo of an imported vCard (contact.photo: {t, data: base64}, Vcard.parseVcards), normalised and stored;
     * its reference, or null if there is none or it is no image (the web's importedPhoto).
     */
    private fun importedPhoto(c: Ctx, photo: Any?): JSONObject? {
        val data = (photo as? JSONObject)?.opt("data") as? String ?: return null
        val bytes = try { B64.dec(data) } catch (e: Exception) { return null }
        if (bytes.isEmpty() || bytes.size > Photos.MAX_BYTES) return null
        val image = Photos.normalize(bytes) ?: return null
        return Photos.storePhoto(c, image)
    }

    /**
     * Creates or changes an own contact: {id?, version?, contact, books?, photo?, photoType?}. A contact read from a
     * vCard may carry contact.photo (the image itself): it becomes the photo if the contact has none. photo: base64 of a new
     * image (stored, then the contact points to it), null to remove the photo; without it the contact's ph stays as
     * given. The replaced photo is deleted after the save; a new one is deleted again if the save fails (as the web).
     * The address books go into the contact (b): books if given, else those it is in (a new one: the automatic ones); a
     * b in the given contact counts for nothing.
     */
    fun saveOwn(c: Ctx, body: JSONObject): JSONObject {
        val contact = clean(body.opt("contact")) ?: throw refuse(400, "invalid_contact")
        contact.remove("b")
        var stored: JSONObject? = null
        val photo = body.opt("photo")
        if (photo is String) {
            if (contact.has("lk")) throw refuse(400, "invalid_contact")
            val given = try { B64.dec(photo) } catch (e: IllegalArgumentException) { ByteArray(0) }
            if (given.isEmpty() || given.size > Photos.MAX_BYTES) throw refuse(415, "unsupported_image")
            // drawn anew here, whoever the caller is: no metadata, 720 pixels at most (W19)
            val data = Photos.stripped(given, 720)
            if (data.size > Photos.MAX_BYTES) throw refuse(415, "unsupported_image")
            stored = Photos.storePhoto(c, data, if (Photos.stripper == null && body.optString("photoType") == "image/png") "image/png" else "image/jpeg")
            contact.put("ph", stored)
        } else if (body.has("photo") && photo == JSONObject.NULL) contact.remove("ph")
        else if (!contact.has("ph") && !contact.has("lk")) {
            stored = importedPhoto(c, body.optJSONObject("contact")?.opt("photo"))
            stored?.let { contact.put("ph", it) }
        }
        try {
            return saveCleaned(c, body, contact)
        } catch (e: Exception) {
            if (stored != null) Photos.deletePhoto(c, stored)
            throw e
        }
    }

    private fun conflict(c: Ctx, id: String): Nothing {
        val list = Lists.load(c)
        val latest = rows(c).firstOrNull { it.id == id }
        val data = JSONObject().put("error", "conflict")
        if (latest != null) data.put("current", item(latest, list))
        throw monster.mycontact.android.api.ApiException(409, "conflict", data)
    }

    private fun saveCleaned(c: Ctx, body: JSONObject, contact: JSONObject): JSONObject {
        var replaced: JSONObject? = null
        val books = requestedBooks(body)
        var id = Json.str(body, "id")?.takeIf { UUID_RE.matches(it) }?.lowercase()
        val version: Long
        val written: JSONObject
        val link = Json.str(contact, "lk")
        val list = Lists.load(c)
        if (id == null) {
            if (rows(c).size >= MAX_CONTACTS) throw refuse(409, "too_many")
            val newId = UUID.randomUUID().toString()
            id = newId
            written = withBooks(list, contact, linkBooks(list, newId, link) ?: books ?: autoBooks(list))
            val w = put(c, newId, written, 0)
            if (!w.ok) throw refuse(409, "conflict")
            version = w.version
        } else {
            val known = id
            val current = rows(c).firstOrNull { it.id == known } ?: throw refuse(404, "contact_not_found")
            written = withBooks(list, contact, linkBooks(list, known, link) ?: books ?: contactBooks(list, known, current.contact))
            val requested = (body.opt("version") as? Number)?.toLong() ?: -1
            val w = put(c, known, written, requested)
            if (!w.ok) conflict(c, known)
            version = w.version
            replaced = current.contact.optJSONObject("ph")
        }
        val savedId = id
        // the link in the list; the ob entry of the earlier form goes; a change of books makes the phones sync again
        val saved = Lists.update(c) { l ->
            setLink(l, savedId, link)
            dropConverted(l, listOf(savedId))
            if (books != null) bump(l)
        }
        replaced?.let { if (it.optString("id") != contact.optJSONObject("ph")?.optString("id")) Photos.deletePhoto(c, it) }
        return item(Row(savedId, version, Instant.now().toString(), written), saved)
    }

    /**
     * Deletes an own contact: {id, version?}. With the version it was shown with, a contact changed meanwhile is not
     * deleted (409 conflict, with the current one); without, the current version is taken (read again if it changes in
     * between). It stays restorable for 30 days (listDeleted, restoreOwn), with its photo: that goes when the contact
     * has left the trash (cleanPhotos, in the upkeep).
     */
    fun deleteOwn(c: Ctx, body: JSONObject): JSONObject {
        val id = (Json.str(body, "id") ?: "").lowercase()
        val given = (body.opt("version") as? Number)?.toLong()
        repeat(3) {
            val current = rows(c).firstOrNull { it.id == id } ?: throw refuse(404, "contact_not_found")
            val w = delete(c, id, given ?: current.version)
            if (w.ok) {
                Lists.update(c) { list ->
                    removeOwn(list, id)
                    notePhoto(list, id, current.contact.optJSONObject("ph"))
                }
                return JSONObject().put("ok", true)
            }
            if (!w.changed || given != null) conflict(c, id)
        }
        throw refuse(409, "conflict")
    }

    /**
     * Imports contacts: {contacts, books?, keepPhotos?}. Imported contacts carry no photo reference (it would point to
     * another contact's photo), except from the readable import, which stores each photo anew first (keepPhotos).
     */
    fun importOwn(c: Ctx, body: JSONObject): JSONObject {
        val contacts = body.opt("contacts") as? JSONArray
        if (contacts == null || contacts.length() > MAX_IMPORT) throw refuse(400, "invalid_request")
        if (contacts.length() > MAX_CONTACTS - rows(c).size) throw refuse(409, "too_many")
        val books = requestedBooks(body)
        val list = Lists.load(c)
        val chosen = books ?: autoBooks(list)
        val created = ArrayList<Pair<String, String?>>()
        var skipped = 0
        for (i in 0 until contacts.length()) {
            val contact = clean(contacts.opt(i))
            if (contact == null) {
                skipped++
                continue
            }
            contact.remove("b")
            if (!body.optBoolean("keepPhotos")) contact.remove("ph")
            if (!contact.has("ph") && !contact.has("lk")) {
                runCatching { importedPhoto(c, (contacts.opt(i) as? JSONObject)?.opt("photo")) }.getOrNull()?.let { contact.put("ph", it) }
            }
            val id = UUID.randomUUID().toString()
            val link = Json.str(contact, "lk")
            if (put(c, id, withBooks(list, contact, linkBooks(list, id, link) ?: chosen), 0).ok) created.add(id to link)
            else {
                skipped++
                Photos.deletePhoto(c, contact.optJSONObject("ph"))
            }
        }
        if (created.any { it.second != null }) {
            Lists.update(c) { l -> for ((id, link) in created) if (link != null) setLink(l, id, link) }
        }
        return JSONObject().put("created", created.size).put("skipped", skipped).put("ids", Json.array(created.map { it.first }))
    }

    // ------------------------------------------------------------------ deleted own contacts (30 days)

    /**
     * Own contacts deleted in the last 30 days (own/deleted): {items: [{id, version, deletedAt, deletedBy, by, contact}]},
     * newest first. deletedBy: the proxy key that deleted it, or null (a device of the account); by: that key's label
     * (null if it is gone or it was not a key); contact: null if it does not open.
     */
    fun listDeleted(c: Ctx, body: JSONObject = JSONObject()): JSONObject {
        val r = c.v2("own/deleted")
        val gone = Json.objects(r.optJSONArray("items"))
        val labels = HashMap<String, String>()
        if (gone.any { Json.str(it, "deletedBy") != null }) {
            runCatching { c.v2("proxykeys/list") }.getOrNull()?.let { k ->
                for (key in Json.objects(k.optJSONArray("keys"))) labels[key.optString("id")] = key.optString("label").ifEmpty { key.optString("id") }
            }
        }
        val items = gone.map { x ->
            val id = x.optString("id")
            val contact = Json.str(x, "data")?.let { data -> runCatching { withoutBooks(open(c, id, data)) }.getOrNull() }
            val by = Json.str(x, "deletedBy")
            JSONObject().put("id", id).put("version", x.optLong("version")).put("deletedAt", x.opt("deletedAt") ?: JSONObject.NULL)
                .put("deletedBy", by ?: JSONObject.NULL).put("by", by?.let { labels[it] } ?: JSONObject.NULL).put("contact", contact ?: JSONObject.NULL)
        }.sortedByDescending { it.optString("deletedAt") }
        return JSONObject().put("items", Json.array(items))
    }

    /**
     * Restores a deleted own contact: {id}. Written again with the tombstone's version; it comes back in its address
     * books (b; one of the earlier form in its ob entry if the list still has it, else the automatic books). A photo
     * that is gone by now is left out.
     */
    fun restoreOwn(c: Ctx, body: JSONObject): JSONObject {
        val id = (Json.str(body, "id") ?: "").lowercase()
        val gone = Json.objects(c.v2("own/deleted").optJSONArray("items")).firstOrNull { it.optString("id") == id }
        val data = gone?.let { Json.str(it, "data") } ?: throw refuse(404, "contact_not_found")
        val contact = runCatching { clean(open(c, id, data)) }.getOrNull() ?: throw refuse(400, "invalid_contact")
        contact.optJSONObject("ph")?.let { ph ->
            val blobs = c.blobs
            if (blobs != null && runCatching { Photos.image(ph, blobs) }.getOrNull() == null) contact.remove("ph")
        }
        val list = Lists.load(c)
        val before = strings(list.optJSONObject("ob")?.opt(id))
        val books = if (carriesBooks(contact)) strings(contact.opt("b")) else before.ifEmpty { autoBooks(list) }
        val written = withBooks(list, contact, books)
        val w = put(c, id, written, gone.optLong("version"))
        if (!w.ok) throw refuse(409, "conflict")
        val saved = Lists.update(c) { l ->
            dropConverted(l, listOf(id))
            bump(l) // phones that get only some address books sync it again
        }
        return item(Row(id, w.version, Instant.now().toString(), written), saved)
    }
}
