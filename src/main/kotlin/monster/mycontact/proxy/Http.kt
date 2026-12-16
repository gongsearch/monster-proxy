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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext

/**
 * The proxy's HTTP side: CardDAV under /dav/, the desk phone directories under /dav/phonebook/ ([Phones]) and the
 * status page on /. Plain HTTP on 127.0.0.1 (in LAN mode HTTPS on the LAN too, and plain HTTP there if switched on;
 * [Network] starts the listeners, all with this one router).
 *
 * Who gets in ([Access]): the status page only from this computer (a loopback address) with the admin user and
 * password; CardDAV and the phone directories with the local password from this computer or a device password from
 * anywhere it listens (changing own contacts over CardDAV only with that password's write switch on, [OwnWrites]). Against other websites: the Host header must name this computer (in LAN mode also its LAN
 * names and addresses; DNS rebinding), and the status page's forms carry a token (CSRF) and are refused from another
 * origin. Failed logins are limited per client address (not from this computer).
 *
 * Against clients that hold connections open: requests are read within [READ_SECONDS] (headers and body), at most
 * [MAX_CONNECTIONS] connections in all and [PER_ADDRESS] requests at a time per client address; each request on its
 * own thread (virtual from Java 24, else up to [THREADS]), so a few slow clients do not stall the others.
 */
class Http(private val proxy: Proxy, private val ldapPort: () -> Int?, access: Access?, private val net: Network? = null) {
    /** Local only: the local password, no devices, no LAN (phase 1, the tests). */
    constructor(proxy: Proxy, ldapPort: () -> Int?) : this(proxy, ldapPort, null, null)

    val access: Access = access ?: Access(proxy.state, Devices(proxy.state.dir), { LanSettings() })
    private val dav = CardDav(OwnWrites(proxy)) { proxy.view() }
    private val page = StatusPage(proxy, ldapPort, net)
    private var plain: HttpServer? = null
    private var tls: HttpsServer? = null
    private val executor: ExecutorService = newExecutor()
    private val active = ConcurrentHashMap<String, Int>()
    val csrf: String = ByteArray(24).also { SecureRandom().nextBytes(it) }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    init {
        tune()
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
        val remote = ex.remoteAddress?.address
        // counted per address; the entry goes when its last request ends (the map never grows, security review M25)
        val key = Limiter.key(remote)
        val running = active.merge(key, 1, Int::plus) ?: 1
        try {
            if (running > (if (remote?.isLoopbackAddress == true) PER_LOOPBACK else PER_ADDRESS)) {
                return send(ex, CardDav.Response(503, "Too many requests at once from this address", CardDav.TEXT, mapOf("Retry-After" to "5", "Connection" to "close")))
            }
            // a card with a photo may be larger; read only from a client that logged in (else 401 follows anyway)
            val method = ex.requestMethod.uppercase()
            val path = ex.requestURI.rawPath ?: ""
            val auth = ex.requestHeaders.getFirst("Authorization")
            val max = bodyCap(method, path, auth, remote, secure)
            val body = ex.requestBody.use { it.readNBytes(max + 1) }
            if (body.size > max) return send(ex, oversized(method, path, auth, remote, secure))
            val headers = ex.requestHeaders.entries.associate { it.key to (it.value.firstOrNull() ?: "") }
            val r = CardDav.Request(method, ex.requestURI.rawPath ?: "/", headers, String(body, Charsets.UTF_8))
            val out = route(r, ex.requestURI.rawQuery, remote, secure)
            send(ex, out)
        } catch (e: Exception) {
            monster.mycontact.android.e2e.Log.w("proxy.Http", "A request failed", e)
            runCatching { send(ex, 500, "Internal error") }
        } catch (e: Throwable) {
            // StackOverflowError, OutOfMemoryError from one request's data: that request fails, the listener stays
            runCatching { send(ex, 500, "Internal error") }
        } finally {
            active.compute(key) { _, n -> if (n == null || n <= 1) null else n - 1 }
            ex.close()
        }
    }

    private fun largePut(method: String, path: String) = method == "PUT" && path.startsWith(CardDav.HOME)

