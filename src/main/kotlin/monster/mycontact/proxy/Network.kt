package monster.mycontact.proxy

import monster.mycontact.android.e2e.Log
import java.io.File
import java.net.BindException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The proxy's listeners (local-proxy-draft.md §5) and the LAN switch:
 *
 * - always: plain HTTP ([port], 8380) and LDAP ([ldapPort], 3890) on [listen] (127.0.0.1);
 * - LAN mode: HTTPS (8443) and LDAPS (6360) on the LAN; the plain ports move to the LAN address too if switched on.
 *
 * Changes from the status page take effect a moment after the answer (the page's own listener may be restarted).
 * The certificate ([Tls.Holder]) is the self-signed one, the user's own files or the ACME client's ([TlsSettings]);
 * a changed file or a renewed certificate is swapped in without a restart. Own files are checked every minute,
 * ACME renewal daily.
 */
class Network(
    val proxy: Proxy,
    private val listen: String,
    private val port: Int,
    private val ldapPort: Int,
    containerGateways: Set<java.net.InetAddress> = emptySet(),
) {
    val state: State = proxy.state
    val dir: File = state.dir
    val devices = Devices(dir)

    @Volatile var lan: LanSettings = LanSettings.load(dir)
        private set
    @Volatile var tlsSettings: TlsSettings = TlsSettings.load(dir)
        private set
    val access = Access(state, devices, { lan }, containerGateways)
    val http = Http(proxy, { ldapBound }, access, this)
    private val ldapPlain = Ldap({ proxy.view() }, access)
    private val ldapTls = Ldap({ proxy.view() }, access)
    val acme = Acme(dir, state.secrets)

    @Volatile var httpBound: Int? = null
        private set
    @Volatile var ldapBound: Int? = null
        private set
    @Volatile var httpsBound: Int? = null
        private set
    @Volatile var ldapsBound: Int? = null
        private set
    private var plainHttpAt: String? = null
    private var plainLdapAt: String? = null

    @Volatile private var holder: Tls.Holder? = null
    /** Problems to show on the status page: listeners, certificate files, the ACME client. */
    @Volatile var listenProblem: String? = null
        private set
    @Volatile var certProblem: String? = null
        private set
    @Volatile var acmeError: String? = null
        private set
    @Volatile var acmeProgress: String? = null
        private set
    @Volatile var acmeRunning = false
        private set
    private var filesStamp = ""

    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "monster-proxy-network").apply { isDaemon = true } }

    private val reveals = Reveals()
    fun keepReveal(label: String, password: String) = reveals.keep(label, password)
    fun reveal(token: String) = reveals.take(token)

    /** The certificate served now (null before LAN mode was first switched on). */
    fun certificate(): Tls? = holder?.current

    /** Binds the plain listeners (errors here are fatal: the port is taken), then the LAN side. */
    fun start() {
        apply(firstStart = true)
        worker.scheduleWithFixedDelay({ runCatching { watchFiles() } }, 60, 60, TimeUnit.SECONDS)
        // checked every 6 hours: renewed when due (once a day while it fails), every 6 hours when fewer than 7 days are left
        worker.scheduleWithFixedDelay({ runCatching { renewIfDue() } }, 15, 6 * 3600, TimeUnit.SECONDS)
    }

    fun stop() {
        worker.shutdownNow()
        ldapPlain.stop()
        ldapTls.stop()
        http.stop()
    }

    /** New LAN settings (the status page, --lan): stored, applied in a moment. */
    fun change(next: LanSettings, now: Boolean = false) {
        LanSettings.save(dir, next)
        lan = next
        if (now) apply() else worker.schedule({ runCatching { apply() }.onFailure { Log.w(TAG, "LAN settings not applied", it) } }, 300, TimeUnit.MILLISECONDS)
    }

    /** New certificate settings; [secret] a new TSIG secret (null: keep the stored one). */
    fun changeTls(next: TlsSettings, secret: String?) {
        if (!secret.isNullOrBlank()) state.secrets.save(TlsSettings.TSIG_SECRET, secret.trim())
        TlsSettings.save(dir, next)
        tlsSettings = next
        certProblem = null
        acmeError = null
        worker.execute {
            reload()
            if (next.mode == "acme") renewIfDue()
        }
    }

    fun hasTsigSecret() = state.secrets.load(TlsSettings.TSIG_SECRET) != null

    /** "Get the certificate now" (ACME), in the background. */
    fun acmeNow() = worker.execute { renew() }

    /** A new self-signed certificate (the old fingerprint stops working). */
    fun newSelfSigned() {
        Tls.make(dir)
        reload()
    }

    @Synchronized
    private fun apply(firstStart: Boolean = false) {
        val problems = ArrayList<String>()
        val l = lan
        val httpAt = if (l.enabled && l.plainHttp) l.address else listen
        if (httpAt != plainHttpAt) {
            if (!firstStart) http.stopPlain()
            val p = httpBound ?: port
            httpBound = bind(firstStart, problems, "HTTP") { http.start(httpAt, p) }
            plainHttpAt = httpAt
            // not on the LAN address: back on this computer at least (the status page must stay reachable)
            if (httpBound == null && httpAt != listen) {
                httpBound = bind(false, problems, "HTTP on $listen") { http.start(listen, p) }
                plainHttpAt = listen
            }
        }
        if (ldapPort > 0) {
            val ldapAt = if (l.enabled && l.plainLdap) l.address else listen
            if (ldapAt != plainLdapAt) {
                if (!firstStart) ldapPlain.stop()
                val p = ldapBound ?: ldapPort
                ldapBound = bind(firstStart, problems, "LDAP") { ldapPlain.start(ldapAt, p) }
                plainLdapAt = ldapAt
                if (ldapBound == null && ldapAt != listen) {
                    ldapBound = bind(false, problems, "LDAP on $listen") { ldapPlain.start(listen, p) }
                    plainLdapAt = listen
                }
            }
        }
        http.stopTls()
        ldapTls.stop()
        httpsBound = null
        ldapsBound = null
        if (l.enabled) {
            val h = holder ?: Tls.Holder(select()).also { holder = it }
            httpsBound = bind(false, problems, "HTTPS") { http.startTls(l.address, l.httpsPort, h.context) }
            if (l.ldapsPort > 0) ldapsBound = bind(false, problems, "LDAPS") { ldapTls.start(l.address, l.ldapsPort, h.context) }
        }
        listenProblem = problems.joinToString("; ").ifEmpty { null }
    }

    /** Binds; a port still held by the listener just stopped gets a few tries. Fatal at the first start. */
    private fun bind(fatal: Boolean, problems: MutableList<String>, what: String, start: () -> Int): Int? {
        var last: Exception? = null
        for (i in 0 until 50) {
            try {
                return start()
            } catch (e: Exception) {
                if (fatal) throw e
                last = e
                if (e !is BindException && e.cause !is BindException && e.message?.contains("in use") != true) break
                Thread.sleep(200)
            }
        }
        problems.add("$what not listening: ${last?.message}")
        Log.w(TAG, "$what not listening", last)
        return null
    }

    /** The certificate for the current settings; falls back to the self-signed one (and says why). */
    private fun select(): Tls {
        val s = tlsSettings
        when (s.mode) {
            "files" -> try {
                val t = Tls.loadFiles(File(s.chainFile), File(s.keyFile))
                certProblem = if (Tls.readableByOthers(File(s.keyFile))) "The key file ${s.keyFile} is readable by other users of this computer (chmod 600 it)." else null
                if (t.notAfter < System.currentTimeMillis()) certProblem = "The certificate in ${s.chainFile} has expired."
                filesStamp = stamp(s)
                return t
            } catch (e: Exception) {
                certProblem = "Own certificate files not used (${e.message}); serving the self-signed one."
                filesStamp = stamp(s)
            }
            "acme" -> Acme.stored(dir)?.let {
                certProblem = acmeExpiry(it)
                return it
            }
        }
        return Tls.loadOrMake(dir)
    }

    private fun stamp(s: TlsSettings) = listOf(s.chainFile, s.keyFile).joinToString("|") { f -> File(f).let { "${it.lastModified()}:${it.length()}" } }

    /** Takes the current settings' certificate (only if LAN mode made a holder; else at the next LAN start). */
    @Synchronized
    fun reload() {
        val h = holder ?: return
        h.current = select()
    }

    private fun watchFiles() {
        val s = tlsSettings
        if (s.mode == "files" && holder != null && stamp(s) != filesStamp) {
            Log.i(TAG, "The certificate files changed; reloading")
            reload()
        }
    }

    @Volatile private var lastAttempt = 0L

    private fun renewIfDue() {
        if (tlsSettings.mode != "acme" || !lan.enabled) return
        val stored = Acme.stored(dir)
        stored?.let { certProblem = acmeExpiry(it) }
        if (!Acme.dueForRenewal(stored)) return
        val now = System.currentTimeMillis()
        val urgent = stored == null || stored.notAfter - now < 7 * 86_400_000L
        if (!urgent && now - lastAttempt < 20 * 3600_000L) return
        lastAttempt = now
        renew()
    }

    /** A warning for the status page when the ACME certificate has expired or expires within 7 days. */
    private fun acmeExpiry(t: Tls, now: Long = System.currentTimeMillis()): String? = when {
        t.notAfter < now -> "The Let's Encrypt certificate expired on ${Proxy.day(t.notAfter)} and is still served (clients refuse it): the renewal fails${acmeError?.let { " ($it)" } ?: ""}."
        t.notAfter - now < 7 * 86_400_000L -> "The Let's Encrypt certificate expires on ${Proxy.day(t.notAfter)} and has not been renewed yet${acmeError?.let { " ($it)" } ?: ""}; tried again every 6 hours."
        else -> null
    }

    private fun renew() {
        if (acmeRunning) return
        acmeRunning = true
        acmeError = null
        try {
            val t = acme.issue(tlsSettings) { acmeProgress = it }
            acmeProgress = null
            holder?.current = t
            certProblem = null
            Log.i(TAG, "New certificate for ${tlsSettings.domain} until ${t.certificate.notAfter}")
        } catch (e: Exception) {
            acmeError = (e.message ?: e.toString()).take(500)
            acmeProgress = null
            Log.w(TAG, "The ACME order failed", e)
        } finally {
            acmeRunning = false
        }
    }

    companion object {
        private const val TAG = "monster-proxy"
    }
}
