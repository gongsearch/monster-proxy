package monster.mycontact.proxy

import monster.mycontact.android.e2e.B64
import monster.mycontact.android.e2e.Contact
import monster.mycontact.android.e2e.Ctx
import monster.mycontact.android.e2e.Json
import monster.mycontact.android.e2e.Lists
import monster.mycontact.android.e2e.Log
import monster.mycontact.android.e2e.Own
import monster.mycontact.android.e2e.Photos
import monster.mycontact.android.e2e.Sharing
import monster.mycontact.android.e2e.Store
import monster.mycontact.android.sync.OwnMerge
import org.json.JSONObject

/**
 * One sync: what the account sees in the app, opened with the app's own code (e2e-spec §7.2–7.4, §7.6, §7.9, §9).
 * Only reading routes are called (the proxy key's scope). Received contacts come from owner-signed mailbox keys with
 * the account's pinned fingerprints and rotation statements (Sharing.incomingViews, Lists.bundles); an entry with an
 * individual mail address gets the address from the owner-signed key's pa, else it is left out (Alias.merge).
 */
object Syncer {
    private const val TAG = "proxy.Sync"
    private fun s(v: Any?): String = if (v == null || v == JSONObject.NULL) "" else v.toString()

    /**
     * Reads everything and makes the next snapshot. [previous]: the last one (its photos are reused, and a received
     * contact whose view cannot be read right now, e.g. while its owner re-keys, keeps its last state, at most
     * [Snapshot.KEEP_UNREADABLE] long). [trust]: what the proxy learnt before (pins, mailboxes seen signed); without
     * it the previous snapshot's pins.
     */
    fun sync(c: Ctx, blobs: Photos.Blobs, previous: Snapshot?, now: Long = System.currentTimeMillis(), trust: State.Trust? = null): Snapshot {
        val problems = ArrayList<String>()
        // the list, the inbox merged for reading only (never written: the key is read-only)
        val list = Lists.load(c)
        // pins this proxy learnt before (the account's own list wins where it has one): a key the server swaps for
        // one of them shows as changed, as in the app (local-proxy-draft.md §4)
        val fps = list.optJSONObject("fps") ?: JSONObject().also { list.put("fps", it) }
        val learnt = trust?.takeIf { it.userId == c.userId }?.pins ?: previous?.takeIf { it.userId == c.userId }?.pins ?: emptyMap()
        for ((id, fp) in learnt) if (!fps.has(id)) fps.put(id, fp)
        // a converted mailbox (list.mig) whose key this proxy once saw signed: no unsigned key from now on. The app
        // drops it from mig itself, which a read-only key cannot write; so it goes from this copy of the list only.
        val signedBefore = trust?.takeIf { it.userId == c.userId }?.signed ?: emptySet()
        val mig = list.optJSONObject("mig")
        if (mig != null) for (m in signedBefore) mig.remove(m)
        val converted = mig?.keySet()?.toSet() ?: emptySet()

        val profile = Store.loadProfile(c)
        val received = Sharing.incomingViews(c, list)
        val signed = LinkedHashSet(signedBefore)
        for (x in received) {
            val m = s(x.entry.opt("m"))
            if (m !in converted || x.key == null) continue
            // its key opened: signed (checked) or unsigned (allowed by mig); which one, the box says
            val opened = runCatching { Lists.openBox(c, list, "mailbox:$m", B64.dec(x.mailbox.getString("wrappedKey"))).opened.signed() }.getOrDefault(false)
            if (opened) signed.add(m)
        }
        val own = Own.rows(c)
        val phonebooks = try {
            PhonebookReader.read(c, list)
        } catch (e: Exception) {
            Log.w(TAG, "The phonebooks are not readable", e)
            problems.add("The shared phonebooks could not be read: ${e.message}")
            null
        }

        val books = Lists.arr(list, "ab").map { AddressBook(s(it.opt("id")), PhonebookReader.cleanName(it.opt("n"), 200) ?: Lists.DEFAULT_BOOK, "book") }
            .filter { AddressBook.ID.matches(it.id) }
        val bookName = books.associate { it.id to it.name }
        fun inBooks(ids: List<String>) = ids.filter { it in bookName }

        // photos: those of the last snapshot are kept (a photo id names one image for good), new ones fetched
        val photos = LinkedHashMap<String, VCards.Photo>()
        fun photo(ref: JSONObject?): String? {
            val id = Json.str(ref, "id")?.lowercase() ?: return null
            if (photos.containsKey(id)) return id
            previous?.photos?.get(id)?.let { photos[id] = it; return id }
            return try {
                val data = Photos.image(ref, blobs) ?: return null
                photos[id] = VCards.Photo(data, if (Json.str(ref, "t") == "image/png") "image/png" else "image/jpeg")
                id
            } catch (e: Exception) {
                Log.w(TAG, "A photo is not readable", e)
                null
            }
        }

        val cards = ArrayList<Card>()
        val kept = LinkedHashMap<String, Long>()
        val previousCards = previous?.takeIf { it.userId == c.userId }?.cards?.associateBy { it.name } ?: emptyMap()

        // the account's own card: in its first address book
        val me = Contact.withLists(profile.profile)
        me.remove("k")
        val firstBook = books.firstOrNull()?.id
        if (firstBook != null) {
            cards.add(Card("me.vcf", "mycontact-me-" + c.userId, cleanOwn(me), photo(profile.photo), listOf(firstBook), listOf(bookName.getValue(firstBook))))
        }

        // received contacts (active mailboxes), with the account's additions (own contacts linked to them) merged in
        val active = received.map { s(it.entry.opt("o")) }.toSet()
        val additions = LinkedHashMap<String, JSONObject>()
        for (row in own) {
            val link = Json.str(row.contact, "lk")
            if (link != null && link in active && link !in additions) additions[link] = row.contact
        }
        for (x in received) {
            val owner = s(x.entry.opt("o"))
            val name = "r-$owner.vcf"
            val ids = inBooks(Json.strings(x.entry.optJSONArray("b")))
            val view = x.contact
            if (view == null) {
                // not readable right now (a key being renewed, a changed key waiting for the user): the last state stays,
                // for at most KEEP_UNREADABLE
                val since = previous?.kept?.get(name) ?: now
                val last = previousCards[name]
                if (last != null && now - since < Snapshot.KEEP_UNREADABLE) {
                    cards.add(Card(last.name, last.uid, last.contact, last.photo?.also { p -> previous!!.photos[p]?.let { ph -> photos[p] = ph } },
                        ids, ids.map { b -> bookName.getValue(b) }))
                    kept[name] = since
                    problems.add("A received contact is not readable right now ($owner); its last state is kept since ${day(since)}, at most 30 days")
                } else problems.add("A received contact is not readable right now ($owner)" + if (last != null) "; its last state is no longer kept (30 days)" else "")
                continue
            }
            var contact = Json.copy(view)
            contact.remove("raw") // lines copied as they are: only from the user's own cards, never from someone else's
            additions[owner]?.let { extra ->
                val e = Json.copy(extra)
                e.remove("lk")
                e.remove("ph") // additions have no photo of their own: the received contact's shows
                contact = OwnMerge.withAdditions(contact, e) // with what the user changed or hid for themselves
            }
            cards.add(Card(name, "mycontact-r-$owner", contact, photo(x.photo), ids, ids.map { bookName.getValue(it) }))
        }

        // own contacts (not those that are additions to an active received contact); a name a CardDAV client gave one
        // made through the proxy stays
        val hrefsBefore = previous?.takeIf { it.userId == c.userId }?.hrefs ?: emptyMap()
        val hrefs = LinkedHashMap<String, String>()
        for (row in own) {
            val link = Json.str(row.contact, "lk")
            if (link != null && link in active) continue
            val name = hrefsBefore[row.id]?.also { hrefs[row.id] = it } ?: ownName(row.id)
            val ph = row.contact.optJSONObject("ph")
            cards.add(ownCard(row.id, row.version, row.contact, name, inBooks(Own.effectiveOwnBooks(list, row.id, row.contact)), bookName, photo(ph)))
        }

        // shared phonebooks, each its own collection; when they cannot be read now, the last state stays
        val collections = ArrayList<AddressBook>(books)
        if (phonebooks != null) {
            for (pb in phonebooks) {
                val col = "pb-" + pb.id
                if (!AddressBook.ID.matches(col)) continue
                collections.add(AddressBook(col, pb.name, "phonebook"))
                for (m in pb.entries) {
                    val contact = Json.copy(m.contact)
                    contact.remove("raw") // a phonebook's card comes from others
                    cards.add(Card(m.uid + ".vcf", m.uid, contact, null, listOf(col), emptyList()))
                }
            }
        } else if (previous != null && previous.userId == c.userId) {
            for (col in previous.collections.filter { it.kind == "phonebook" }) {
                collections.add(col)
                cards.addAll(previous.cardsIn(col.id))
            }
        }

        val pins = LinkedHashMap<String, String>()
        for (k in fps.keySet()) Json.str(fps, k)?.let { pins[k] = it }
        return Snapshot(now, c.userId, VCards.displayName(me), collections, cards, photos, pins, problems, kept, signed, hrefs)
    }

