package monster.mycontact.proxy

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import monster.mycontact.android.api.ApiException
import monster.mycontact.android.e2e.B64
import monster.mycontact.android.e2e.Log
import monster.mycontact.business.Bridge
import monster.mycontact.business.Pull
import monster.mycontact.business.Webhooks
import monster.mycontact.crypto.Aead
import monster.mycontact.crypto.Kdf
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * A company API key (PROTOCOL.md §4.1): `mcm_<id>.<secret>`. The proxy derives only what it needs besides the library:
 * the login's auth (to read the company's name) and the key its local copy is sealed with ("monster-proxy:company-local",
 * a label of its own: never sent anywhere).
 */
class CompanyKey private constructor(val id: String, private val secret: ByteArray, val text: String) {
    val loginKey: String get() = id + "." + B64.enc(Kdf.hmacSha256(secret, "monster-bkey:auth".toByteArray()))
    val localKey: ByteArray get() = Kdf.hmacSha256(secret, "monster-proxy:company-local".toByteArray())

    companion object {
        private val FORM = Regex("^mcm_([A-Za-z0-9_-]{8,24})\\.([A-Za-z0-9_-]{43})$")

        /** The key text decides the mode: a company API key starts with mcm_, a proxy key with mcp_. */
        fun looksLike(text: String?) = text?.trim()?.startsWith("mcm_") == true

        fun parse(text: String): CompanyKey {
            val t = text.trim()
            val m = FORM.matchEntire(t) ?: throw IllegalArgumentException("This is not a company API key of mycontact.monster (mcm_…).")
            val secret = B64.fromUrl(m.groupValues[2])
            require(secret.size == 32) { "This is not a company API key of mycontact.monster (mcm_…)." }
            return CompanyKey(m.groupValues[1], secret, t)
        }
    }
}

/**
 * Company mode (local-proxy-draft.md §7a): the proxy logs in with a company API key and does what the Docker bridge of
 * monster-business does, through the library's own Bridge:
 *
 * - **the bridge's JSON endpoints, unchanged** (`POST /pull`, `GET /customers`, `/removed`, `/withdrawn`, `/usage`,
 *   `/health`; `Authorization: Bearer <MONSTER_BRIDGE_TOKEN>`) on 127.0.0.1, port 8080 by default, with the same state
 *   folder contents (removed.jsonl, withdrawn.jsonl, list-marks.json, withdrawn-state.json), so a company can move
 *   from the bridge image to the proxy with its volume and its env file;
 * - `POST /webhook` on the same port: the portal's webhook (PROTOCOL.md §9, checked with Webhooks.verify) pulls now;
 * - **customers over CardDAV and LDAP** (a switch, default on): the address book "Customers", optionally one per data
 *   request (CompanyCards), from every pull, whoever started it (the proxy's own schedule or a caller of /pull);
 * - **pulls** at start, every [Settings.minutes] (default 15, between 5 minutes and 7 days: the business terms,
 *   clause 4, ask for one at least every 7 days) and on the webhook. Every pull goes through the bridge, so removals
 *   and withdrawn values are logged before they are confirmed, whoever pulls.
 *
 * Without the network it keeps serving its last copy (company-copy.sealed, sealed with a key derived from the API key),
 * but not for ever: the key revoked (401 invalid_key, also when the company is no longer registered) deletes the copy
 * at once; no pull for [MAX_AGE] (7 days: the business terms, clause 4, ask for a pull at least every 7 days, and
 * removed or withdrawn data must not stay readable) deletes it too. Then nothing is served (CardDAV, LDAP, and the
 * bridge's GET /customers pulls anew) until a pull works again.
 */
class CompanyMode(val state: State, val serverUrl: String, private val options: Options = Options(), private val clock: () -> Long = System::currentTimeMillis) {

