package monster.mycontact.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xbill.DNS.DClass
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Opcode
import org.xbill.DNS.Rcode
import org.xbill.DNS.Section
import org.xbill.DNS.TSIG
import org.xbill.DNS.TXTRecord
import org.xbill.DNS.Type
import java.util.Base64

/** The RFC 2136 update the ACME client sends for DNS-01, as a DNS server sees it on the wire. */
class Rfc2136Test {
    private val secret = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })

    @Test
    fun addAndDelete() {
        val tsig = Rfc2136.tsig("hmac-sha256", "acme-key", secret)
        val wire = Rfc2136.addTxt("example.com", "_acme-challenge.contacts.example.com", "digest-123", tsig).toWire(65535)
        val m = Message(wire)
        assertEquals(Opcode.UPDATE, m.header.opcode)
        // zone section: example.com SOA IN
        val zone = m.getSection(Section.ZONE).single()
        assertEquals(Name.fromString("example.com."), zone.name)
        assertEquals(Type.SOA, zone.type)
        // update section: only the new record (class IN, TTL 60); other TXT values there stay
        val up = m.getSection(Section.UPDATE)
        assertEquals(1, up.size)
        assertEquals(Name.fromString("_acme-challenge.contacts.example.com."), up[0].name)
        val txt = up[0] as TXTRecord
        assertEquals(DClass.IN, txt.dClass)
        assertEquals(60L, txt.ttl)
        assertEquals(listOf("digest-123"), txt.strings)
        // signed with the key: the server's check passes, another secret's fails
        val sig = m.tsig!!
        assertEquals(Name.fromString("acme-key."), sig.name)
        assertEquals(TSIG.HMAC_SHA256, sig.algorithm)
        assertEquals(Rcode.NOERROR, TSIG(TSIG.HMAC_SHA256, Name.fromString("acme-key."), secret).verify(m, wire, null))
        val wrong = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
        assertEquals(Rcode.BADSIG, TSIG(TSIG.HMAC_SHA256, Name.fromString("acme-key."), wrong).verify(Message(wire), wire, null))

        // the delete removes only its own value (class NONE, RFC 2136 §2.5.4)
        val del = Message(Rfc2136.deleteTxt("example.com.", "_acme-challenge.contacts.example.com.", "digest-123", tsig).toWire(65535))
        val d = del.getSection(Section.UPDATE).single() as TXTRecord
        assertEquals(DClass.NONE, d.dClass)
        assertEquals(Type.TXT, d.type)
        assertEquals(listOf("digest-123"), d.strings)
        assertTrue(del.tsig != null)
        assertTrue(Rfc2136.weak("hmac-md5") && Rfc2136.weak("HMAC-SHA1") && !Rfc2136.weak("hmac-sha256"))
    }

    @Test
    fun settings() {
        val s = TlsSettings(mode = "acme", domain = "contacts.example.com", dnsServer = "ns1.example.com", tsigName = "acme-key")
        assertEquals("example.com", s.zoneName())
        assertEquals("acme://letsencrypt.org", s.directoryUrl())
        assertEquals("acme://letsencrypt.org/staging", s.copy(directory = "staging").directoryUrl())
        assertEquals("the TSIG secret", s.acmeProblem(false))
        assertNull(s.acmeProblem(true))
        assertEquals("a domain name, e.g. contacts.example.com", s.copy(domain = "localhost").acmeProblem(true))
        assertEquals("a TSIG algorithm (hmac-sha256, hmac-sha512 …)", s.copy(tsigAlgorithm = "rot13").acmeProblem(true))
        assertNull(s.copy(challenge = "http", dnsServer = "").acmeProblem(false))
        assertEquals(s, TlsSettings.fromJson(s.toJson()))
    }
}