    /**
     * How much of a request's body is read: more for a vCard PUT of a client that logged in. A blocked address
     * (too many failed logins) is not asked for its password here either (security review M11).
     */
    internal fun bodyCap(method: String, path: String, auth: String?, remote: InetAddress?, secure: Boolean): Int {
        if (!largePut(method, path)) return MAX_BODY
        if (access.limited(remote) && access.limiter.blocked(remote)) return MAX_BODY
        return if (login(auth, remote, admin = false, secure = secure) != null) MAX_PUT else MAX_BODY
    }

    /**
     * The answer to a body over [bodyCap]. For a vCard PUT the cap depended on the password, so this answer must not
     * tell a right password from a wrong one without the limiter (security review M11): a blocked address gets 429,
     * a wrong password counts as a failed login and gets 401; 413 only says the body is too large.
     */
    internal fun oversized(method: String, path: String, auth: String?, remote: InetAddress?, secure: Boolean): CardDav.Response {
        if (largePut(method, path)) {
            val limited = access.limited(remote)
            if (limited && access.limiter.blocked(remote)) return CardDav.Response(429, "Too many failed attempts, try again in a minute", CardDav.TEXT, mapOf("Connection" to "close"))
            if (login(auth, remote, admin = false, secure = secure) == null) {
                if (auth != null && limited) access.limiter.failed(remote)
                return CardDav.Response(401, "The user ${State.USER} and the local password or a device password", CardDav.TEXT,
                    mapOf("WWW-Authenticate" to "Basic realm=\"monster-proxy\", charset=\"UTF-8\"", "Connection" to "close"))
            }
        }
        return CardDav.Response(413, "Too large", CardDav.TEXT, mapOf("Connection" to "close"))
    }

    /** The answer to one request from [remote] (no network: the tests call it directly). */
    fun route(r: CardDav.Request, query: String? = null, remote: InetAddress? = LOOPBACK, secure: Boolean = false): CardDav.Response {
        val host = r.header("Host")
        val isDav = r.path == "/dav" || r.path.startsWith("/dav/")
        // desk phones speaking HTTP/1.0 may send no Host at all; a browser always does, so that is no rebinding
        val hostOk = access.hostAllowed(host) || (host == null && isDav && access.lanOn())
        if (!hostOk) return CardDav.Response(421, if (access.lanOn()) "This proxy answers only to its own names and addresses (add a name on the status page)."
            else "This proxy answers only as 127.0.0.1 or localhost.", CardDav.TEXT)
        // no login needed and nothing told but that it runs (the exact version only on the status page, security review M25)
        if (r.path == "/health" && r.method == "GET") return CardDav.Response(200, "{\"ok\":true}", "application/json")
        if (r.path == "/.well-known/carddav" || r.path == "/.well-known/carddav/") return CardDav.Response(301, headers = mapOf("Location" to CardDav.ROOT))
        // the status page: this computer only, named as this computer, whatever the password
        if (!isDav && (!access.trusted(remote) || !localHost(host))) return CardDav.Response(403, "The status page is reachable on this computer only (http://127.0.0.1).", CardDav.TEXT)
        val limited = access.limited(remote)
        if (limited && access.limiter.blocked(remote)) return CardDav.Response(429, "Too many failed attempts, try again in a minute", CardDav.TEXT)
        val who = login(r.header("Authorization"), remote, admin = !isDav, secure = secure)
        if (who == null) {
            if (r.header("Authorization") != null && limited) access.limiter.failed(remote)
            val (text, realm) = when {
                !isDav -> "The status page: user ${State.ADMIN_USER} and the admin password (java -jar monster-proxy.jar page prints it)" to "monster-proxy status page"
                access.trusted(remote) -> "The user ${State.USER} and the local password (java -jar monster-proxy.jar password prints it)" to "monster-proxy"
                else -> "The user ${State.USER} and a device password from the proxy's status page" to "monster-proxy"
            }
            return CardDav.Response(401, text, CardDav.TEXT, mapOf("WWW-Authenticate" to "Basic realm=\"$realm\", charset=\"UTF-8\""))
        }
        if (r.path.startsWith(Phones.PREFIX)) return Phones.handle(r, proxy.view())
        if (isDav) return dav.handle(r, writer(who))
        if (who !is Access.Who.Admin) return CardDav.Response(403, "The status page takes the admin password", CardDav.TEXT)
        if (r.path == "/" && (r.method == "GET" || r.method == "HEAD")) return page.render(csrf, page.takeFlash(param(query, "m")), param(query, "shown"))
        if (r.method == "POST" && r.path in StatusPage.ACTIONS) {
            if (!sameOrigin(r)) return CardDav.Response(403, "Refused: not from this page", CardDav.TEXT)
            val form = form(r.body)
            if (!same(form["csrf"]?.firstOrNull() ?: "", csrf)) return CardDav.Response(403, "Refused: the page's token is missing (reload the page)", CardDav.TEXT)
            if (r.path == StatusPage.ADD_DEVICE) {
                val shown = page.addDevice(form)
                return CardDav.Response(303, headers = mapOf("Location" to "/?" + shown))
            }
            val m = page.act(r.path, form)
            return CardDav.Response(303, headers = mapOf("Location" to "/?m=" + page.flash(m)))
        }
        return CardDav.Response(404, "Not found", CardDav.TEXT)
    }