    /**
     * What the command line and the environment set: the bridge's port (0: off) and address, the pull interval
     * (overrides the status page's), the bridge token (else one made and kept in the state folder) and the webhook
     * secret (else the status page's).
     */
    class Options(
        val bridgePort: Int = BRIDGE_PORT,
        val bridgeHost: String = "127.0.0.1",
        val pullMinutes: Int? = null,
        val bridgeToken: String? = null,
        val webhookSecret: String? = null,
    ) {
        companion object {
            /**
             * [bridgeHost]: where the bridge listens, null for 127.0.0.1. The bridge speaks plain HTTP (the bearer
             * token and the customers' data readable on the way), so it never follows --listen by itself (security
             * review M23): elsewhere only when asked for (--bridge-listen, MONSTER_BRIDGE_LISTEN, or the container
             * switch, where the port is published on the host's 127.0.0.1).
             */
            fun fromEnvironment(bridgePort: Int?, bridgeHost: String?, pullMinutes: Int?) = Options(
                bridgePort ?: System.getenv("MONSTER_BRIDGE_PORT")?.toIntOrNull() ?: BRIDGE_PORT,
                bridgeHost ?: "127.0.0.1",
                pullMinutes ?: System.getenv("MONSTER_PULL_MINUTES")?.toIntOrNull(),
                System.getenv("MONSTER_BRIDGE_TOKEN")?.trim()?.takeIf { it.isNotEmpty() },
                System.getenv("MONSTER_WEBHOOK_SECRET")?.takeIf { it.isNotEmpty() },
            )
        }
    }

    /** The status page's switches, kept in company.json. */
    class Settings(val carddav: Boolean = true, val perRequest: Boolean = false, val minutes: Int = DEFAULT_MINUTES) {
        fun toJson(): JSONObject = JSONObject().put("carddav", carddav).put("perRequest", perRequest).put("minutes", minutes)

        companion object {
            fun fromJson(o: JSONObject) = Settings(o.optBoolean("carddav", true), o.optBoolean("perRequest", false),
                clampMinutes(o.optInt("minutes", DEFAULT_MINUTES)))
        }
    }

    /** The company as the server names it (business/state) and its account id. */
    class Info(val name: String, val userId: String, val registered: Boolean)

    /** What is kept between starts: the last snapshot (null while CardDAV/LDAP is off) and its sync tokens. */
    class Copy(val snapshot: Snapshot?, val log: ChangeLog?, val name: String?, val userId: String?, val customers: Int, val pulled: Long?) {
        fun toJson(): JSONObject = JSONObject().put("v", 1).put("snapshot", snapshot?.toJson() ?: JSONObject.NULL).put("log", log?.toJson() ?: JSONObject.NULL)
            .put("name", name ?: JSONObject.NULL).put("user", userId ?: JSONObject.NULL).put("customers", customers).put("pulled", pulled ?: JSONObject.NULL)

        companion object {
            fun fromJson(o: JSONObject) = Copy(o.optJSONObject("snapshot")?.let { Snapshot.fromJson(it) }, o.optJSONObject("log")?.let { ChangeLog.fromJson(it) },
                o.optString("name").ifEmpty { null }, o.optString("user").ifEmpty { null }, o.optInt("customers"),
                if (o.isNull("pulled")) null else o.optLong("pulled"))
        }
    }

    /** For the status page. */
    class Status(val keyId: String?, val name: String?, val registered: Boolean?, val pulled: Long?, val customers: Int, val error: String?,
                 val pulling: Boolean, val bridge: String?, val bridgeError: String?, val webhook: Boolean, val settings: Settings, val minutesFixed: Boolean,
                 val notice: String? = null, val expires: Long? = null)

    @Volatile private var key: CompanyKey? = null
    @Volatile private var bridge: Bridge? = null
    @Volatile private var http: HttpServer? = null
    /** The bridge whose endpoints [http] serves (the current one, or the one just replaced until they restart). */
    @Volatile private var httpBridge: Bridge? = null
    @Volatile private var info: Info? = null
    @Volatile var copy: Copy? = null
        private set
    @Volatile private var lastError: String? = null
    @Volatile private var bridgeError: String? = null
    @Volatile private var pulling = false
    @Volatile private var started = false
    /** Why the copy was deleted (revoked, too old), until a pull works again. */
    @Volatile private var dropped: String? = null
    @Volatile private var copyProblem: String? = null

