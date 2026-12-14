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
 * changed; one at a time. Without the network it keeps serving its copy ("as of" its time), but not for ever:
 *
 * - the key revoked (401 invalid_key): the copy is deleted at once and nothing is served (the account withdrew this
 *   proxy's access; contacts must not stay readable here);
 * - no sync for [MAX_AGE] (30 days): the copy is deleted and nothing is served until a sync works again. A contact who
 *   stops sharing is gone with the next sync; 30 days bound how long they stay readable here when the proxy cannot
 *   sync (the business terms' deletion period, clause 3, is 30 days too), while bridging holidays and longer outages.
 */
class Proxy(val state: State, val serverUrl: String, private val interval: Long = 5 * 60_000L,
            private val companyOptions: CompanyMode.Options = CompanyMode.Options(), private val clock: () -> Long = System::currentTimeMillis) {

    /**
     * For the status page: [at] the copy's time, [notice] why nothing (or less) is served (a revoked key, an expired
     * or damaged copy), [expires] when the copy is deleted unless a sync works before.
     */
    class Status(val at: Long?, val error: String?, val syncing: Boolean, val live: Boolean, val keyId: String?, val userId: String?,
                 val notice: String? = null, val expires: Long? = null)

    @Volatile var copy: State.Copy? = null
        private set
    @Volatile private var key: ProxyKey? = null
    @Volatile private var account: Account? = null
    @Volatile private var lastError: String? = null
    @Volatile private var syncing = false
    @Volatile private var socket: WebSocket? = null
    @Volatile private var stopped = false
    @Volatile private var started = false
    /** What the proxy learnt (pins, signed mailboxes); [trustProblem] if its file does not open (syncs stop). */
    @Volatile private var trust: State.Trust? = null
    @Volatile private var trustProblem: String? = null
    /** Why the copy was deleted (revoked, expired), until a sync works again. */
    @Volatile private var dropped: String? = null
    @Volatile private var liveSince = 0L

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
                loadTrust(k)
                expireIfOld()
            } catch (e: Exception) {
                lastError = "The stored proxy key is not valid: ${e.message}"
            }
        }
    }

    /** The learnt keys; from an older version's copy if there is no trust file yet. A damaged file stops the syncs. */
    private fun loadTrust(k: ProxyKey) {
        try {
            trust = state.loadTrust(k) ?: copy?.snapshot?.let { State.Trust(it.userId, it.pins, emptySet()) }
            trustProblem = null
        } catch (e: State.TrustDamaged) {
            trust = null
            trustProblem = e.message
        }
    }

    /** The copy is too old (no sync for [MAX_AGE]): true. Then nothing is served. */
    private fun expired(c: State.Copy?) = c != null && clock() - c.snapshot.at > MAX_AGE

    /** What CardDAV and LDAP serve now: the copy, unless it is too old. */
    fun view(): CardDav.View = company?.view() ?: copy.let { c ->
        if (c == null || expired(c)) CardDav.View(null, null, state.chosenBooks()) else CardDav.View(c.snapshot, c.log, state.chosenBooks())
    }

    fun status(): Status {
        company?.let { return it.proxyStatus() }
        val c = copy?.takeIf { !expired(it) }
        val notice = trustProblem ?: dropped ?: state.copyProblem.takeIf { c == null }
        return Status(c?.snapshot?.at, lastError, syncing, socket != null, key?.id, c?.snapshot?.userId, notice, c?.let { it.snapshot.at + MAX_AGE })
    }

    /** Deletes the copy if it is too old (no sync for [MAX_AGE]); the time a sync worked last is shown. */
    private fun expireIfOld() {
        val c = copy ?: return
        if (!expired(c)) return
        copy = null
        state.deleteCopy()
        dropped = "No sync since ${day(c.snapshot.at)} (more than ${MAX_AGE / 86_400_000L} days): the local copy was deleted and nothing is served " +
            "until a sync works again."
        Log.w(TAG, dropped!!)
    }

    /** The key was revoked (or the account is gone): the copy goes at once, nothing is served. */
    private fun dropRevoked() {
        if (copy == null && dropped != null) return
        copy = null
        state.deleteCopy()
        dropped = "The proxy key no longer works (revoked, or the account is gone): the local copy was deleted and nothing is served. " +
            "Make a new key in the app or on the web (Settings → Local proxies) and paste it here."
        Log.w(TAG, dropped!!)
    }

    fun hasKey() = key != null || company?.hasKey() == true

    /** The key's scope as the server last answered it ("read", "own"; null before a login), kept in the state folder. */
    val scope: String? get() = if (company != null) null else state.scope()

    private fun noteScope(a: Account) = state.saveScope(a.scope)

    // ------------------------------------------------------------------ writing own contacts (OwnWrites)

    /**
     * What a CardDAV client with this password may do ([switchOn]: the password's write switch; [by]: who, for the
     * note of a conflict): write only in private mode, with a key of scope "own" and the switch on.
     */
    fun writer(switchOn: Boolean, by: String): CardDav.Writer = when {
        company != null -> CardDav.Writer(false, by, "Company mode is read-only: change customers in your own system.")
        key == null -> CardDav.Writer(false, by, "No proxy key yet.")
        scope != Account.OWN -> CardDav.Writer(false, by, "This proxy key may only read. To change your own contacts here, make a key that may " +
            "(app or web: Settings → Local proxies → New proxy key, \"may change own contacts\") and switch writing on for this password on the status page.")
        !switchOn -> CardDav.Writer(false, by, "Writing is switched off for this password. Switch it on on the proxy's status page (admin password).")
        else -> CardDav.Writer(true, by, null)
    }

    /** A write cannot be made now (no copy yet, the server out of reach): the client should try again later. */
    class Unavailable(message: String) : Exception(message)

    /**
     * Runs a write on the server (OwnWrites) with the session and the current copy, under the sync lock (a sync never
     * runs in between). [action] returns its answer and the next snapshot (null: unchanged), which becomes the copy
     * only now, after the server took the write.
     */
    fun <T> writing(action: (Account, Snapshot) -> Pair<T, Snapshot?>): T {
        if (company != null) throw Unavailable("company mode")
        synchronized(lock) {
            val k = key ?: throw Unavailable("No proxy key.")
            val c = copy?.takeIf { !expired(it) } ?: throw Unavailable("No local copy yet (the first sync has not worked).")
            trustProblem?.let { throw Unavailable(it) }
            val (answer, next) = try {
                withAccount(k) { a -> action(a, c.snapshot) }
            } catch (e: Exception) {
                if (revoked(e)) {
                    lastError = describe(e)
                    dropRevoked()
                }
                throw e
            }
            if (next != null) {
                c.log.advance(next, clock())
                val n = State.Copy(next, c.log)
                copy = n
                state.saveCopy(k, n)
            }
            return answer
        }
    }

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
                throw IllegalArgumentException(when {
                    e.status == 401 && e.code == "key_outdated" -> "This proxy key is of an older kind and logs in no more. Make a new one in the app or the web (Settings → Local proxies)."
                    e.status == 401 -> "The server does not know this proxy key (revoked, or a typo)."
                    else -> "The server refused the login (${e.status} ${e.code ?: ""})."
                })
            }
            val before = copy
            account?.logout()
            closeLive()
            state.saveProxyKey(text.trim())
            if (before != null && before.snapshot.userId != a.userId) {
                state.deleteCopy()
                state.chooseBooks(null)
                state.resetWrite()
                copy = null
            }
            noteScope(a)
            // what the proxy learnt belongs to the account: kept for the same one (sealed anew), else started anew. A
            // damaged trust file stays as it is (syncs stay stopped) until the key is forgotten.
            val t = trust
            if (trustProblem == null) {
                if (t != null && t.userId != a.userId) {
                    state.deleteTrust()
                    trust = null
                }
                trust?.let { state.saveTrust(k, it) }
            }
            key = k
            account = a
            lastError = null
            dropped = null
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
            trust = null
            trustProblem = null
            dropped = null
            state.deleteProxyKey()
            state.deleteCopy()
            state.forgetAccount(privateMode = true)
            state.copyProblem = null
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

    /**
     * One sync now (the caller's thread). Errors are kept for the status page; the copy stays as it was, unless the key
     * was revoked (deleted) or the copy is too old (deleted).
     */
    fun sync() {
        company?.let { return it.pull() }
        synchronized(lock) {
            val k = key ?: return
            syncing = true
            try {
                trustProblem?.let { throw State.TrustDamaged(it) }
                val before = copy?.takeIf { !expired(it) }
                val snapshot = withAccount(k) { a -> Syncer.sync(a.ctx, a.blobs, before?.snapshot, clock(), trust) }
                val log = before?.log?.takeIf { before.snapshot.userId == snapshot.userId } ?: ChangeLog.fresh()
                log.advance(snapshot, clock())
                val next = State.Copy(snapshot, log)
                // what it learnt first (fails closed if it cannot be kept), then the copy
                val learnt = State.Trust(snapshot.userId, snapshot.pins, snapshot.signed)
                state.saveTrust(k, learnt)
                trust = learnt
                copy = next
                state.saveCopy(k, next)
                state.copyProblem = null
                lastError = null
                dropped = null
                ensureLive()
            } catch (e: Exception) {
                lastError = describe(e)
                if (revoked(e)) dropRevoked() else expireIfOld()
                throw e
            } finally {
                syncing = false
            }
        }
    }

    /** The server says the key is gone (revoked, the account deleted), not just the session. */
    private fun revoked(e: Exception) = e is ApiException && e.status == 401 && (e.code == "invalid_key" || e.code == "key_revoked")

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
        return Account.login(k, Server(serverUrl)).also {
            account = it
            noteScope(it)
        }
    }

    private fun describe(e: Exception): String = when {
        e is State.TrustDamaged -> e.message ?: "The proxy's learnt keys do not open."
        revoked(e) -> "The proxy key was revoked or is wrong. Make a new one in the app or the web (Settings → Local proxies)."
        e is ApiException && e.status == 401 && e.code == "key_outdated" -> "This proxy key is of an older kind and logs in no more. Make a new one in the app or the web (Settings → Local proxies)."
        e is ApiException && e.status == 403 -> "The server refused a request (${e.code ?: "403"}). Is this a proxy key?"
        e is ApiException && e.code == "list_rollback" -> "The server handed out an older connection list than this proxy has seen; not taken (rollback protection)."
        e is ApiException -> "The server answered ${e.status} ${e.code ?: ""}".trim()
        e is Server.TooLarge -> e.message!!
        e is java.io.IOException -> "The server cannot be reached (${e.message ?: e.javaClass.simpleName}); serving the local copy" +
            (copy?.let { " of ${day(it.snapshot.at)} until ${day(it.snapshot.at + MAX_AGE)}" } ?: "") + "."
        else -> e.message ?: e.toString()
    }

    // ------------------------------------------------------------------ live channel

    private fun ensureLive() {
        if (socket != null || stopped) return
        val a = account ?: return
        val gen = ++liveGen
        try {
            socket = a.server.live(onMessage = { type ->
                when (type) {
                    "sync", "request", "delegate" -> syncSoon()
                    "session" -> syncSoon(0) // the sessions were ended: the next sync logs in again if this one ended too
                }
            }, onClosed = { _ ->
                if (gen != liveGen) return@live // closed on purpose (a new login)
                socket = null
                // the back-off starts again only after a connection that stayed up a while (a server that accepts and
                // drops at once, or sends a message and drops, is not asked every 5 seconds)
                if (System.currentTimeMillis() - liveSince > STABLE) liveRetry = 5_000L
                if (!stopped && key != null) {
                    // connected again later (a sync does it too); backing off while it keeps failing
                    val wait = liveRetry
                    liveRetry = minOf(liveRetry * 2, 5 * 60_000L)
                    runCatching { scheduler.schedule({ synchronized(lock) { ensureLive() } }, wait, TimeUnit.MILLISECONDS) }
                }
            })
            liveSince = System.currentTimeMillis()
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
        /** A copy without a sync for this long is deleted (private mode; see the class comment). */
        const val MAX_AGE = 30L * 86_400_000L
        /** A live connection up this long counts as working (the retry starts at 5 seconds again). */
        private const val STABLE = 60_000L

        fun day(ms: Long): String = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(java.time.ZoneId.systemDefault())
            .format(java.time.Instant.ofEpochMilli(ms))

        // the team account and its key, built in as in the app and monster-business (production only)
        private const val TEAM_ACCOUNT = "7c5eae96-5fb7-4b85-b9b3-fccc42dd744f"
        private const val TEAM_FP = "Qy9ad7dFYLAR6viBjcIDKFt6rOqtLBX_keqHsMuDQl8"
    }
}
