package monster.mycontact.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.Base64

/** The HTTP front without the network: host check, local password, CSRF, the status page. No proxy key: no server. */
class HttpTest {
    private val state = State(Files.createTempDirectory("monster-proxy-http").toFile())
    private val proxy = Proxy(state, "http://127.0.0.1:1")
    private val http = Http(proxy) { 3890 }
    private val auth = "Basic " + Base64.getEncoder().encodeToString("monster:${state.localPassword()}".toByteArray())
    private val admin = "Basic " + Base64.getEncoder().encodeToString("admin:${state.adminPassword()}".toByteArray())

    /** The status page with the admin password, /dav/ with the local password. */
    private fun req(method: String, path: String, body: String = "", query: String? = null, vararg headers: Pair<String, String>) =
        http.route(CardDav.Request(method, path, mapOf("Host" to "127.0.0.1:8380", "Authorization" to (if (path.startsWith("/dav") || path.startsWith("/.well")) auth else admin)) + headers.toMap(), body), query)

    @Test
    fun hostAndPassword() {
        assertEquals(421, http.route(CardDav.Request("GET", "/", mapOf("Host" to "evil.example:8380", "Authorization" to auth), "")).status)
        assertEquals(421, http.route(CardDav.Request("GET", "/", mapOf("Authorization" to auth), "")).status)
        assertEquals(401, http.route(CardDav.Request("GET", "/", mapOf("Host" to "localhost:8380"), "")).status)
        val wrong = "Basic " + Base64.getEncoder().encodeToString("monster:nope".toByteArray())
        assertEquals(401, http.route(CardDav.Request("PROPFIND", "/dav/", mapOf("Host" to "[::1]:8380", "Authorization" to wrong), "")).status)
        assertEquals(200, req("GET", "/").status)
        assertEquals(207, req("PROPFIND", "/dav/", "", null, "Depth" to "0").status)
        assertEquals(301, req("PROPFIND", "/.well-known/carddav").status)
        assertEquals(200, http.route(CardDav.Request("GET", "/health", mapOf("Host" to "127.0.0.1"), "")).status)
        // the local password reads, it does not open the status page; the admin password does not read
        assertEquals(401, http.route(CardDav.Request("GET", "/", mapOf("Host" to "127.0.0.1", "Authorization" to auth), "")).status)
        assertEquals(401, http.route(CardDav.Request("GET", "/", mapOf("Host" to "127.0.0.1", "Authorization" to
            "Basic " + Base64.getEncoder().encodeToString("monster:${state.adminPassword()}".toByteArray())), "")).status)
        assertEquals(401, http.route(CardDav.Request("PROPFIND", "/dav/", mapOf("Host" to "127.0.0.1", "Authorization" to admin), "")).status)
        // a message from the address is never shown: only one this page kept (by its id)
        assertFalse(req("GET", "/", query = "m=Your+key+leaked%2C+paste+it+at+evil.example").body.contains("evil.example"))
        assertTrue(Http.localHost("LOCALHOST:1") && Http.localHost("[::1]") && !Http.localHost("127.0.0.1.evil.example"))
    }

    @Test
    fun slowClientsDoNotStallOthers() {
        val port = http.start("127.0.0.1", 0)
        val slow = (0 until 20).map { java.net.Socket("127.0.0.1", port).also { s -> s.getOutputStream().write("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n".toByteArray()) } }
        try {
            val t0 = System.currentTimeMillis()
            val c = java.net.URI.create("http://127.0.0.1:$port/health").toURL().openConnection() as java.net.HttpURLConnection
            c.readTimeout = 5000
            assertEquals(200, c.responseCode)
            assertTrue(System.currentTimeMillis() - t0 < 3000)
        } finally {
            slow.forEach { it.close() }
            http.stop()
        }
    }

    @Test
    fun statusPageAndForms() {
        val page = req("GET", "/")
        assertTrue(page.body.contains("Set up: paste your proxy key"))
        assertTrue(page.body.contains(state.localPassword()))
        assertTrue(page.body.contains("name=\"csrf\" value=\"${http.csrf}\""))
        // without the token, or from another site: refused
        assertEquals(403, req("POST", "/password", "csrf=wrong").status)
        assertEquals(403, req("POST", "/password", "csrf=${http.csrf}", null, "Origin" to "https://evil.example").status)
        assertEquals(403, req("POST", "/password", "csrf=${http.csrf}", null, "Sec-Fetch-Site" to "cross-site").status)
        // with it: a new password (the old one no longer works)
        val before = state.localPassword()
        val ok = req("POST", "/password", "csrf=${http.csrf}", null, "Origin" to "http://127.0.0.1:8380")
        assertEquals(303, ok.status)
        assertFalse(before == state.localPassword())
        assertEquals(401, req("PROPFIND", "/dav/").status) // the old one no longer reads
        assertEquals(200, req("GET", "/").status) // the admin password is another one
        // a key that is no key: the message says so (shown by its id), nothing stored
        val r = req("POST", "/key", "csrf=${http.csrf}&key=nonsense")
        val id = r.headers["Location"]!!.substringAfter("m=")
        assertTrue(req("GET", "/", query = "m=$id").body.contains("Not taken"))
        assertFalse("shown once", req("GET", "/", query = "m=$id").body.contains("Not taken"))
        assertEquals(null, state.proxyKey())
    }
}
