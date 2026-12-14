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

    private fun req(method: String, path: String, body: String = "", query: String? = null, vararg headers: Pair<String, String>) =
        http.route(CardDav.Request(method, path, mapOf("Host" to "127.0.0.1:8380", "Authorization" to auth) + headers.toMap(), body), query)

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
        assertTrue(Http.localHost("LOCALHOST:1") && Http.localHost("[::1]") && !Http.localHost("127.0.0.1.evil.example"))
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
        assertEquals(401, req("GET", "/").status)
        // a key that is no key: the message says so, nothing stored
        val fresh = "Basic " + Base64.getEncoder().encodeToString("monster:${state.localPassword()}".toByteArray())
        val r = http.route(CardDav.Request("POST", "/key", mapOf("Host" to "127.0.0.1:8380", "Authorization" to fresh), "csrf=${http.csrf}&key=nonsense"))
        assertTrue(r.headers["Location"]!!.contains("Not+taken"))
        assertEquals(null, state.proxyKey())
    }
}
