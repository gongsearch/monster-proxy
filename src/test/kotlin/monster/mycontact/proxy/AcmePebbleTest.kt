package monster.mycontact.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.xbill.DNS.Name
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64

/**
 * The whole ACME flow against Pebble, Let's Encrypt's test server (never the real one), with [TestDns] as the zone's
 * DNS server (never a real one). Skipped unless Pebble runs on localhost:14000, started with this DNS server:
 *
 *     docker run -d --rm --name pebble --network host -e PEBBLE_VA_NOSLEEP=1 -e PEBBLE_WFE_NONCEREJECT=0 \
 *       ghcr.io/letsencrypt/pebble -dnsserver 127.0.0.1:8053
 *
 * Pebble validates HTTP-01 on port 5002 (its default configuration).
 */
class AcmePebbleTest {
    private val secret = Base64.getEncoder().encodeToString(ByteArray(32) { (it * 7).toByte() })

    private fun pebble() = runCatching { Socket("127.0.0.1", 14000).close() }.isSuccess

    @Test
    fun dns01() {
        assumeTrue("Pebble is not running on localhost:14000", pebble())
        Acme.PROPAGATION = 0
        TestDns(8053, "acme-key", secret).use { dns ->
            val dir = Files.createTempDirectory("monster-proxy-acme").toFile()
            val state = State(dir)
            state.secrets.save(TlsSettings.TSIG_SECRET, secret)
            val s = TlsSettings(mode = "acme", domain = "contacts.example.test", email = "proxy@example.test", directory = "acme://pebble",
                challenge = "dns", dnsServer = "127.0.0.1:${dns.port}", tsigName = "acme-key")
            val steps = ArrayList<String>()
            val t = Acme(dir, state.secrets).issue(s) { steps.add(it) }
            assertEquals("acme", t.source)
            assertTrue(t.dnsNames().contains("contacts.example.test"))
            assertTrue(t.chain.size >= 2)
            assertTrue(t.issuer.contains("Pebble", ignoreCase = true))
            assertTrue(dns.updates.get() >= 2) // added, then removed again
            assertTrue(dns.txt[Name.fromString("_acme-challenge.contacts.example.test.")] == null)
            for (f in listOf(Acme.ACCOUNT, Acme.KEY, Acme.CERT)) {
                assertEquals(f, "rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(File(dir, f).toPath())))
            }
            assertFalse(File(dir, TlsSettings.FILE).exists() && File(dir, TlsSettings.FILE).readText().contains(secret))
            assertEquals(t.fingerprint, Acme.stored(dir)!!.fingerprint)
            assertFalse(Acme.dueForRenewal(t))
            // the same account key the second time (no new account)
            val account = File(dir, Acme.ACCOUNT).readText()
            val again = Acme(dir, state.secrets).issue(s)
            assertEquals(account, File(dir, Acme.ACCOUNT).readText())
            assertTrue(again.fingerprint != t.fingerprint)
        }
    }

    @Test
    fun dns01WrongKeyIsRefused() {
        assumeTrue("Pebble is not running on localhost:14000", pebble())
        Acme.PROPAGATION = 0
        TestDns(8053, "acme-key", secret).use { dns ->
            val dir = Files.createTempDirectory("monster-proxy-acme").toFile()
            val state = State(dir)
            state.secrets.save(TlsSettings.TSIG_SECRET, Base64.getEncoder().encodeToString(ByteArray(32) { 1 }))
            val s = TlsSettings(mode = "acme", domain = "contacts.example.test", directory = "acme://pebble", dnsServer = "127.0.0.1:${dns.port}", tsigName = "acme-key")
            try {
                Acme(dir, state.secrets).issue(s)
                throw AssertionError("issued with a wrong TSIG key")
            } catch (e: Exception) {
                assertTrue(e.message, e.message!!.contains("NOTAUTH") || e.message!!.contains("refused"))
            }
            assertEquals(0, dns.updates.get())
        }
    }

    @Test
    fun http01() {
        assumeTrue("Pebble is not running on localhost:14000", pebble())
        TestDns(8053, "acme-key", secret).use {
            val dir = Files.createTempDirectory("monster-proxy-acme").toFile()
            val state = State(dir)
            val s = TlsSettings(mode = "acme", domain = "phones.example.test", directory = "acme://pebble", challenge = "http", httpPort = 5002)
            val t = Acme(dir, state.secrets).issue(s)
            assertTrue(t.dnsNames().contains("phones.example.test"))
        }
    }

    @Test
    fun networkSwapsItIn() {
        assumeTrue("Pebble is not running on localhost:14000", pebble())
        Acme.PROPAGATION = 0
        TestDns(8053, "acme-key", secret).use {
            val dir = Files.createTempDirectory("monster-proxy-acme").toFile()
            val state = State(dir)
            LanSettings.save(dir, LanSettings(enabled = true, httpsPort = 0, ldapsPort = 0, address = "127.0.0.1"))
            val net = Network(Proxy(state, "http://127.0.0.1:1"), "127.0.0.1", 0, 0)
            net.start()
            try {
                assertEquals("self", net.certificate()!!.source) // until a certificate exists
                net.changeTls(TlsSettings(mode = "acme", domain = "contacts.example.test", directory = "acme://pebble", dnsServer = "127.0.0.1:8053", tsigName = "acme-key"), secret)
                val end = System.currentTimeMillis() + 60_000
                while (net.certificate()!!.source != "acme" && net.acmeError == null && System.currentTimeMillis() < end) Thread.sleep(200)
                assertEquals(null, net.acmeError)
                assertEquals("acme", net.certificate()!!.source)
                // served on the running HTTPS listener, no restart
                val chain = javax.net.ssl.SSLContext.getInstance("TLS").apply {
                    init(null, arrayOf(object : javax.net.ssl.X509TrustManager {
                        override fun checkClientTrusted(c: Array<out java.security.cert.X509Certificate>, a: String) {}
                        override fun checkServerTrusted(c: Array<out java.security.cert.X509Certificate>, a: String) {
                            assertEquals(net.certificate()!!.fingerprint, Tls.fingerprint(c[0]))
                        }
                        override fun getAcceptedIssuers() = arrayOf<java.security.cert.X509Certificate>()
                    }), null)
                }
                (chain.socketFactory.createSocket("127.0.0.1", net.httpsBound!!) as javax.net.ssl.SSLSocket).use { it.startHandshake() }
                // the secret is kept apart (0600), never in tls.json
                assertFalse(File(dir, TlsSettings.FILE).readText().contains(secret))
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(File(dir, TlsSettings.TSIG_SECRET).toPath())))
            } finally {
                net.stop()
            }
        }
    }
}
