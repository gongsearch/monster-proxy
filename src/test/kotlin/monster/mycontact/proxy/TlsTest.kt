package monster.mycontact.proxy

import com.unboundid.ldap.sdk.LDAPConnection
import com.unboundid.ldap.sdk.SearchScope
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class TlsTest {
    private val dir = Files.createTempDirectory("monster-proxy-tls").toFile()

    /** A client that accepts exactly the certificate with this fingerprint (as a user who compared it). */
    private fun pinned(fingerprint: String): SSLContext {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = throw UnsupportedOperationException()
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                if (Tls.fingerprint(chain[0]) != fingerprint) throw java.security.cert.CertificateException("not the pinned certificate")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(tm), null) }
    }

    @Test
    fun oddMachineNames() {
        // names a certificate cannot carry are left out; the certificate is made all the same
        val dir = java.nio.file.Files.createTempDirectory("tls-odd").toFile()
        val t = Tls.make(dir, listOf("bad name_with,odd=chars+", "fe80::1%lo0", "x".repeat(300), "ok-host", "10.0.0.7"))
        assertTrue(t.dnsNames().containsAll(listOf("localhost", "ok-host")))
        assertTrue(t.dnsNames().none { it.contains(' ') || it.length > 253 })
        assertTrue(t.certificate.subjectAlternativeNames.any { it[0] == 7 && it[1] == "10.0.0.7" })
        dir.deleteRecursively()
    }

    @Test
    fun selfSigned() {
        val t = Tls.make(dir, listOf("monster-box", "monster-box.local", "192.168.1.2"))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(File(dir, Tls.KEY).toPath())))
        assertEquals(t.fingerprint, MessageDigest.getInstance("SHA-256").digest(t.certificate.encoded).joinToString(":") { "%02X".format(it) })
        assertEquals(95, t.fingerprint.length)
        assertTrue(t.dnsNames().containsAll(listOf("localhost", "monster-box", "monster-box.local")))
        assertTrue(t.certificate.subjectAlternativeNames.any { it[0] == 7 && it[1] == "192.168.1.2" })
        assertTrue(t.notAfter > System.currentTimeMillis() + 9L * 365 * 86_400_000L)
        // kept: the same certificate after a restart
        assertEquals(t.fingerprint, Tls.loadOrMake(dir).fingerprint)
        assertNotEquals(t.fingerprint, Tls.make(dir).fingerprint)
    }

    @Test
    fun httpsAndLdapsServe() {
        val state = State(dir)
        var lan = LanSettings(enabled = true)
        val devices = Devices(dir)
        val access = Access(state, devices, { lan })
        val proxy = Proxy(state, "http://127.0.0.1:1")
        val http = Http(proxy, { null }, access)
        val tls = Tls.loadOrMake(dir, listOf("monster-box"))
        val holder = Tls.Holder(tls)
        val port = http.startTls("127.0.0.1", 0, holder.context)
        val (_, pw) = devices.add("Phone")
        try {
            val client = HttpClient.newBuilder().sslContext(pinned(tls.fingerprint)).build()
            val r = client.send(HttpRequest.newBuilder(URI("https://127.0.0.1:$port/dav/phonebook/yealink.xml"))
                .header("Authorization", "Basic " + Base64.getEncoder().encodeToString("monster:$pw".toByteArray())).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, r.statusCode())
            assertTrue(r.body().contains("<YealinkIPPhoneBook>"))
            // another certificate swapped in: the next connection gets it, without a restart
            val next = Tls.make(Files.createTempDirectory("monster-proxy-tls2").toFile())
            holder.current = next
            try {
                HttpClient.newBuilder().sslContext(pinned(tls.fingerprint)).build()
                    .send(HttpRequest.newBuilder(URI("https://127.0.0.1:$port/health")).build(), HttpResponse.BodyHandlers.ofString())
                fail("the old fingerprint still matched")
            } catch (e: Exception) {
                assertTrue(e is SSLHandshakeException || e.cause is SSLHandshakeException || e.toString().contains("SSL", ignoreCase = true))
            }
            val ok = HttpClient.newBuilder().sslContext(pinned(next.fingerprint)).build()
                .send(HttpRequest.newBuilder(URI("https://127.0.0.1:$port/health")).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, ok.statusCode())
        } finally {
            http.stop()
        }
        // LDAPS with a device password
        holder.current = tls
        val view = CardDav.View(Fixtures.snapshot(Fixtures.anna, Fixtures.bert), null, null)
        val ldap = Ldap({ view }, access)
        val lp = ldap.start("127.0.0.1", 0, holder.context)
        try {
            LDAPConnection(pinned(tls.fingerprint).socketFactory, "127.0.0.1", lp).use { c ->
                c.bind("cn=phone", pw)
                assertEquals(2, c.search(Ldap.CONTACTS, SearchScope.SUB, "(objectClass=inetOrgPerson)").entryCount)
            }
            // the local password counts from this computer (loopback) only; here it is loopback, so it works
            LDAPConnection(pinned(tls.fingerprint).socketFactory, "127.0.0.1", lp).use { c -> c.bind("cn=monster", state.localPassword()) }
            lan = LanSettings()
        } finally {
            ldap.stop()
        }
    }

    @Test
    fun ownFiles() {
        val src = Tls.make(Files.createTempDirectory("monster-proxy-src").toFile(), listOf("contacts.example.com"))
        val chain = File(dir, "fullchain.pem").apply { writeText(Tls.pem("CERTIFICATE", src.certificate.encoded)) }
        // PKCS#8 (certbot)
        val key8 = File(dir, "privkey.pem").apply { writeText(Tls.pem("PRIVATE KEY", src.key.encoded)) }
        val loaded = Tls.loadFiles(chain, key8)
        assertEquals(src.fingerprint, loaded.fingerprint)
        assertEquals("files", loaded.source)
        // PKCS#1 (acme.sh, openssl genrsa)
        val rsa = PrivateKeyInfo.getInstance(src.key.encoded).parsePrivateKey().toASN1Primitive().encoded
        val key1 = File(dir, "rsa.key").apply { writeText(Tls.pem("RSA PRIVATE KEY", rsa)) }
        assertEquals(src.fingerprint, Tls.loadFiles(chain, key1).fingerprint)
        // a key of another certificate, a missing file: refused with a reason
        val otherKey = File(dir, "other.pem").apply { writeText(Tls.pem("PRIVATE KEY", Tls.make(Files.createTempDirectory("x").toFile()).key.encoded)) }
        try {
            Tls.loadFiles(chain, otherKey)
            fail()
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("does not belong"))
        }
        try {
            Tls.loadFiles(File(dir, "nope.pem"), key8)
            fail()
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("cannot read"))
        }
        // permissions: a key readable by others is noticed
        Files.setPosixFilePermissions(key8.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
        assertTrue(Tls.readableByOthers(key8))
        Files.setPosixFilePermissions(key8.toPath(), PosixFilePermissions.fromString("rw-------"))
        assertFalse(Tls.readableByOthers(key8))
    }

    @Test
    fun networkReloadsOwnFiles() {
        val state = State(dir)
        val a = Tls.make(Files.createTempDirectory("monster-proxy-a").toFile(), listOf("a.example.com"))
        val b = Tls.make(Files.createTempDirectory("monster-proxy-b").toFile(), listOf("b.example.com"))
        val chain = File(dir, "fullchain.pem").apply { writeText(Tls.pem("CERTIFICATE", a.certificate.encoded)) }
        val key = File(dir, "privkey.pem").apply { writeText(Tls.pem("PRIVATE KEY", a.key.encoded)) }
        Files.setPosixFilePermissions(key.toPath(), PosixFilePermissions.fromString("rw-r-----"))
        TlsSettings.save(dir, TlsSettings(mode = "files", chainFile = chain.path, keyFile = key.path))
        LanSettings.save(dir, LanSettings(enabled = true, httpsPort = 0, ldapsPort = 0, address = "127.0.0.1"))
        val net = Network(Proxy(state, "http://127.0.0.1:1"), "127.0.0.1", 0, 0)
        net.start()
        try {
            assertEquals(a.fingerprint, net.certificate()!!.fingerprint)
            assertTrue(net.certProblem!!.contains("readable by other users"))
            // certbot renews: both files replaced; the next check takes them, no restart
            chain.writeText(Tls.pem("CERTIFICATE", b.certificate.encoded))
            key.writeText(Tls.pem("PRIVATE KEY", b.key.encoded))
            chain.setLastModified(System.currentTimeMillis() + 5000)
            net.reload()
            assertEquals(b.fingerprint, net.certificate()!!.fingerprint)
            // a broken file: the self-signed one, and the page says why
            key.writeText("nonsense")
            net.reload()
            assertEquals("self", net.certificate()!!.source)
            assertTrue(net.certProblem!!.contains("not used"))
            val port = net.httpsBound!!
            val r = HttpClient.newBuilder().sslContext(pinned(net.certificate()!!.fingerprint)).build()
                .send(HttpRequest.newBuilder(URI("https://127.0.0.1:$port/health")).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, r.statusCode())
        } finally {
            net.stop()
        }
    }

    @Test
    fun renewalDecision() {
        val t = Tls.make(dir) // 10 years: renewed in its last 30 days only
        val day = 86_400_000L
        assertTrue(Acme.dueForRenewal(null))
        assertFalse(Acme.dueForRenewal(t, System.currentTimeMillis()))
        assertFalse(Acme.dueForRenewal(t, t.notAfter - 31 * day))
        assertTrue(Acme.dueForRenewal(t, t.notAfter - 29 * day))
        assertTrue(Acme.dueForRenewal(t, t.notAfter + day))
    }
}
