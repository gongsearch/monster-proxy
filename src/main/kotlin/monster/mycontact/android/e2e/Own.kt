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
 * address books and memberships live in the connection list. Same answers as the server's OwnContacts and AddressBooks.
 */
object Own {
    const val MAX_CONTACTS = 10_000
    const val MAX_BLOB = 64 * 1024
    const val MAX_IMPORT = 1000
    const val MAX_BOOKS = 50
    const val MAX_BOOK_NAME = 64
    private const val MAX_ENTRIES = 50
    private const val CHANGED = 5
    private const val TAG = "e2e.Own"

    private val LISTS: Map<String, Map<String, Int>> = linkedMapOf(
        "p" to linkedMapOf("t" to 32, "l" to 64, "n" to 40),
        "m" to linkedMapOf("t" to 32, "l" to 64, "a" to 254),
        "a" to linkedMapOf("t" to 32, "l" to 64, "s" to 200, "pc" to 20, "c" to 100, "r" to 100, "co" to 100, "po" to 100, "ge" to 24),
        "w" to linkedMapOf("t" to 32, "l" to 64, "u" to 512),
        "o" to linkedMapOf("c" to 100, "d" to 100, "j" to 100, "ti" to 100),
        "e" to linkedMapOf("t" to 32, "d" to 10),
    )
    private val NAME = linkedMapOf("g" to 100, "f" to 100, "m" to 100, "p" to 50, "s" to 50, "c" to 100)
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

    /** The contact with only what is allowed, or null if it is invalid (too long, no name, a wrong birthday, over 64 KiB). */
    fun clean(contact: Any?): JSONObject? {
        if (contact !is JSONObject) return null
        val result = JSONObject()
        val n = JSONObject()
        result.put("n", n)
        if (!copy(contact.optJSONObject("n") ?: JSONObject(), n, NAME)) return null
        for (key in listOf("nk", "nt")) {
            val value = text(contact.opt(key), if (key == "nt") 4000 else 100, key == "nt") ?: return null
            if (value.isNotEmpty()) result.put(key, value)
        }
        for ((list, fields) in LISTS) {
            val entries = contact.opt(list) as? JSONArray ?: continue
            if (entries.length() > MAX_ENTRIES) return null
            val out = JSONArray()
            for (i in 0 until entries.length()) {
                val entry = entries.opt(i) as? JSONObject ?: return null
                val e = JSONObject()
                if (!copy(entry, e, fields)) return null
                if (e.has("ge") && !Geo.valid(e.optString("ge"))) e.remove("ge") // a position that is not one: left out
                val size = e.length()
                val empty = size == 0 || (size <= 2 && e.has("t") && (size == 1 || e.has("l")))
                if (!empty) out.put(e)
            }
            if (list == "e") {
                if (out.length() > 1) return null
                for (e in Json.objects(out)) if (e.optString("t") != "Birthday" || !Contact.validDate(e.optString("d").trim())) return null
            }
            if (out.length() > 0) result.put(list, out)
        }
        (contact.opt("raw") as? JSONArray)?.let { raw ->
            if (raw.length() > 200) return null
            val out = JSONArray()
            for (i in 0 until raw.length()) {
                val value = text(raw.opt(i), 2000, false) ?: return null
                if (value.isNotEmpty()) out.put(value)
            }
            if (out.length() > 0) result.put("raw", out)
        }
        val lk = contact.opt("lk")
        if (lk != null && lk != JSONObject.NULL) {
            if (lk !is String || !UUID_RE.matches(lk)) return null
            result.put("lk", lk.lowercase())
        }
        // additions to a received contact show that contact's photo; an invalid reference is left out
        if (!result.has("lk")) cleanPhoto(contact.opt("ph"))?.let { result.put("ph", it) }
        val named = n.has("g") || n.has("f") || n.has("c") || result.has("nk") || result.has("o") || result.has("p") || result.has("m") ||
            (result.has("lk") && result.length() > 2)
        if (!named) return null
        if (Json.canonical(result).toByteArray(Charsets.UTF_8).size > MAX_BLOB) return null
        return result
    }

    // ------------------------------------------------------------------ storage

    private fun ownKey(c: Ctx) = AccountKeys.derive(c.keys.accountKey, "own-contacts")

    /** Writes an own contact under a given id (a key change, restoring a backup); false if the id is taken. */
    fun putOwn(c: Ctx, id: String, contact: JSONObject): Boolean =
        c.v2("own/put", JSONObject().put("id", id).put("data", seal(c, id, contact)).put("version", 0)).optInt("rc", -1) == 0

    private fun seal(c: Ctx, id: String, contact: JSONObject): String =
        B64.enc(Aead.seal(ownKey(c), Lists.json(contact), Tokens.ownContactAad(c.userId, id)))