    /** What a program's password may: change own contacts if its write switch is on (and the key may, [Proxy.writer]). */
    private fun writer(who: Access.Who): CardDav.Writer = when (who) {
        is Access.Who.Local -> proxy.writer(proxy.state.localWrite(), "this computer")
        is Access.Who.Device -> proxy.writer(who.device.write, who.device.label)
        else -> CardDav.Writer.NONE
    }

    /** A query parameter (an id: a message's or a device password's to show once). */
    private fun param(query: String?, name: String): String? = query?.split('&')?.firstOrNull { it.startsWith("$name=") }
        ?.let { URLDecoder.decode(it.substring(name.length + 1), Charsets.UTF_8) }?.take(100)

    /** Basic auth: [admin] the status page's login, else a program's (local or device password). */
    private fun login(header: String?, remote: InetAddress?, admin: Boolean, secure: Boolean): Access.Who? {
        if (header == null || !header.regionMatches(0, "Basic ", 0, 6, ignoreCase = true)) return null
        val decoded = try {
            String(Base64.getDecoder().decode(header.substring(6).trim()), Charsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val colon = decoded.indexOf(':')
        if (colon < 0) return null
        // the user name is fixed; compared too, so a typo there is noticed
        val user = decoded.substring(0, colon)
        val password = decoded.substring(colon + 1)
        return if (admin) access.checkAdmin(user, password, remote)
            else access.check(user, password, remote, if (secure) Access.Channel.TLS else Access.Channel.PLAIN_HTTP)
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
        /** A vCard PUT: a photo of up to 2 MiB in base64 and the rest. */
        private const val MAX_PUT = 4_000_000
        val LOOPBACK: InetAddress = InetAddress.getLoopbackAddress()
        /** Headers and body must arrive within this time. */
        const val READ_SECONDS = 10
        const val MAX_CONNECTIONS = 400
        const val PER_ADDRESS = 16
        const val PER_LOOPBACK = 64

        /**
         * The JDK server's limits, read once when it is first used (so set before any listener starts; values set
         * with -D win): the time to read a request, to write an answer, all connections, the headers' size.
         */
        fun tune() {
            fun set(name: String, value: String) {
                if (System.getProperty(name) == null) System.setProperty(name, value)
            }
            set("sun.net.httpserver.maxReqTime", READ_SECONDS.toString())
            set("sun.net.httpserver.maxRspTime", "120")
            set("jdk.httpserver.maxConnections", MAX_CONNECTIONS.toString())
            set("sun.net.httpserver.maxReqHeaderSize", "65536")
            set("sun.net.httpserver.maxReqHeaders", "100")
            set("sun.net.httpserver.idleInterval", "60")
        }

        /**
         * A virtual thread per request from Java 24 on (before, the JDK server's request reading pins its carrier
         * thread, so a few slow clients would stall them all); else a pool that grows to [THREADS] threads and
         * shrinks when idle (each slow client holds one for at most [READ_SECONDS]).
         */
        private fun newExecutor(): ExecutorService = try {
            check(Runtime.version().feature() >= 24)
            Executors::class.java.getMethod("newVirtualThreadPerTaskExecutor").invoke(null) as ExecutorService
        } catch (_: Exception) {
            ThreadPoolExecutor(THREADS, THREADS, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { r -> Thread(r, "monster-proxy-http").apply { isDaemon = true } }
                .apply { allowCoreThreadTimeOut(true) }
        }

        const val THREADS = 256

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
