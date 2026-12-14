package monster.mycontact.proxy

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.net.ssl.SSLContext

/**
 * The proxy's HTTP side: CardDAV under /dav/, the desk phone directories under /dav/phonebook/ ([Phones]) and the
 * status page on /. Plain HTTP on 127.0.0.1 (in LAN mode HTTPS on the LAN too, and plain HTTP there if switched on;
 * [Network] starts the listeners, all with this one router).
 *
 * Who gets in ([Access]): the status page only from this computer (a loopback address) with the local user and
 * password; CardDAV and the phone directories with the local password from this computer or a device password from
 * anywhere it listens. Against other websites: the Host header must name this computer (in LAN mode also its LAN
 * names and addresses; DNS rebinding), and the status page's forms carry a token (CSRF) and are refused from another
 * origin. Failed logins are limited per client address.
 */
class Http(private val proxy: Proxy, private val ldapPort: () -> Int?, access: Access?, private val net: Network? = null) {
    /** Local only: the local password, no devices, no LAN (phase 1, the tests). */
    constructor(proxy: Proxy, ldapPort: () -> Int?) : this(proxy, ldapPort, null, null)

    val access: Access = access ?: Access(proxy.state, Devices(proxy.state.dir), { LanSettings() })
    private val dav = CardDav { proxy.view() }
    private val page = StatusPage(proxy, ldapPort, net)
    private var plain: HttpServer? = null
    private var tls: HttpsServer? = null
    private val executor: ExecutorService = Executors.newFixedThreadPool(8) { r -> Thread(r, "monster-proxy-http").apply { isDaemon = true } }
    val csrf: String = ByteArray(24).also { SecureRandom().nextBytes(it) }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    init {
        if (System.getProperty("sun.net.httpserver.maxReqTime") == null) System.setProperty("sun.net.httpserver.maxReqTime", "30")
        if (System.getProperty("sun.net.httpserver.maxRspTime") == null) System.setProperty("sun.net.httpserver.maxRspTime", "120")
    }

    /** Plain HTTP on [address] (127.0.0.1; in LAN mode with plain HTTP switched on all addresses); returns the port. */
    @Synchronized
    fun start(address: String, port: Int): Int {
        val http = HttpServer.create(InetSocketAddress(address, port), 0)
        http.createContext("/") { ex -> handle(ex, false) }
        http.executor = executor
        http.start()
        plain = http
        page.httpPort = http.address.port
        return http.address.port
    }

    /** HTTPS with [ssl] (LAN mode); returns the port. */
    @Synchronized
    fun startTls(address: String, port: Int, ssl: SSLContext): Int {
        val https = HttpsServer.create(InetSocketAddress(address, port), 0)
        https.httpsConfigurator = HttpsConfigurator(ssl)
        https.createContext("/") { ex -> handle(ex, true) }
        https.executor = executor
        https.start()
        tls = https
        return https.address.port
    }

    @Synchronized
    fun stopPlain() {
        plain?.stop(0)
        plain = null
    }

    @Synchronized
    fun stopTls() {
        tls?.stop(0)
        tls = null
    }

    fun stop() {
        stopPlain()
        stopTls()
        executor.shutdownNow()
    }

    private fun handle(ex: HttpExchange, secure: Boolean) {
        try {
            val body = ex.requestBody.use { it.readNBytes(MAX_BODY + 1) }
            if (body.size > MAX_BODY) return send(ex, 413, "Too large")
            val headers = ex.requestHeaders.entries.associate { it.key to (it.value.firstOrNull() ?: "") }
            val r = CardDav.Request(ex.requestMethod.uppercase(), ex.requestURI.rawPath ?: "/", headers, String(body, Charsets.UTF_8))
            val out = route(r, ex.requestURI.rawQuery, ex.remoteAddress?.address, secure)
            send(ex, out)
        } catch (e: Exception) {
            monster.mycontact.android.e2e.Log.w("proxy.Http", "A request failed", e)
            runCatching { send(ex, 500, "Internal error") }
        } finally {
            ex.close()
        }
    }