    fun open(c: Ctx, id: String, data: String): JSONObject =
        Lists.parse(Aead.open(ownKey(c), B64.dec(data), Tokens.ownContactAad(c.userId, id)))

    class Row(val id: String, val version: Long, val updated: Any?, val contact: JSONObject)

    /** All own contacts (the full sync's own part). */
    fun rows(c: Ctx): List<Row> {
        val r = c.v2("sync", JSONObject().put("mailboxes", JSONArray()))
        val out = ArrayList<Row>()
        for (row in Json.objects(r.optJSONArray("ownUpserts"))) {
            try {
                out.add(Row(row.getString("id"), row.optLong("version"), row.opt("updated"), open(c, row.getString("id"), row.getString("data"))))
            } catch (e: Exception) {
                Log.w(TAG, "An own contact does not open", e)
            }
        }
        return out
    }

    // ------------------------------------------------------------------ address books (AddressBooks)

    private fun ob(list: JSONObject): JSONObject = list.optJSONObject("ob") ?: JSONObject().also { list.put("ob", it) }
    private fun ol(list: JSONObject): JSONObject = list.optJSONObject("ol") ?: JSONObject().also { list.put("ol", it) }
    private fun bookIds(list: JSONObject) = Lists.arr(list, "ab").map { it.optString("id") }.toSet()
    private fun autoBooks(list: JSONObject) = Lists.arr(list, "ab").filter { it.optBoolean("auto") }.map { it.optString("id") }
    private fun bump(list: JSONObject) {
        list.put("abv", list.optLong("abv", 0) + 1)
    }

    private fun setOwnBooks(list: JSONObject, id: String, books: List<String>, bumpIt: Boolean) {
        val valid = bookIds(list)
        ob(list).put(id, Json.array(books.distinct().filter { it in valid }))
        if (bumpIt) bump(list)
    }

    private fun removeOwn(list: JSONObject, id: String) {
        ob(list).remove(id)
        ol(list).remove(id)
    }

    private fun linkedEntry(list: JSONObject, id: String): JSONObject? = Json.str(ol(list), id)?.let { Lists.find(list, "in", "o", it) }

    /** Records the link of an own contact; a new link copies the received contact's address books. */
    private fun setLink(list: JSONObject, id: String, owner: String?) {
        val before = Json.str(ol(list), id)
        if (owner == null) {
            ol(list).remove(id)
            return
        }
        ol(list).put(id, owner)
        val entry = Lists.find(list, "in", "o", owner)
        if (entry != null && owner != before) ob(list).put(id, Json.array(strings(entry.opt("b"))))
    }

    fun effectiveOwnBooks(list: JSONObject, id: String): List<String> =
        linkedEntry(list, id)?.let { strings(it.opt("b")) } ?: strings(ob(list).opt(id))

    private fun item(row: Row, list: JSONObject) = JSONObject().put("id", row.id).put("version", row.version).put("updated", row.updated ?: JSONObject.NULL)
        .put("contact", row.contact).put("books", Json.array(effectiveOwnBooks(list, row.id)))