    /** The card name of an own contact that has no name of a client's. */
    fun ownName(id: String) = "o-$id.vcf"

    /**
     * The card of an own contact [id] as stored ([stored], at [version]): in the address books [books] (ids the
     * snapshot has; [bookName] their names), with the photo [photoId] (an id of the snapshot's photos, or null).
     */
    fun ownCard(id: String, version: Long, stored: JSONObject, name: String, books: List<String>, bookName: Map<String, String>, photoId: String?): Card {
        val contact = Json.copy(stored)
        contact.remove("lk")
        contact.remove("ph")
        return Card(name, uidOf(contact, id), cleanOwn(contact), photoId, books, books.map { bookName.getValue(it) }, id, version, Json.copy(stored))
    }

    private fun day(ms: Long) = java.time.Instant.ofEpochMilli(ms).toString().substring(0, 10)

    /** The UID of an own contact: the one its client gave it (kept in its raw lines), else ours. */
    fun uidOf(contact: JSONObject, id: String): String {
        for (line in Json.strings(contact.optJSONArray("raw"))) if (line.regionMatches(0, "UID:", 0, 4, ignoreCase = true)) return line.substring(4).trim()
        return "mycontact-o-$id"
    }

    /** Lists the vCard does not need (the profile's group visibility, ids). */
    private fun cleanOwn(c: JSONObject): JSONObject {
        for (list in listOf("p", "m", "a", "w", "o", "e", "sm", "im", "ba", "pa", "pk", "lg", "bk", "tx", "rl", "wl", "sz")) {
            val a = c.optJSONArray(list) ?: continue
            for (e in Json.objects(a)) e.remove("g")
        }
        return c
    }
}