    /** The answer to one request from [remote] (no network: the tests call it directly). */
    fun route(r: CardDav.Request, query: String? = null, remote: InetAddress? = LOOPBACK, secure: Boolean = false): CardDav.Response {
        val host = r.header("Host")
        val isDav = r.path == "/dav" || r.path.startsWith("/dav/")
        // desk phones speaking HTTP/1.0 may send no Host at all; a browser always does, so that is no rebinding
        val hostOk = access.hostAllowed(host) || (host == null && isDav && access.lanOn())
        if (!hostOk) return CardDav.Response(421, if (access.lanOn()) "This proxy answers only to its own names and addresses (add a name on the status page)."
            else "This proxy answers only as 127.0.0.1 or localhost.", CardDav.TEXT)
        if (r.path == "/health" && r.method == "GET") return CardDav.Response(200, "{\"ok\":true,\"version\":\"${Main.VERSION}\"}", "application/json")
        if (r.path == "/.well-known/carddav" || r.path == "/.well-known/carddav/") return CardDav.Response(301, headers = mapOf("Location" to CardDav.ROOT))
        // the status page: this computer only, named as this computer, whatever the password
        if (!isDav && (!access.trusted(remote) || !localHost(host))) return CardDav.Response(403, "The status page is reachable on this computer only (http://127.0.0.1).", CardDav.TEXT)
        if (access.limiter.blocked(remote)) return CardDav.Response(429, "Too many failed attempts, try again in a minute", CardDav.TEXT)
        val who = login(r.header("Authorization"), remote)
        if (who == null) {
            if (r.header("Authorization") != null) access.limiter.failed(remote)
            return CardDav.Response(401, if (access.trusted(remote)) "The local user and password from the status page" else "The user and a device password from the proxy's status page",
                CardDav.TEXT, mapOf("WWW-Authenticate" to "Basic realm=\"monster-proxy\", charset=\"UTF-8\""))
        }
        if (r.path.startsWith(Phones.PREFIX)) return Phones.handle(r, proxy.view())
        if (isDav) return dav.handle(r)
        if (who !is Access.Who.Local) return CardDav.Response(403, "The status page takes the local password, not a device's", CardDav.TEXT)
        if (r.path == "/" && (r.method == "GET" || r.method == "HEAD")) return page.render(csrf, flash(query, "m"), flash(query, "shown"))
        if (r.method == "POST" && r.path in StatusPage.ACTIONS) {
            if (!sameOrigin(r)) return CardDav.Response(403, "Refused: not from this page", CardDav.TEXT)
            val form = form(r.body)
            if (!same(form["csrf"]?.firstOrNull() ?: "", csrf)) return CardDav.Response(403, "Refused: the page's token is missing (reload the page)", CardDav.TEXT)
            if (r.path == StatusPage.ADD_DEVICE) {
                val shown = page.addDevice(form)
                return CardDav.Response(303, headers = mapOf("Location" to "/?" + shown))
            }
            val m = page.act(r.path, form)
            return CardDav.Response(303, headers = mapOf("Location" to "/?m=" + java.net.URLEncoder.encode(m, Charsets.UTF_8)))
        }
        return CardDav.Response(404, "Not found", CardDav.TEXT)
    }

    private fun flash(query: String?, name: String): String? = query?.split('&')?.firstOrNull { it.startsWith("$name=") }
        ?.let { URLDecoder.decode(it.substring(name.length + 1), Charsets.UTF_8) }?.take(300)

    private fun login(header: String?, remote: InetAddress?): Access.Who? {
        if (header == null || !header.regionMatches(0, "Basic ", 0, 6, ignoreCase = true)) return null
        val decoded = try {
            String(Base64.getDecoder().decode(header.substring(6).trim()), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val colon = decoded.indexOf(':')
        if (colon < 0) return null
        // the user name is fixed; compared too, so a typo there is noticed
        return access.check(decoded.substring(0, colon), decoded.substring(colon + 1), remote)
    }

    /** A form post from another site: refused by its Origin (or Sec-Fetch-Site), whatever the token. */
    private fun sameOrigin(r: CardDav.Request): Boolean {
        if (r.header("Sec-Fetch-Site")?.let { it != "same-origin" && it != "none" } == true) return false
        val origin = r.header("Origin") ?: return true
        val host = runCatching { java.net.URI(origin).host }.getOrNull()
        return localHost(host) && origin.removePrefix("http://").removePrefix("https://").substringBefore('/') == (r.header("Host") ?: "")
    }

    private fun form(body: String): Map<String, List<String>> = body.split('&').filter { it.contains('=') }.map {
        URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
    }.groupBy({ it.first }, { it.second })

    private fun send(ex: HttpExchange, status: Int, text: String) = send(ex, CardDav.Response(status, text, CardDav.TEXT))

    private fun send(ex: HttpExchange, r: CardDav.Response) {
        val h = ex.responseHeaders
        for ((k, v) in r.headers) h.set(k, v)
        r.contentType?.let { h.set("Content-Type", it) }
        h.set("X-Content-Type-Options", "nosniff")
        h.set("Cache-Control", "no-store")
        h.set("Referrer-Policy", "no-referrer")
        h.set("X-Frame-Options", "DENY")
        h.set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; img-src data:; form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
        val bytes = r.body.toByteArray(Charsets.UTF_8)
        val head = ex.requestMethod.equals("HEAD", ignoreCase = true)
        if (bytes.isEmpty() || head || r.status == 304 || r.status == 204) {
            ex.sendResponseHeaders(r.status, -1)
        } else {
            ex.sendResponseHeaders(r.status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
    }

    companion object {
        private const val MAX_BODY = 1_000_000
        val LOOPBACK: InetAddress = InetAddress.getLoopbackAddress()

        /** Constant time. */
        fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

        /** The Host header (or a host) names this computer: 127.0.0.1, localhost or [::1], any port. */
        fun localHost(host: String?): Boolean {
            if (host.isNullOrEmpty()) return false
            val name = if (host.startsWith("[")) host.substringBefore(']') + "]" else host.substringBefore(':')
            return name.equals("localhost", ignoreCase = true) || name == "127.0.0.1" || name == "[::1]" || name == "::1"
        }
    }
}
