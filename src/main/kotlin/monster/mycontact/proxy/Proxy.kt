package monster.mycontact.proxy

import monster.mycontact.android.api.ApiException
import monster.mycontact.android.e2e.ListMarks
import monster.mycontact.android.e2e.Log
import monster.mycontact.android.e2e.Pins
import java.net.http.WebSocket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The proxy's state and its syncs: the key, the session, the current snapshot (from the local copy at start, then from
 * each sync), the sync tokens. Syncs at start, every [interval] ms, and soon after the live channel says something
 * changed; one at a time. Without the network it keeps serving its copy ("as of" its time).
 */
class Proxy(val state: State, val serverUrl: String, private val interval: Long = 5 * 60_000L,
            private val companyOptions: CompanyMode.Options = CompanyMode.Options()) {

    class Status(val at: Long?, val error: String?, val syncing: Boolean, val live: Boolean, val keyId: String?, val userId: String?)

    @Volatile var copy: State.Copy? = null
        private set
    @Volatile private var key: ProxyKey? = null
    @Volatile private var account: Account? = null
    @Volatile private var lastError: String? = null
    @Volatile private var syncing = false
    @Volatile private var socket: WebSocket? = null
    @Volatile private var stopped = false
    @Volatile private var started = false

    /**
     * Company mode (local-proxy-draft.md §7a, CompanyMode): set when the key is a company API key (mcm_…). Then what
     * this class serves, syncs and shows comes from it; a state folder is in one mode only.
     */
    @Volatile var company: CompanyMode? = null
        private set

    private val lock = Any()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "monster-proxy-sync").apply { isDaemon = true } }
    private var soon: ScheduledFuture<*>? = null
    @Volatile private var liveRetry = 5_000L
    @Volatile private var liveGen = 0

    init {
        ListMarks.store = state.marks
        if (serverUrl.trimEnd('/') == SERVER) {
            Pins.teamAccount = TEAM_ACCOUNT
            Pins.teamFp = TEAM_FP
        }
        if (CompanyKey.looksLike(state.proxyKey())) company = CompanyMode(state, serverUrl, companyOptions)
        state.proxyKey()?.takeIf { company == null }?.let { text ->
            try {
                val k = ProxyKey.parse(text)
                key = k
                copy = state.loadCopy(k)
            } catch (e: Exception) {
                lastError = "The stored proxy key is not valid: ${e.message}"
            }
        }
    }

    /** What CardDAV and LDAP serve now. */
    fun view(): CardDav.View = company?.view() ?: copy.let { CardDav.View(it?.snapshot, it?.log, state.chosenBooks()) }

    fun status() = company?.proxyStatus() ?: Status(copy?.snapshot?.at, lastError, syncing, socket != null, key?.id, copy?.snapshot?.userId)

    fun hasKey() = key != null || company?.hasKey() == true

    fun start() {
        started = true
        company?.start()
        scheduler.scheduleWithFixedDelay({ syncQuietly() }, 0, interval, TimeUnit.MILLISECONDS)
    }

    fun stop() {
        stopped = true
        company?.stop()
        socket?.abort()
        scheduler.shutdownNow()
        account?.logout()
    }

    /** A new key from the status page or the command line: checked by logging in with it, then stored. */
    fun setKey(text: String) {
        if (CompanyKey.looksLike(text)) {
            if (key != null) throw IllegalArgumentException("This state folder holds a proxy key (private mode). Forget it first, or use another state folder for company mode.")
            val c = company ?: CompanyMode(state, serverUrl, companyOptions)
            c.setKey(text)
            if (company == null) {
                company = c
                if (started) c.start()
            }
            return
        }
        if (company != null) throw IllegalArgumentException("This state folder is in company mode (an API key, mcm_…). Forget that key first, or use another state folder.")
        val k = ProxyKey.parse(text)
        synchronized(lock) {
            val a = try {
                Account.login(k, Server(serverUrl))
            } catch (e: ApiException) {
                throw IllegalArgumentException(if (e.status == 401) "The server does not know this proxy key (revoked, or a typo)." else "The server refused the login (${e.status} ${e.code ?: ""}).")
            }
            val before = copy
            account?.logout()
            closeLive()
            state.saveProxyKey(text.trim())
            if (before != null && before.snapshot.userId != a.userId) {
                state.deleteCopy()
                state.chooseBooks(null)
                copy = null
            }
            key = k
            account = a
            lastError = null
            // a new key opens the copy anew (sealed with the old key's local key)
            copy?.let { state.saveCopy(k, it) }
        }
        syncSoon(0)
    }

    /** Forgets the key and the local copy (the account's data leave this machine). */
    fun forget() {
        company?.let {
            it.forget()
            it.stop()
            company = null
            return
        }
        synchronized(lock) {
            closeLive()
            account?.logout()
            account = null
            key = null
            copy = null
            state.deleteProxyKey()
            state.deleteCopy()
            lastError = null
        }
    }

    fun syncSoon(delay: Long = 2_000L) {
        company?.let { return it.pullSoon(0) }
        synchronized(scheduler) {
            if (soon?.isDone == false) return
            soon = try {
                scheduler.schedule({ syncQuietly() }, delay, TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                null
            }
        }
    }

    private fun syncQuietly() {
        if (company != null) return // company mode pulls on its own schedule
        try {
            sync()
        } catch (e: Exception) {
            Log.w(TAG, "Sync failed", e)
        }
    }

    /** One sync now (the caller's thread). Errors are kept for the status page; the copy stays as it was. */
    fun sync() {
        company?.let { return it.pull() }
        synchronized(lock) {
            val k = key ?: return
            syncing = true
            try {
                val snapshot = withAccount(k) { a -> Syncer.sync(a.ctx, a.blobs, copy?.snapshot) }
                val log = copy?.log?.takeIf { copy?.snapshot?.userId == snapshot.userId } ?: ChangeLog.fresh()
                log.advance(snapshot)
                val next = State.Copy(snapshot, log)
                copy = next
                state.saveCopy(k, next)
                lastError = null
                ensureLive()
            } catch (e: Exception) {
                lastError = describe(e)
                throw e
            } finally {
                syncing = false
            }
        }
    }

    /** Runs with a session; a session that ended (401) is opened again once. */
    private fun <T> withAccount(k: ProxyKey, action: (Account) -> T): T {
        val a = account ?: login(k)
        return try {
            action(a)
        } catch (e: ApiException) {
            if (e.status != 401) throw e
            action(login(k))
        }
    }

    private fun login(k: ProxyKey): Account {
        account = null
        closeLive()
        return Account.login(k, Server(serverUrl)).also { account = it }
    }

    private fun describe(e: Exception): String = when {
        e is ApiException && e.status == 401 && e.code == "invalid_key" -> "The proxy key was revoked or is wrong. Make a new one in the app or the web (Settings → Local proxies)."
        e is ApiException && e.status == 403 -> "The server refused a request (${e.code ?: "403"}). Is this a proxy key?"
        e is ApiException && e.code == "list_rollback" -> "The server handed out an older connection list than this proxy has seen; not taken (rollback protection)."
        e is ApiException -> "The server answered ${e.status} ${e.code ?: ""}".trim()
        e is java.io.IOException -> "The server cannot be reached (${e.message ?: e.javaClass.simpleName}); serving the local copy."
        else -> e.message ?: e.toString()
    }

    // ------------------------------------------------------------------ live channel

    private fun ensureLive() {
        if (socket != null || stopped) return
        val a = account ?: return
        val gen = ++liveGen
        try {
            socket = a.server.live(onMessage = { type ->
                liveRetry = 5_000L
                when (type) {
                    "sync", "request", "delegate" -> syncSoon()
                    "session" -> syncSoon(0) // the sessions were ended: the next sync logs in again if this one ended too
                }
            }, onClosed = { _ ->
                if (gen != liveGen) return@live // closed on purpose (a new login)
                socket = null
                if (!stopped && key != null) {
                    // connected again later (a sync does it too); backing off while it keeps failing
                    val wait = liveRetry
                    liveRetry = minOf(liveRetry * 2, 5 * 60_000L)
                    runCatching { scheduler.schedule({ synchronized(lock) { ensureLive() } }, wait, TimeUnit.MILLISECONDS) }
                }
            })
        } catch (e: Exception) {
            Log.i(TAG, "The live channel is not open (the proxy syncs every few minutes): ${e.message}")
        }
    }

    private fun closeLive() {
        liveGen++
        val s = socket
        socket = null
        s?.abort()
    }

    companion object {
        private const val TAG = "monster-proxy"
        const val SERVER = "https://mycontact.monster"

        // the team account and its key, built in as in the app and monster-business (production only)
        private const val TEAM_ACCOUNT = "7c5eae96-5fb7-4b85-b9b3-fccc42dd744f"
        private const val TEAM_FP = "Qy9ad7dFYLAR6viBjcIDKFt6rOqtLBX_keqHsMuDQl8"
    }
}
