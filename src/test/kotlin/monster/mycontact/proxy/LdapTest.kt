package monster.mycontact.proxy

import com.unboundid.ldap.sdk.Filter
import com.unboundid.ldap.sdk.LDAPConnection
import com.unboundid.ldap.sdk.LDAPException
import com.unboundid.ldap.sdk.ResultCode
import com.unboundid.ldap.sdk.SearchScope
import monster.mycontact.proxy.Fixtures.PERSONAL
import monster.mycontact.proxy.Fixtures.WORK
import monster.mycontact.proxy.Fixtures.anna
import monster.mycontact.proxy.Fixtures.bert
import monster.mycontact.proxy.Fixtures.carl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LdapTest {
    private val view = CardDav.View(Fixtures.snapshot(anna, bert, carl), null, null)

    private fun matching(filter: String, base: String = Ldap.CONTACTS) = Ldap.entries(view)
        .filter { it.parsedDN.isDescendantOf(base, false) && Filter.create(filter).matchesEntry(it) }.map { it.getAttributeValue("cn") }.sorted()

    @Test
    fun entries() {
        val e = Ldap.entry(anna, Ldap.CONTACTS)!!
        assertEquals("uid=mycontact-r-anna,ou=contacts,dc=mycontact,dc=monster", e.dn)
        assertEquals("Anna Schmidt", e.getAttributeValue("cn"))
        assertEquals("Schmidt", e.getAttributeValue("sn"))
        assertEquals("Anna", e.getAttributeValue("givenName"))
        assertEquals("+49 170 5550123", e.getAttributeValue("mobile"))
        assertEquals("anna@example.org", e.getAttributeValue("mail"))
        val company = Ldap.entry(Fixtures.card("o-acme.vcf", JSONObject().put("n", JSONObject().put("c", "ACME"))
            .put("p", JSONArray().put(JSONObject().put("t", "Work").put("n", "040 1"))).put("a", JSONArray().put(JSONObject().put("s", "A $ B \\ C").put("pc", "1").put("c", "X"))), WORK), Ldap.CONTACTS)!!
        assertEquals("ACME", company.getAttributeValue("sn"))
        assertEquals("ACME", company.getAttributeValue("o"))
        assertEquals("040 1", company.getAttributeValue("telephoneNumber"))
        assertEquals("A \\24 B \\5C C$1 X", company.getAttributeValue("postalAddress"))
        assertNull(Ldap.entry(Fixtures.card("o-empty.vcf", JSONObject(), WORK), Ldap.CONTACTS))
    }

    @Test
    fun filters() {
        assertEquals(listOf("Anna Schmidt"), matching("(cn=*schm*)"))
        assertEquals(listOf("Anna Schmidt", "Bert Meier"), matching("(|(mobile=*5550*)(telephoneNumber=*5550*))"))
        assertEquals(listOf("Carl Nowak"), matching("(&(objectClass=inetOrgPerson)(mail=carl@*))"))
        assertEquals(listOf("Bert Meier", "Carl Nowak"), matching("(&(objectClass=person)(!(givenName=Anna)))"))
        assertEquals(listOf("Anna Schmidt", "Bert Meier"), matching("(objectClass=inetOrgPerson)", "ou=$WORK," + Ldap.BOOKS))
        assertEquals(listOf("Anna Schmidt", "Carl Nowak"), matching("(objectClass=inetOrgPerson)", "ou=$PERSONAL," + Ldap.BOOKS))
        // every contact once under ou=contacts, though Anna is in two books
        assertEquals(3, matching("(objectClass=inetOrgPerson)").size)
    }

    @Test
    fun overTheWire() {
        val ldap = Ldap({ view }, { "s3cret-local" })
        val port = ldap.start("127.0.0.1", 0)
        try {
            LDAPConnection("127.0.0.1", port).use { c ->
                // the root DSE without a bind; contacts only after one
                assertEquals(Ldap.BASE, c.getRootDSE()!!.getAttributeValue("namingContexts"))
                try {
                    c.search(Ldap.CONTACTS, SearchScope.SUB, "(cn=*)")
                    fail("searched without a bind")
                } catch (e: LDAPException) {
                    assertEquals(ResultCode.INSUFFICIENT_ACCESS_RIGHTS, e.resultCode)
                }
                try {
                    c.bind("cn=monster", "wrong")
                    fail("bound with a wrong password")
                } catch (e: LDAPException) {
                    assertEquals(ResultCode.INVALID_CREDENTIALS, e.resultCode)
                }
                c.bind("cn=monster", "s3cret-local")
                val r = c.search(Ldap.CONTACTS, SearchScope.SUB, "(|(cn=*anna*)(mail=carl*))", "cn", "mail")
                assertEquals(setOf("Anna Schmidt", "Carl Nowak"), r.searchEntries.map { it.getAttributeValue("cn") }.toSet())
                assertNull(r.searchEntries[0].getAttribute("telephoneNumber"))
                try {
                    c.delete("uid=mycontact-r-anna," + Ldap.CONTACTS)
                    fail("deleted")
                } catch (e: LDAPException) {
                    assertEquals(ResultCode.UNWILLING_TO_PERFORM, e.resultCode)
                }
            }
        } finally {
            ldap.stop()
        }
    }

    @Test
    fun unboundConnectionsAreClosedAndCapped() {
        val ldap = Ldap({ view }, { "s3cret-local" })
        val port = ldap.start("127.0.0.1", 0)
        try {
            val idle = LDAPConnection("127.0.0.1", port)
            val bound = LDAPConnection("127.0.0.1", port).also { it.bind("cn=monster", "s3cret-local") }
            Thread.sleep(300)
            // an hour later in the reaper's view: the unbound one goes, the bound one only after its idle time
            ldap.reap(System.currentTimeMillis() + Ldap.BIND_SECONDS * 1000 + 1)
            Thread.sleep(300)
            assertTrue(runCatching { idle.getRootDSE() }.isFailure || !idle.isConnected)
            assertEquals(1, bound.search(Ldap.CONTACTS, SearchScope.SUB, "(cn=Anna*)").entryCount)
            bound.close()
            // more than allowed from one address (loopback: PER_LOOPBACK) are refused
            val many = (0 until Ldap.PER_LOOPBACK + 3).mapNotNull { runCatching { LDAPConnection("127.0.0.1", port).also { c -> c.getRootDSE() } }.getOrNull() }
            assertTrue("${many.size}", many.size <= Ldap.PER_LOOPBACK)
            many.forEach { it.close() }
        } finally {
            ldap.stop()
        }
    }

    @Test
    fun beforeTheFirstSync() {
        val empty = CardDav.View(null, null, null)
        assertEquals(3, Ldap.entries(empty).size)
        assertTrue(Ldap.entries(empty).none { it.hasObjectClass("person") })
    }

    private fun len(n: Int): ByteArray = if (n < 128) byteArrayOf(n.toByte()) else {
        var v = n
        val b = ArrayList<Byte>()
        while (v > 0) { b.add(0, (v and 0xff).toByte()); v = v shr 8 }
        byteArrayOf((0x80 or b.size).toByte()) + b.toByteArray()
    }

    private fun tlv(tag: Int, value: ByteArray): ByteArray = byteArrayOf(tag.toByte()) + len(value.size) + value

    /** A search request whose filter is (objectClass=*) inside [depth] NOTs, as bytes. */
    private fun nestedSearch(depth: Int): ByteArray {
        var f = tlv(0x87, "objectClass".toByteArray())
        repeat(depth) { f = tlv(0xA2, f) }
        val zero = byteArrayOf(0)
        val body = tlv(0x04, Ldap.CONTACTS.toByteArray()) + tlv(0x0A, byteArrayOf(2)) + tlv(0x0A, zero) + tlv(0x02, zero) + tlv(0x02, zero) + tlv(0x01, zero) + f + tlv(0x30, ByteArray(0))
        return tlv(0x30, tlv(0x02, byteArrayOf(1)) + tlv(0x63, body))
    }

    /** Security review M12: deeply nested filters neither kill a thread loudly nor are they matched. */
    @Test
    fun nestedFilters() {
        // counted without recursion
        var f = Filter.createPresenceFilter("cn")
        assertEquals(1, Ldap.depth(f))
        assertEquals(3, Ldap.depth(Filter.create("(&(cn=a)(|(sn=b)(!(mail=c))))")) - 1)
        repeat(Ldap.MAX_FILTER_DEPTH) { f = Filter.createNOTFilter(f) }
        assertTrue(Ldap.depth(f) > Ldap.MAX_FILTER_DEPTH)

        val ldap = Ldap({ view }, { "s3cret-local" })
        val port = ldap.start("127.0.0.1", 0)
        try {
            // after a bind: a filter nested deeper than the cap is refused, one below it answers
            LDAPConnection("127.0.0.1", port).use { c ->
                c.bind("cn=any", "s3cret-local")
                var deep = Filter.createPresenceFilter("cn")
                repeat(Ldap.MAX_FILTER_DEPTH + 8) { deep = Filter.createNOTFilter(deep) }
                try {
                    c.search(Ldap.CONTACTS, SearchScope.SUB, deep)
                    fail("a deeply nested filter was matched")
                } catch (e: LDAPException) {
                    assertEquals(ResultCode.ADMIN_LIMIT_EXCEEDED, e.resultCode)
                }
                assertEquals(3, c.search(Ldap.CONTACTS, SearchScope.SUB, "(!(!(cn=*)))").entryCount)
            }
            // before any bind: messages over the size cap, or nested as deeply as the cap allows, end that connection
            // (or get an ordinary refusal) within moments; many of them do not lock the address out
            for (depth in listOf(1500, 2500, 6000, 20000)) {
                repeat(Ldap.PER_LOOPBACK + 6) {
                    java.net.Socket("127.0.0.1", port).use { s ->
                        s.soTimeout = 5000
                        try {
                            s.getOutputStream().write(nestedSearch(depth))
                            s.getOutputStream().flush()
                        } catch (_: java.net.SocketException) {
                            return@use // closed by the proxy while the message was still going out (macOS says so here)
                        }
                        val buf = ByteArray(4096)
                        // an answer (refused: not bound) or the end of the stream; never a hang until the idle timeout
                        try {
                            s.getInputStream().read(buf)
                        } catch (e: java.net.SocketTimeoutException) {
                            fail("no answer and no close for a filter nested $depth deep")
                        } catch (_: java.io.IOException) {
                            // reset by the proxy: closed
                        }
                    }
                }
            }
            // the service is still there for this address (the closed connections are counted off within moments: the
            // proxy notices each end on its own thread, so on a busy machine the first try may still find the address full)
            var answered = 0
            val until = System.currentTimeMillis() + 10_000
            while (answered == 0) {
                try {
                    LDAPConnection("127.0.0.1", port).use { c ->
                        c.bind("cn=any", "s3cret-local")
                        answered = c.search(Ldap.CONTACTS, SearchScope.SUB, "(cn=*)").entryCount
                    }
                } catch (e: LDAPException) {
                    if (System.currentTimeMillis() > until) throw e
                    Thread.sleep(200)
                }
            }
            assertEquals(3, answered)
        } finally {
            ldap.stop()
        }
    }
}