    private val lock = Any()
    private val httpLock = Any()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "monster-proxy-pull").apply { isDaemon = true } }
    private var periodic: ScheduledFuture<*>? = null
    private var soon: ScheduledFuture<*>? = null

    init {
        state.proxyKey()?.takeIf { CompanyKey.looksLike(it) }?.let { text ->
            try {
                val k = CompanyKey.parse(text)
                key = k
                copy = loadCopy(k)
                copy?.let { c -> if (c.name != null && c.userId != null) info = Info(c.name, c.userId, true) }
                bridge = newBridge(k)
                expireIfOld()
            } catch (e: Exception) {
                lastError = "The stored API key is not valid: ${e.message}"
            }
        }
    }

    // ------------------------------------------------------------------ what the proxy serves

    /** The copy is too old (no pull for [MAX_AGE]): then nothing is served. */
    private fun expired(c: Copy?) = c?.pulled != null && clock() - c.pulled > MAX_AGE

    /** What CardDAV and LDAP serve: the customers' address books, or nothing while that is switched off or the copy too old. */
    fun view(): CardDav.View {
        if (!settings().carddav) return CardDav.View(null, null, null)
        return copy.takeIf { !expired(it) }.let { CardDav.View(it?.snapshot, it?.log, state.chosenBooks()) }
    }

    private fun notice(c: Copy?) = dropped ?: copyProblem.takeIf { c == null }

    fun proxyStatus(): Proxy.Status {
        val c = copy?.takeIf { !expired(it) }
        return Proxy.Status(c?.pulled, lastError, pulling, false, key?.id, info?.userId, notice(c), c?.pulled?.let { it + MAX_AGE })
    }

    fun status(): Status {
        val c = copy?.takeIf { !expired(it) }
        val s = settings()
        return Status(key?.id, info?.name ?: c?.name, info?.registered, c?.pulled, c?.customers ?: 0, lastError, pulling,
            http?.let { "http://${shown(options.bridgeHost)}:${it.address.port}" }, bridgeError, webhookSecret() != null, s, options.pullMinutes != null,
            notice(c), c?.pulled?.let { it + MAX_AGE })
    }

    fun hasKey() = key != null

    /** The token callers of the bridge's endpoints send (Authorization: Bearer …). */
    fun bridgeToken(): String = options.bridgeToken ?: state.secrets.load(TOKEN) ?: newToken().also { state.secrets.save(TOKEN, it) }

    fun webhookSecret(): String? = options.webhookSecret ?: state.secrets.load(WEBHOOK)

    // ------------------------------------------------------------------ settings

    fun settings(): Settings = State.readText(File(state.dir, SETTINGS))?.let { runCatching { Settings.fromJson(JSONObject(it)) }.getOrNull() } ?: Settings()

    /** The pull interval in minutes: the command line's, else the status page's. */
    fun minutes(): Int = clampMinutes(options.pullMinutes ?: settings().minutes)

    /** Saves the switches; the next pull (now) makes the address books anew. */
    fun saveSettings(s: Settings) {
        val before = settings()
        State.writePrivate(File(state.dir, SETTINGS), s.toJson().toString(2).toByteArray(Charsets.UTF_8))
        if (!s.carddav) {
            // the customers' cards leave this machine's copy too
            synchronized(lock) {
                copy?.let { c -> key?.let { k -> Copy(null, null, c.name, c.userId, c.customers, c.pulled).also { copy = it; saveCopy(k, it) } } }
            }
        }
        if (before.minutes != s.minutes && started) schedule() else pullSoon(0)
    }

    fun saveWebhookSecret(secret: String?) {
        if (secret.isNullOrBlank()) state.secrets.delete(WEBHOOK) else state.secrets.save(WEBHOOK, secret.trim())
    }

    // ------------------------------------------------------------------ key

    /** A new key from the status page or the command line: checked by logging in with it, then stored. */
    fun setKey(text: String) {
        val k = CompanyKey.parse(text)
        val i = try {
            info(k)
        } catch (e: ApiException) {
            throw IllegalArgumentException(if (e.status == 401) "The server does not know this API key (revoked, a typo, or the company is not registered)."
            else "The server refused the login (${e.status} ${e.code ?: ""}).")
        }
        synchronized(lock) {
            val before = copy
            state.saveProxyKey(k.text)
            // the copy stays only for the same company (a copy that does not say whose it is goes too)
            if (before != null && before.userId != i.userId) {
                deleteCopy()
                state.chooseBooks(null)
                copy = null
            }
            key = k
            info = i
            lastError = null
            dropped = null
            bridge = newBridge(k) // a pull of the old bridge still running is ignored when it ends (taken)
            copy?.let { saveCopy(k, it) } // sealed anew with this key
        }
        if (started) startBridgeHttp()
        pullSoon(0)
    }

    /** Forgets the key and the copy of the customers. The bridge's logs and marks stay: they are the company's records. */
    fun forget() {
        stopBridgeHttp()
        synchronized(lock) {
            key = null
            bridge = null
            info = null
            copy = null
            dropped = null
            copyProblem = null
            state.deleteProxyKey()
            deleteCopy()
            File(state.dir, WEBHOOK_SEEN).delete()
            state.forgetAccount(privateMode = false)
            lastError = null
        }
    }

    // ------------------------------------------------------------------ running

    fun start() {
        started = true
        startBridgeHttp()
        schedule()
    }

    fun stop() {
        started = false
        scheduler.shutdownNow()
        stopBridgeHttp()
    }

    private fun schedule() {
        synchronized(scheduler) {
            periodic?.cancel(false)
            periodic = try {
                scheduler.scheduleWithFixedDelay({ pullQuietly() }, 0, minutes().toLong(), TimeUnit.MINUTES)
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                null
            }
        }
    }

    fun pullSoon(delay: Long = 0) {
        synchronized(scheduler) {
            if (soon?.isDone == false) return
            soon = try {
                scheduler.schedule({ pullQuietly() }, delay, TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                null
            }
        }
    }

    private fun pullQuietly() {
        try {
            pull()
        } catch (e: Exception) {
            Log.w(TAG, "Pull failed", e)
        }
    }

    /** One pull now, through the bridge (the caller's thread). Errors are kept for the status page; the copy stays. */
    fun pull() {
        val b = bridge ?: return
        pulling = true
        try {
            b.pull()
            lastError = null
            if (info == null) key?.let { k -> runCatching { info(k) }.getOrNull()?.let { i -> info = i } }
        } catch (e: Exception) {
            lastError = describe(e)
            if (revoked(e)) drop(b, "The API key no longer works (revoked, or the company is no longer registered): the local copy of the customers was deleted " +
                "and nothing is served. Make a new key in the company portal (API keys) and paste it here.")
            else expireIfOld()
            throw e
        } finally {
            pulling = false
        }
    }

    private fun revoked(e: Exception) = e is ApiException && e.status == 401 && (e.code == "invalid_key" || e.code == "key_revoked")

    /** Deletes the copy if it is too old (no pull for [MAX_AGE]). */
    private fun expireIfOld() {
        val c = copy
        if (c == null || !expired(c)) return
        drop(bridge, "No pull since ${Proxy.day(c.pulled!!)} (more than ${MAX_AGE / 86_400_000L} days; the business terms ask for one at least every 7 days): " +
            "the local copy of the customers was deleted and nothing is served until a pull works again.")
    }

    /**
     * The copy goes (file and memory), and the bridge is made anew, so its GET /customers no longer answers with the
     * last pull's result either (it pulls first, which fails while the key does not work).
     */
    private fun drop(b: Bridge?, why: String) {
        synchronized(lock) {
            if (b != null && b !== bridge) return
            val k = key
            copy = null
            deleteCopy()
            dropped = why
            Log.w(TAG, why)
            if (k != null && b != null) bridge = newBridge(k) // the old one is stopped when the endpoints restart
        }
        if (started) startBridgeHttp()
    }

    /** Every pull of the bridge [b] (ours, or a caller's POST /pull): the address books anew, the copy saved. */
    internal fun taken(b: Bridge?, pull: Pull, now: Long = clock()) {
        synchronized(lock) {
            // a pull of a bridge no longer current (the key was replaced or revoked while it ran) is not taken
            if (b != null && b !== bridge) return
            val k = key ?: return
            val before = copy?.takeIf { !expired(it) }
            val i = info
            val userId = i?.userId ?: before?.userId ?: ""
            val name = i?.name ?: before?.name ?: "Company"
            val s = settings()
            var snapshot: Snapshot? = null
            var log: ChangeLog? = null
            if (s.carddav) {
                val previous = before?.snapshot?.takeIf { it.userId == userId }
                snapshot = CompanyCards.snapshot(pull, previous, userId, name, s.perRequest, now)
                log = before?.log?.takeIf { previous != null } ?: ChangeLog.fresh()
                log.advance(snapshot)
            }
            val next = Copy(snapshot, log, name, userId.ifEmpty { null }, pull.customers.map { it.userId }.distinct().size, now)
            copy = next
            dropped = null
            copyProblem = null
            try {
                saveCopy(k, next)
            } catch (e: Exception) {
                Log.w(TAG, "The local copy could not be saved", e)
            }
        }
    }

    // ------------------------------------------------------------------ the bridge

    private fun newBridge(k: CompanyKey): Bridge = Bridge(k.text, serverUrl, bridgeToken(), state.dir).also { b -> b.onPull = { p -> taken(b, p) } }

    /**
     * (Re)starts the endpoints on the current bridge. Under [httpLock], never under [lock]: a pull holds the bridge's
     * own lock while it hands its result to [taken] (which takes [lock]), and Bridge.start takes the bridge's lock.
     */
    private fun startBridgeHttp() {
        synchronized(httpLock) {
            stopBridgeHttp()
            val b = bridge ?: return
            if (options.bridgePort <= 0) return
            bridgeError = null
            http = try {
                b.start(options.bridgeHost, options.bridgePort).also { h -> h.createContext("/webhook") { ex -> webhook(ex) }; httpBridge = b }
            } catch (e: Exception) {
                bridgeError = "The bridge's endpoints are not served: ${e.message ?: e.javaClass.simpleName} (port ${options.bridgePort})"
                Log.w(TAG, bridgeError!!, e)
                null
            }
        }
    }

    /** Stops the bridge that serves the endpoints now (its servers and their threads; Bridge.stop). */
    private fun stopBridgeHttp() = synchronized(httpLock) {
        httpBridge?.let { b -> runCatching { b.stop() } }
        http?.let { h -> runCatching { h.stop(0) } }
        http = null
        httpBridge = null
    }

    /** POST /webhook: the portal's webhook (PROTOCOL.md §9). Signed with the secret and fresh: pull now. */
    private fun webhook(ex: HttpExchange) {
        try {
            val body = ex.requestBody.use { it.readNBytes(MAX_WEBHOOK + 1) }
            val secret = webhookSecret()
            val (status, answer) = when {
                ex.requestMethod != "POST" || secret == null -> 404 to JSONObject().put("error", "not_found")
                body.size > MAX_WEBHOOK -> 413 to JSONObject().put("error", "too_large")
                !Webhooks.verify(secret, body, ex.requestHeaders.getFirst("X-Monster-Signature")) -> 401 to JSONObject().put("error", "signature")
                !firstTime(ex.requestHeaders.getFirst("X-Monster-Signature")) -> 409 to JSONObject().put("error", "replayed")
                else -> {
                    pullSoon(0)
                    202 to JSONObject().put("ok", true)
                }
            }
            val bytes = (answer.toString() + "\n").toByteArray()
            ex.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            ex.responseHeaders.set("Cache-Control", "no-store")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        } catch (e: Exception) {
            Log.w(TAG, "A webhook call failed", e)
        } finally {
            ex.close()
        }
    }

    /**
     * A webhook call is taken once: its signature (of the whole body, with its time) is remembered for as long as
     * Webhooks.verify would take it (10 minutes either way), also across a restart (webhook-seen.json). Another call
     * with the same signature is a replay.
     */
    @Synchronized
    internal fun firstTime(signature: String?, now: Long = clock()): Boolean {
        val sig = signature?.trim()?.lowercase() ?: return false
        val file = File(state.dir, WEBHOOK_SEEN)
        val seen = State.readText(file)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        for (k in seen.keySet().toList()) if (seen.optLong(k) < now) seen.remove(k)
        if (seen.has(sig)) return false
        seen.put(sig, now + WEBHOOK_REMEMBER)
        State.writePrivate(file, seen.toString().toByteArray(Charsets.UTF_8))
        return true
    }

    // ------------------------------------------------------------------ the server

    /** The company's name and account id: a short session of its own (the library keeps its client to itself). */
    private fun info(k: CompanyKey): Info {
        val s = Server(serverUrl)
        val login = s.post("/api/b/v1/login", JSONObject().put("key", k.loginKey))
        try {
            val st = s.post("/api/v2/business/state", JSONObject())
            return Info(st.optString("name").trim().take(200), login.getString("userid"), st.optBoolean("registered"))
        } finally {
            runCatching { s.post("/api/account/logout", JSONObject()) }
        }
    }

    private fun describe(e: Exception): String = when {
        revoked(e) -> "The API key was revoked or is wrong (or the company is no longer registered). Make a new one in the company portal (API keys)."
        e is ApiException && e.status == 401 -> "The server refused the API key (${e.code ?: "401"}).${serving()}"
        e is ApiException && e.status == 402 -> "The company's prepaid credit is used up: the server holds back customers' data until it is topped up.${serving()}"
        e is ApiException && e.code == "list_rollback" -> "The server handed out an older connection list than this proxy has seen; not taken (rollback protection).${serving()}"
        e is ApiException -> "The server answered ${e.status} ${e.code ?: ""}".trim() + "." + serving()
        e is java.io.IOException -> "The server cannot be reached (${e.message ?: e.javaClass.simpleName})." + serving()
        else -> (e.message ?: e.toString())
    }

    /** " Serving the last copy (of …) until …" while there is one. */
    private fun serving(): String = copy?.pulled?.let { " Serving the last copy (of ${Proxy.day(it)}) until ${Proxy.day(it + MAX_AGE)}, then it is deleted." } ?: ""

    // ------------------------------------------------------------------ the local copy

    private fun aad(k: CompanyKey) = "monster-proxy-company-copy:${k.id}".toByteArray()

    private fun saveCopy(k: CompanyKey, c: Copy) {
        State.writePrivate(File(state.dir, COPY), Aead.seal(k.localKey, c.toJson().toString().toByteArray(Charsets.UTF_8), aad(k)))
    }

    private fun loadCopy(k: CompanyKey): Copy? {
        val sealed = try {
            Files.readAllBytes(File(state.dir, COPY).toPath())
        } catch (_: NoSuchFileException) {
            return null
        }
        return try {
            Copy.fromJson(JSONObject(String(Aead.open(k.localKey, sealed, aad(k)), Charsets.UTF_8)))
        } catch (e: Exception) {
            Log.w(TAG, "The local copy does not open with this key; it is made anew", e)
            copyProblem = "The local copy ($COPY) was damaged or sealed with another key; it is made anew with the next pull."
            null
        }
    }

    private fun deleteCopy() {
        File(state.dir, COPY).delete()
    }

    companion object {
        private const val TAG = "proxy.Company"
        const val BRIDGE_PORT = 8080
        const val DEFAULT_MINUTES = 15
        /** Not more often than this on the schedule (the webhook and "Pull now" pull at once anyway). */
        const val MIN_MINUTES = 5
        /** The business terms (clause 4) ask companies to fetch at least every 7 days. */
        const val MAX_MINUTES = 7 * 24 * 60
        const val COPY = "company-copy.sealed"
        const val SETTINGS = "company.json"
        const val TOKEN = "bridge-token"
        const val WEBHOOK = "webhook-secret"
        const val WEBHOOK_SEEN = "webhook-seen.json"
        /** Longer than Webhooks.verify takes a call (10 minutes either way). */
        private const val WEBHOOK_REMEMBER = 21L * 60_000L
        /** A copy without a pull for this long is deleted (the business terms, clause 4: a pull at least every 7 days). */
        const val MAX_AGE = 7L * 86_400_000L
        private const val MAX_WEBHOOK = 65536

        fun clampMinutes(m: Int) = m.coerceIn(MIN_MINUTES, MAX_MINUTES)

        private fun shown(host: String) = if (host == "0.0.0.0") "127.0.0.1" else host

        /** 32 random bytes, base64url (43 characters: the bridge asks for at least 32). */
        fun newToken(): String = B64.url(ByteArray(32).also { SecureRandom().nextBytes(it) })
    }
}
