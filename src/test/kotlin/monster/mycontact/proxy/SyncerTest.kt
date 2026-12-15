package monster.mycontact.proxy

import monster.mycontact.android.e2e.Json
import monster.mycontact.android.e2e.ListMarks
import monster.mycontact.android.e2e.Photos
import monster.mycontact.crypto.Identity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SyncerTest {
    @Before
    fun memoryMarks() {
        ListMarks.store = object : ListMarks.Store {
            private val m = HashMap<String, Long>()
            override fun get(name: String) = m[name]
            override fun put(name: String, value: Long) { m[name] = value }
            override fun remove(name: String) { m.remove(name) }
        }
    }

    private fun sync(w: World, previous: Snapshot? = null, trust: State.Trust? = null, now: Long = System.currentTimeMillis()): Snapshot {
        val ctx = Account.open(ProxyKey.parse(w.keyText), w.transport)
        return Syncer.sync(ctx, Photos.Blobs { w.blobs(it) }, previous, now, trust)
    }

    @Test
    fun convertedMailboxOnceSignedStaysSigned() {
        val w = World()
        w.mig = org.json.JSONObject().put(w.mailbox, 1)
        // an unsigned (converted) key is taken while mig lists the mailbox and the proxy never saw it signed
        w.signedKey = false
        val unsigned = sync(w)
        assertNotNull(unsigned.cards.firstOrNull { it.name == "r-${w.bob}.vcf" })
        assertTrue(unsigned.signed.isEmpty())
        // the owner re-keys: signed; the proxy remembers it (the app would drop it from mig, a read-only key cannot)
        w.signedKey = true
        val signed = sync(w, unsigned)
        assertEquals(setOf(w.mailbox), signed.signed)
        // the server slips in an unsigned key again, mig still lists the mailbox: refused, the last state kept
        w.signedKey = false
        val t0 = System.currentTimeMillis()
        val again = sync(w, signed, State.Trust(w.me, signed.pins, signed.signed), t0)
        assertTrue(again.problems.any { it.contains("not readable") })
        assertEquals(t0, again.kept["r-${w.bob}.vcf"])
        // kept at most 30 days
        val later = sync(w, again, State.Trust(w.me, again.pins, again.signed), t0 + Snapshot.KEEP_UNREADABLE + 1)
        assertNull(later.cards.firstOrNull { it.name == "r-${w.bob}.vcf" })
    }

    @Test
    fun whatTheAccountSees() {
        val w = World()
        val s = sync(w)
        assertEquals(w.me, s.userId)
        assertEquals("Mia Me", s.title)
        assertEquals(listOf("Personal", "Work", "Office"), s.collections.map { it.name })

        // my own card, in the first address book, with my photo
        val me = s.cards.first { it.name == "me.vcf" }
        assertEquals(listOf(w.book1), me.collections)
        assertNotNull(s.photoOf(me))
        assertFalse("the profile's group visibility stays out", me.contact.toString().contains("\"g\":[\"g1\"]"))

        // Bob: the individual address from the owner-signed key's pa, the entry without one left out, my additions merged
        val bob = s.cards.first { it.name == "r-${w.bob}.vcf" }
        val mails = Json.objects(bob.contact.optJSONArray("m")).map { it.optString("a") }
        assertEquals(listOf("bob.abcdefgh@bob.example", "bob@work.example"), mails)
        assertEquals("met at the fair", bob.contact.optString("nt"))
        assertEquals(2, bob.contact.getJSONArray("p").length())
        assertEquals(listOf(w.book1, w.book2), bob.collections)
        assertEquals(listOf("Personal", "Work"), bob.categories)
        assertTrue(w.photo.contentEquals(s.photoOf(bob)!!.data))

        // own contacts: the one linked to Bob is not a card of its own
        assertNotNull(s.cards.firstOrNull { it.name == "o-${w.ownId}.vcf" && it.collections == listOf(w.book2) })
        assertNull(s.cards.firstOrNull { it.name == "o-${w.linkedId}.vcf" })

        // the phonebook: the same number from two members is one entry
        val pb = s.cardsIn("pb-${w.pbId}")
        assertEquals(1, pb.size)
        assertEquals(1, pb[0].contact.getJSONArray("p").length())

        // only reading routes, the pin learnt
        assertTrue(w.calls.toString(), w.calls.all { it in World.READ_ROUTES || it.startsWith("/api/v2/photos/blob/") })
        assertEquals(monster.mycontact.android.e2e.Lists.fingerprint(w.bobId.bundle()), s.pins[w.bob])
    }

    @Test
    fun aMailboxKeyNotFromItsOwnerGivesNoAddresses() {
        val w = World()
        val server = Identity.generate()
        // the key comes signed by me (as a client re-wraps it for itself) instead of the owner: pa is not taken
        w.mailboxSigner = { w.myId }
        val s = sync(w)
        val bob = s.cards.first { it.name == "r-${w.bob}.vcf" }
        assertEquals(listOf("bob@work.example"), Json.objects(bob.contact.optJSONArray("m")).map { it.optString("a") })
        // signed by someone else entirely: the contact is not readable, and nothing is shown for it
        w.mailboxSigner = { server }
        val t = sync(w)
        assertNull(t.cards.firstOrNull { it.name == "r-${w.bob}.vcf" })
        assertTrue(t.problems.isNotEmpty())
    }

    @Test
    fun aKeySwappedByTheServerIsRefusedWithThePinOfThisProxy() {
        val w = World()
        val first = sync(w)
        // the server now hands out another key for Bob, and the mailbox key is signed with it: the pin of the first
        // sync (kept by the proxy, the account's list has none) refuses it, and the last state stays
        val fake = Identity.generate()
        w.bobServed = { fake }
        w.mailboxSigner = { fake }
        w.view.getJSONObject("c").getJSONObject("n").put("g", "Mallory")
        val second = sync(w, first)
        val bob = second.cards.first { it.name == "r-${w.bob}.vcf" }
        assertEquals("Bob", bob.contact.getJSONObject("n").getString("g"))
        assertEquals(first.pins[w.bob], second.pins[w.bob])
        // without the proxy's pin the new key would have been taken on first use
        val fresh = sync(w)
        assertEquals("Mallory", fresh.cards.first { it.name == "r-${w.bob}.vcf" }.contact.getJSONObject("n").getString("g"))
    }

    @Test
    fun changesGiveSyncTokens() {
        val w = World()
        val log = ChangeLog.fresh()
        val a = sync(w)
        assertTrue(log.advance(a))
        val t1 = log.token()
        assertFalse("nothing changed", log.advance(sync(w, a)))
        assertEquals(t1, log.token())
        // a field of the contact (an unknown one is dropped by Contact.cleanReceived, security review K3)
        w.view.getJSONObject("c").getJSONObject("n").put("g", "Robert")
        w.ownContacts.remove(w.ownId)
        val b = sync(w, a)
        assertTrue(log.advance(b))
        val (changed, removed) = log.changes(w.book2, log.since(t1)!!)
        assertEquals(listOf("r-${w.bob}.vcf"), changed)
        assertEquals(listOf("o-${w.ownId}.vcf"), removed)
    }
}
