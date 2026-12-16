package monster.mycontact.proxy

import monster.mycontact.android.api.ApiException
import monster.mycontact.android.e2e.B64
import monster.mycontact.android.e2e.Json
import monster.mycontact.android.e2e.Lists
import monster.mycontact.android.e2e.Log
import monster.mycontact.android.e2e.Own
import monster.mycontact.android.e2e.Photos
import monster.mycontact.android.sync.OwnMerge
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Changing own contacts through CardDAV (local-proxy-draft.md §11.4): PUT and DELETE of a card in one of the
 * account's address books, with a proxy key of scope "own" and the write switch of the client's password on (both
 * checked before: [CardDav], [Proxy.writer]). The vCard becomes an own contact with the app's code (Own.parseVcard,
 * as an import), merged into the stored one (what a vCard cannot show stays: the link, the address books, lines it
 * did not get), sealed and written with own/put as a compare-and-set; nothing here writes the connection list.
 *
 * - PUT of a new card (`If-None-Match: *`, or none and no card of that name): a new own contact with a random id in
 *   this address book (b = [book]); the client's card name stays its name ([Snapshot.hrefs]). 201.
 * - PUT of an existing card: `If-Match` with its ETag is required (none: 428, another: 412). When the contact changed
 *   on the server meanwhile (own/put rc 5) the current one is fetched and the client's change applied on top, field by
 *   field with the app's rule (OwnMerge.threeWay); where both changed a field the server's value stays and the
 *   client's goes into the note ("Changed on … through the local proxy at …"); at most 3 tries. 204.
 *   The answer carries the new ETag, except after such a merge (the client then fetches the merged card).
 * - A photo in the vCard: a new or changed one is normalised (at most 720×720, JPEG, no metadata, as the app) and
 *   stored sealed (photos/put; at most 2 MiB, 413; not an image: 415); a card without one removes the contact's
 *   photo. The photo replaced stays on the server (the apps' upkeep removes photos no contact names).
 * - DELETE: own/delete with the card's version (`If-Match` honoured; changed meanwhile: 412); a contact in several
 *   address books only leaves this one (own/put with the other books). Over the key's daily delete limit (200, the
 *   server's 409 limit): 403 with a text, nothing deleted.
 * - The server out of reach (or failing): 503 with Retry-After, nothing queued. The local copy changes only after the
 *   server took the write.
 */
class OwnWrites(private val proxy: Proxy, private val clock: () -> Long = System::currentTimeMillis) {

    /** An answer that ends a write early. */
    private class Answer(val response: CardDav.Response) : Exception(null, null, false, false)

    private fun answer(status: Int, text: String, headers: Map<String, String> = emptyMap()): Nothing =
        throw Answer(CardDav.Response(status, text, CardDav.TEXT, headers))

    // ------------------------------------------------------------------ PUT

    fun put(bookId: String, name: String, body: String, ifMatch: String?, ifNoneMatch: String?, by: String): CardDav.Response = guarded {
        proxy.writing { a, s -> putCard(a, s, bookId, name, body, ifMatch, ifNoneMatch, by) }
    }

    private fun putCard(a: Account, s: Snapshot, bookId: String, name: String, body: String, ifMatch: String?, ifNoneMatch: String?, by: String):
        Pair<CardDav.Response, Snapshot?> {
        val c = a.ctx
        val existing = s.cardsIn(bookId).firstOrNull { it.name == name }
        if (existing != null && existing.ownId == null) answer(403, CardDav.OWN_ONLY)
        if (existing == null) {
            if (!NAME.matches(name) || CardDav.reserved(name)) answer(403, "Not a name for a new contact here: letters, digits and . _ @ + = ~ -, ending in .vcf.")
            if (s.cards.any { it.name == name }) answer(409, "A contact of this name is in another address book; save the new one under another name.")
            if (ifMatch != null) answer(412, "No such contact (any more): load the address book again.")
        } else {
            if (ifNoneMatch != null && (ifNoneMatch.trim() == "*" || matches(ifNoneMatch, existing.etag))) answer(412, "This contact exists already.")
            if (ifMatch == null) answer(428, "A change needs If-Match with the contact's ETag.")
            if (!matches(ifMatch, existing.etag)) answer(412, "This contact was changed meanwhile: load it again.")
        }
        if (GROUP.containsMatchIn(body)) answer(403, "Contact groups cannot be made or changed here: address books are made in the app or on the web.")
        val parsed = Own.parseVcard(body)
        if (parsed.isEmpty()) answer(400, "No contact with a name, phone number or e-mail address (or a field is too long).")
        if (parsed.size > 1) answer(400, "One contact per card.")
        val incoming = parsed[0]
        val photo = incoming.remove("photo") as? JSONObject

        val list = Lists.load(c)
        if (bookId !in Own.knownBooks(list)) answer(404, "This address book is gone.")
        if (existing == null && s.cards.count { it.ownId != null } >= Own.MAX_CONTACTS) answer(507, "At most ${Own.MAX_CONTACTS} own contacts.")

        // the photo: kept when the card brings the one served, new when it brings another, removed when it brings none
        var image: ByteArray? = null
        var removePhoto = false
        if (photo != null) {
            val bytes = runCatching { B64.dec(photo.optString("data")) }.getOrNull() ?: answer(415, "The photo does not decode.")
            if (bytes.size > Photos.MAX_BYTES) answer(413, "The photo is larger than 2 MiB.")
            val same = existing?.let { s.photoOf(it) }?.data?.contentEquals(bytes) == true
            if (!same) image = normalizePhoto(bytes) ?: answer(415, "The photo is not an image this proxy can read (JPEG, PNG, GIF or BMP).")
        } else removePhoto = existing?.photo != null

        val id0 = existing?.ownId
        val base = existing?.stored
        val mine = fromVcard(base, incoming, id0, body)
        if (removePhoto) mine.remove("ph")
        val books = if (existing == null) listOf(bookId)
            else Own.contactBooks(list, id0!!, base).ifEmpty { listOf(bookId) }
        Own.clean(mine) ?: answer(400, "Not a valid contact (no name, a field too long, or a wrong birthday).")

        var uploaded: JSONObject? = null
        var committed = false
        try {
            if (image != null) {
                uploaded = Photos.storePhoto(c, image)
                mine.put("ph", uploaded)
            }
            var write = Own.withBooks(list, Own.clean(mine)!!, books)
            var id = id0 ?: UUID.randomUUID().toString()
            var version = existing?.version ?: 0L
            var from = base ?: JSONObject()
            var merged = false
            var done: Own.Written? = null
            val label = "Changed on $by through the local proxy at ${Proxy.day(clock())}"
            for (attempt in 1..TRIES) {
                val w = Own.put(c, id, write, version)
                if (w.ok) {
                    done = w
                    break
                }
                if (!w.changed) throw IllegalStateException("own/put answered rc ${w.rc}")
                if (existing == null) {
                    // the id is taken: by this very write when an answer was lost and the request sent again (Server
                    // retries), else (never by chance) another id
                    val there = Own.rows(c).firstOrNull { it.id == id }
                    if (there != null && Json.canonical(there.contact) == Json.canonical(write)) {
                        done = Own.Written(0, there.version)
                        break
                    }
                    id = UUID.randomUUID().toString()
                    continue
                }
                // changed on the server meanwhile: the client's change on top of the current one, the server's value
                // kept where both changed a field (the client's in the note)
                val current = Own.rows(c).firstOrNull { it.id == id } ?: answer(412, "This contact was deleted meanwhile (elsewhere).")
                val on = OwnMerge.threeWay(from, current.contact, write, label)
                val cleaned = Own.clean(on) ?: Own.clean(current.contact) ?: current.contact
                write = Own.withBooks(list, cleaned, Own.contactBooks(list, id, current.contact).ifEmpty { books })
                from = current.contact
                version = current.version
                merged = true
            }
            val w = done ?: answer(503, "The contact keeps being changed elsewhere; try again.", mapOf("Retry-After" to "5"))
            committed = true

            // the copy: this card as the next sync will make it
            val bookName = s.collections.filter { it.kind == "book" }.associate { it.id to it.name }
            val photos = LinkedHashMap(s.photos)
            val ref = write.optJSONObject("ph")
            val photoId = Json.str(ref, "id")?.lowercase()?.let { pid ->
                when {
                    uploaded != null && Json.str(uploaded, "id") == pid -> pid.also { photos[it] = VCards.Photo(image!!, "image/jpeg") }
                    photos.containsKey(pid) -> pid
                    else -> runCatching { Photos.image(ref, a.blobs) }.getOrNull()?.let { data ->
                        photos[pid] = VCards.Photo(data, if (Json.str(ref, "t") == "image/png") "image/png" else "image/jpeg")
                        pid
                    }
                }
            }
            val cardName = existing?.name ?: name
            val hrefs = LinkedHashMap(s.hrefs)
            if (cardName != Syncer.ownName(id)) hrefs[id] = cardName
            val card = Syncer.ownCard(id, w.version, write, cardName, Own.contactBooks(list, id, write).filter { it in bookName }, bookName, photoId)
            val cards = if (existing == null) s.cards + card else s.cards.map { if (it.ownId == id) card else it }
            // a new photo the merge did not keep is not needed
            if (uploaded != null && photoId != Json.str(uploaded, "id")) Photos.deletePhoto(c, uploaded)
            val headers = if (merged) emptyMap() else mapOf("ETag" to card.etag)
            Log.i(TAG, "Own contact ${if (existing == null) "created" else "changed"} by $by" + if (merged) " (merged with a change made elsewhere)" else "")
            // a bank account changed through CardDAV: any device with write access can do it (A11), so it is said loudly
            if (base != null && ibans(write) != ibans(base) && (ibans(write) - ibans(base)).isNotEmpty()) {
                Log.w(TAG, "The bank account of an own contact was changed by $by through CardDAV: check it before paying")
            }
            return CardDav.Response(if (existing == null) 201 else 204, headers = headers) to s.with(cards, photos, hrefs)
        } finally {
            if (!committed && uploaded != null) Photos.deletePhoto(c, uploaded)
        }
    }

    // ------------------------------------------------------------------ DELETE

    fun delete(bookId: String, name: String, ifMatch: String?, by: String): CardDav.Response = guarded {
        proxy.writing { a, s -> deleteCard(a, s, bookId, name, ifMatch, by) }
    }

    private fun deleteCard(a: Account, s: Snapshot, bookId: String, name: String, ifMatch: String?, by: String): Pair<CardDav.Response, Snapshot?> {
        val c = a.ctx
        val existing = s.cardsIn(bookId).firstOrNull { it.name == name } ?: answer(404, "No such contact.")
        val id = existing.ownId ?: answer(403, CardDav.OWN_ONLY)
        if (ifMatch != null && !matches(ifMatch, existing.etag)) answer(412, "This contact was changed meanwhile: load it again.")
        val list = Lists.load(c)
        val stored = existing.stored ?: JSONObject()
        val books = Own.contactBooks(list, id, stored)
        if (books.size > 1 && bookId in books) {
            // in other address books too: it only leaves this one
            val write = Own.withBooks(list, Own.clean(stored) ?: stored, books - bookId)
            val w = Own.put(c, id, write, existing.version)
            if (w.changed) answer(412, "This contact was changed meanwhile: load it again.")
            if (!w.ok) throw IllegalStateException("own/put answered rc ${w.rc}")
            val bookName = s.collections.filter { it.kind == "book" }.associate { it.id to it.name }
            val card = Syncer.ownCard(id, w.version, write, existing.name, Own.contactBooks(list, id, write).filter { it in bookName }, bookName, existing.photo)
            Log.i(TAG, "Own contact taken out of an address book by $by")
            return CardDav.Response(204) to s.with(s.cards.map { if (it.ownId == id) card else it }, s.photos, s.hrefs)
        }
        val w = Own.delete(c, id, existing.version)
        if (w.changed) answer(412, "This contact was changed meanwhile: load it again.")
        if (!w.ok) throw IllegalStateException("own/delete answered rc ${w.rc}")
        Log.i(TAG, "Own contact deleted by $by" + if (w.gone) " (it was gone already)" else "")
        return CardDav.Response(204) to s.with(s.cards.filter { it.ownId != id }, s.photos, s.hrefs - id)
    }

    // ------------------------------------------------------------------ errors

    private fun guarded(block: () -> CardDav.Response): CardDav.Response = try {
        block()
    } catch (e: Answer) {
        e.response
    } catch (e: Proxy.Unavailable) {
        CardDav.Response(503, "Cannot change contacts now: ${e.message} Try again later.", CardDav.TEXT, mapOf("Retry-After" to RETRY))
    } catch (e: ApiException) {
        when {
            e.status == 409 && e.code == "limit" -> CardDav.Response(403, LIMIT, CardDav.TEXT)
            e.status == 409 && e.code == "too_many" -> CardDav.Response(507, "At most ${Own.MAX_CONTACTS} own contacts.", CardDav.TEXT)
            e.status == 403 && e.code == "proxy_key_scope" -> CardDav.Response(403, "The server refused: this proxy key may not change contacts.", CardDav.TEXT)
            e.status == 401 -> CardDav.Response(403, "The proxy key no longer works (revoked?). Nothing was changed.", CardDav.TEXT)
            e.status >= 500 -> CardDav.Response(503, "The server cannot take the change now (${e.status}). Try again later.", CardDav.TEXT, mapOf("Retry-After" to RETRY))
            else -> {
                Log.w(TAG, "A write was refused: ${e.status} ${e.code}")
                CardDav.Response(502, "The server refused the change (${e.status} ${e.code ?: ""}).".replace(" )", ")"), CardDav.TEXT)
            }
        }
    } catch (e: java.io.IOException) {
        Log.w(TAG, "A write did not reach the server: ${e.message}")
        CardDav.Response(503, "The server cannot be reached; the change was not saved (or not confirmed). Try again later.", CardDav.TEXT,
            mapOf("Retry-After" to RETRY))
    }

    companion object {
        private const val TAG = "proxy.Writes"
        private const val TRIES = 3
        const val RETRY = "60"
        /** Card names a client may give a new contact (as the server's CardDAV). */
        val NAME = Regex("^[A-Za-z0-9._@+=~-]{1,200}\\.vcf$")
        private val GROUP = Regex("(?im)^(?:[A-Za-z0-9-]+\\.)?(?:X-ADDRESSBOOKSERVER-KIND|KIND)(?:;[^:\\r\\n]*)?:[ \\t]*group[ \\t]*\\r?$")
        const val LIMIT = "This proxy key has deleted 200 contacts today, the most the server allows a proxy key per day (UTC). Nothing was deleted; " +
            "delete more in the app or on the web, or here tomorrow."

        /** What a vCard shows of an own contact: these fields come from the card, the rest stays as stored. */
        /** Fields written as properties a plain CardDAV client may not know (X-…, KEY, IMPP, TZ, grouped URLs). */
        private val EXTENDED = listOf("sm", "im", "ba", "pa", "pk", "lg", "bk", "tx", "rl", "wl", "sz", "rh")
        private val EXTENSION_LINE = Regex("^(?:[A-Za-z0-9-]+\\.)?(?:X-(?!ABLABEL)|KEY[;:]|IMPP[;:]|TZ[;:]|RELATED[;:])", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
        private val FIELDS = listOf("n", "p", "m", "a", "w", "o", "e", "nk", "nt", "sm", "im", "ba", "pa", "pk", "lg", "bk", "tx", "rl", "wl", "sz", "rh")

        /** The IBANs of a contact's bank accounts (A11). */
        fun ibans(c: JSONObject): Set<String> = Json.objects(c.optJSONArray("ba")).mapNotNull { Json.str(it, "ib")?.uppercase(Locale.ROOT)?.filter { ch -> ch.isLetterOrDigit() } }
            .filter { it.isNotEmpty() }.toSet()

        /** If-Match / If-None-Match: a list of ETags (weak ones compared as strong) or "*". */
        fun matches(header: String, etag: String): Boolean = header.split(',').map { it.trim().removePrefix("W/") }.any { it == "*" || it == etag }

        /**
         * The own contact after a client's vCard: its fields replace the stored ones ([FIELDS]); its other lines (raw)
         * replace the stored ones, without those the proxy writes itself (CATEGORIES, KIND, X-ABShowAs, the UID the
         * proxy made up) and keeping stored ones the proxy never served (not one safe line); the link, the address
         * books and the photo stay as stored.
         */
        fun fromVcard(stored: JSONObject?, incoming: JSONObject, id: String?, body: String? = null): JSONObject {
            val out = stored?.let { Json.copy(it) } ?: JSONObject()
            // a client that drops what it does not know (no extension property left in the card at all) does not delete
            // the stored bank accounts, keys, sizes … with an edit of the name (security review 2026-12-14 A12)
            val drops = body != null && EXTENDED.none { incoming.has(it) } && !EXTENSION_LINE.containsMatchIn(body)
            for (f in FIELDS) {
                if (drops && f in EXTENDED) continue
                if (incoming.has(f)) out.put(f, incoming.get(f)) else out.remove(f)
            }
            val made = id?.let { "UID:mycontact-o-$it" }
            val raw = ArrayList<String>()
            for (line in Json.strings(incoming.optJSONArray("raw"))) {
                val upper = line.uppercase(Locale.ROOT)
                if (upper.startsWith("CATEGORIES:") || upper.startsWith("CATEGORIES;") || upper.startsWith("KIND:") || upper.startsWith("KIND;") ||
                    upper.startsWith("X-ABSHOWAS") || line.trim() == made) continue
                raw.add(line)
            }
            for (line in Json.strings(stored?.optJSONArray("raw"))) if (!VCards.safeRawLine(line) && line !in raw) raw.add(line)
            if (raw.isEmpty()) out.remove("raw") else out.put("raw", JSONArray(raw.take(200)))
            return out
        }

        /** Larger images are refused unread (a phone camera's 24 megapixels pass). */
        private const val MAX_PIXELS = 25_000_000L
        /** Images decoded at the same time (each takes up to some tens of MiB for a moment; security review M25). */
        private val DECODING = java.util.concurrent.Semaphore(2)

        /**
         * An image as photos are stored (e2e-spec §7.5, the app's PhotoNormalize): at most 720×720, JPEG, no metadata, a
         * transparent one on white; null if it does not decode (Java's ImageIO: JPEG, PNG, GIF, BMP), is larger than
         * [MAX_PIXELS] or cannot be decoded now (memory, too many at once). Large images are read subsampled, so the
         * decoded picture stays near 1440 pixels a side whatever the file says.
         */
        fun normalizePhoto(data: ByteArray): ByteArray? {
            if (!DECODING.tryAcquire(20, java.util.concurrent.TimeUnit.SECONDS)) return null
            return try {
                decodePhoto(data)
            } catch (e: Throwable) {
                // also OutOfMemoryError and StackOverflowError: this photo is refused, the proxy runs on
                null
            } finally {
                DECODING.release()
            }
        }

        private fun decodePhoto(data: ByteArray): ByteArray? {
            System.setProperty("java.awt.headless", "true")
            return javax.imageio.ImageIO.createImageInputStream(java.io.ByteArrayInputStream(data)).use { input ->
                val reader = javax.imageio.ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
                try {
                    reader.input = input
                    val fullW = reader.getWidth(0)
                    val fullH = reader.getHeight(0)
                    if (fullW <= 0 || fullH <= 0 || fullW.toLong() * fullH > MAX_PIXELS) return null
                    val param = reader.defaultReadParam
                    val step = maxOf(fullW, fullH) / 1440
                    if (step > 1) param.setSourceSubsampling(step, step, 0, 0)
                    val src = reader.read(0, param) ?: return null
                    val scale = minOf(1.0, 720.0 / maxOf(src.width, src.height))
                    val w = maxOf(1, Math.round(src.width * scale).toInt())
                    val h = maxOf(1, Math.round(src.height * scale).toInt())
                    val out = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
                    val g = out.createGraphics()
                    try {
                        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                        g.color = java.awt.Color.WHITE
                        g.fillRect(0, 0, w, h)
                        g.drawImage(src, 0, 0, w, h, null)
                    } finally {
                        g.dispose()
                    }
                    val bytes = java.io.ByteArrayOutputStream()
                    val writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next()
                    try {
                        javax.imageio.ImageIO.createImageOutputStream(bytes).use { o ->
                            writer.output = o
                            val p = writer.defaultWriteParam
                            p.compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
                            p.compressionQuality = 0.9f
                            writer.write(null, javax.imageio.IIOImage(out, null, null), p)
                        }
                    } finally {
                        writer.dispose()
                    }
                    bytes.toByteArray()
                } finally {
                    reader.dispose()
                }
            }
        }
    }
}