    private fun state(c: Ctx, list: JSONObject): JSONObject {
        val own = ob(list)
        val ownIds = own.keys().asSequence().toList()
        val books = Lists.arr(list, "ab").map { book ->
            val id = book.optString("id")
            var count = Lists.arr(list, "in").count { strings(it.opt("b")).contains(id) }
            for (o in ownIds) if (linkedEntry(list, o) == null && strings(own.opt(o)).contains(id)) count++
            JSONObject().put("id", id).put("name", book.opt("n")).put("auto", book.optBoolean("auto")).put("count", count)
        }
        val contacts = JSONObject()
        for (e in Lists.arr(list, "in")) contacts.put(e.optString("o"), Json.array(strings(e.opt("b"))))
        val ownOut = JSONObject()
        for (o in ownIds) ownOut.put(o, Json.array(strings(own.opt(o))))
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

    fun assignBooks(c: Ctx, body: JSONObject): JSONObject {
        val owners = strings(body.opt("owners")).toSet()
        val ownIds = strings(body.opt("own")).toSet()
        val add = strings(body.opt("add"))
        val remove = strings(body.opt("remove"))
        if (owners.isEmpty() && ownIds.isEmpty()) throw refuse(400, "invalid_request")
        return change(c) { list ->
            val valid = bookIds(list)
            if (!(add + remove).all { it in valid }) "book_not_found"
            else {
                var found = 0
                for (e in Lists.arr(list, "in")) {
                    if (e.optString("o") !in owners) continue
                    found++
                    e.put("b", Json.array((strings(e.opt("b")).filter { it !in remove } + add).distinct()))
                }
                val own = ob(list)
                for (id in ownIds) {
                    if (!own.has(id)) continue
                    found++
                    setOwnBooks(list, id, strings(own.opt(id)).filter { it !in remove } + add, false)
                }
                if (found == 0) "contact_not_found" else null
            }
        }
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
     */
    fun saveOwn(c: Ctx, body: JSONObject): JSONObject {
        val contact = clean(body.opt("contact")) ?: throw refuse(400, "invalid_contact")
        var stored: JSONObject? = null
        val photo = body.opt("photo")
        if (photo is String) {
            if (contact.has("lk")) throw refuse(400, "invalid_contact")
            val data = try { B64.dec(photo) } catch (e: IllegalArgumentException) { ByteArray(0) }
            if (data.isEmpty() || data.size > Photos.MAX_BYTES) throw refuse(415, "unsupported_image")
            stored = Photos.storePhoto(c, data, if (body.optString("photoType") == "image/png") "image/png" else "image/jpeg")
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

    private fun saveCleaned(c: Ctx, body: JSONObject, contact: JSONObject): JSONObject {
        var replaced: JSONObject? = null
        val books = requestedBooks(body)
        var id = Json.str(body, "id")?.takeIf { UUID_RE.matches(it) }?.lowercase()
        val version: Long
        val link = Json.str(contact, "lk")
        if (id == null) {
            if (rows(c).size >= MAX_CONTACTS) throw refuse(409, "too_many")
            val newId = UUID.randomUUID().toString()
            id = newId
            val r = c.v2("own/put", JSONObject().put("id", newId).put("data", seal(c, newId, contact)).put("version", 0))
            if (r.optInt("rc", -1) != 0) throw refuse(409, "conflict")
            version = r.optLong("version")
            Lists.update(c) { list ->
                setOwnBooks(list, newId, books ?: autoBooks(list), false)
                setLink(list, newId, link)
            }
        } else {
            val known = id
            val current = rows(c).firstOrNull { it.id == known } ?: throw refuse(404, "contact_not_found")
            val requested = (body.opt("version") as? Number)?.toLong() ?: -1
            val r = c.v2("own/put", JSONObject().put("id", known).put("data", seal(c, known, contact)).put("version", requested))
            if (r.optInt("rc", -1) != 0) {
                val list = Lists.load(c)
                val latest = rows(c).firstOrNull { it.id == known }
                val data = JSONObject().put("error", "conflict")
                if (latest != null) data.put("current", item(latest, list))
                throw monster.mycontact.android.api.ApiException(409, "conflict", data)
            }
            version = r.optLong("version")
            replaced = current.contact.optJSONObject("ph")
            Lists.update(c) { list ->
                if (books != null) setOwnBooks(list, known, books, true)
                setLink(list, known, link)
            }
        }
        replaced?.let { if (it.optString("id") != contact.optJSONObject("ph")?.optString("id")) Photos.deletePhoto(c, it) }
        return item(Row(id, version, Instant.now().toString(), contact), Lists.load(c))
    }

    fun deleteOwn(c: Ctx, body: JSONObject): JSONObject {
        val id = (Json.str(body, "id") ?: "").lowercase()
        val current = rows(c).firstOrNull { it.id == id } ?: throw refuse(404, "contact_not_found")
        val r = c.v2("own/delete", JSONObject().put("id", id).put("version", current.version))
        if (r.optInt("rc", -1) != 0) throw refuse(409, "conflict")
        Lists.update(c) { list -> removeOwn(list, id) }
        Photos.deletePhoto(c, current.contact.optJSONObject("ph"))
        return JSONObject().put("ok", true)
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
        val created = ArrayList<Pair<String, String?>>()
        var skipped = 0
        for (i in 0 until contacts.length()) {
            val contact = clean(contacts.opt(i))
            if (contact == null) {
                skipped++
                continue
            }
            if (!body.optBoolean("keepPhotos")) contact.remove("ph")
            if (!contact.has("ph") && !contact.has("lk")) {
                runCatching { importedPhoto(c, (contacts.opt(i) as? JSONObject)?.opt("photo")) }.getOrNull()?.let { contact.put("ph", it) }
            }
            val id = UUID.randomUUID().toString()
            val r = c.v2("own/put", JSONObject().put("id", id).put("data", seal(c, id, contact)).put("version", 0))
            if (r.optInt("rc", -1) == 0) created.add(id to Json.str(contact, "lk"))
            else {
                skipped++
                Photos.deletePhoto(c, contact.optJSONObject("ph"))
            }
        }
        if (created.isNotEmpty()) {
            Lists.update(c) { list ->
                val chosen = books ?: autoBooks(list)
                for ((id, link) in created) {
                    setOwnBooks(list, id, chosen, false)
                    setLink(list, id, link)
                }
            }
        }
        return JSONObject().put("created", created.size).put("skipped", skipped).put("ids", Json.array(created.map { it.first }))
    }
}
