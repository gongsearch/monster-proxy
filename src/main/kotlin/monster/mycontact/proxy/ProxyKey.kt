package monster.mycontact.proxy

import monster.mycontact.android.e2e.AccountFlows
import monster.mycontact.android.e2e.B64
import monster.mycontact.android.e2e.Ctx
import monster.mycontact.android.e2e.Photos
import monster.mycontact.android.e2e.Transport
import monster.mycontact.crypto.Aead
import monster.mycontact.crypto.Kdf
import org.json.JSONArray
import org.json.JSONObject

/**
 * A proxy key (local-proxy-draft.md §3.1): `mcp_<id>.<secret>`, secret 32 random bytes as base64url. auth and the
 * wrapping key are derived with labels of their own ("monster-pkey:"), so a company key (monster-bkey:) cannot stand in
 * for one; the local copy's key ("monster-pkey:local") never leaves this machine.
 */
class ProxyKey private constructor(val id: String, private val secret: ByteArray) {

    val auth: ByteArray get() = Kdf.hmacSha256(secret, "monster-pkey:auth".toByteArray())
    private val wrapKey: ByteArray get() = Kdf.hmacSha256(secret, "monster-pkey:wrap".toByteArray())

    /** The key the local copy is sealed with (local-proxy-draft.md §4). */
    val localKey: ByteArray get() = Kdf.hmacSha256(secret, "monster-pkey:local".toByteArray())

    /** What the login sends: id + "." + base64(auth). */
    val loginKey: String get() = id + "." + B64.enc(auth)

    /** Opens AK from the login's wrap. */
    fun openWrap(wrap: String): ByteArray = Aead.open(wrapKey, B64.dec(wrap), "monster-pkey:$id".toByteArray())

    /** Opens the identity's X-Wing private key from the login's dk (the proxy never gets the seed: it cannot sign). */
    fun openDk(dk: String): ByteArray = Aead.open(wrapKey, B64.dec(dk), "monster-pkey-dk:$id".toByteArray())

    companion object {
        private val FORM = Regex("^mcp_([A-Za-z0-9_-]{8,24})\\.([A-Za-z0-9_-]{43})$")

        fun parse(text: String): ProxyKey {
            val m = FORM.matchEntire(text.trim()) ?: throw IllegalArgumentException("This is not a proxy key of mycontact.monster (mcp_…).")
            val secret = B64.fromUrl(m.groupValues[2])
            require(secret.size == 32) { "This is not a proxy key of mycontact.monster (mcp_…)." }
            return ProxyKey(m.groupValues[1], secret)
        }

        fun valid(text: String) = runCatching { parse(text) }.isSuccess
    }
}

/**
 * The account opened with a proxy key: the session on the server, the keys and the key's [scope]. The Ctx is marked as
 * acting with no permission, so the shared code never writes the connection list (Lists.load merges the inbox for
 * reading only; a list write would fail here before it reaches the server, which refuses it anyway: proxy_key_scope). A
 * key of scope "own" writes own contacts and their photos only (OwnWrites, through Own.put/delete and Photos).
 */
class Account(val server: Server, val ctx: Ctx, val scope: String = READ) {
    val userId: String get() = ctx.userId

    /** The key may change the account's own contacts (scope "own", local-proxy-draft.md §11.3). */
    val mayWriteOwn: Boolean get() = scope == OWN

    val blobs = Photos.Blobs { id -> server.get("/api/v2/photos/blob/$id") }

    fun logout() {
        runCatching { server.post("/api/account/logout", JSONObject()) }
    }

    companion object {
        /** The scopes of a proxy key (fixed at its creation): read, or read plus own contacts. */
        const val READ = "read"
        const val OWN = "own"

        /** Read-only: no permission that may write the list (Lists.LIST_WRITERS). */
        val READ_ONLY: JSONObject get() = JSONObject().put("permissions", JSONArray()).put("proxy", true)

        /**
         * POST /api/p/v1/login {key} → {userid, wrap, dk, publicKey, scope}: a decrypt-only identity, whose X-Wing key must
         * match the public key; it opens what was boxed to the account but cannot sign. 401 key_outdated: a key made
         * before dk. scope: "own" lets the key change own contacts (§11.3.1), anything else counts as "read".
         */
        fun login(key: ProxyKey, server: Server): Account {
            server.reset()
            val (ctx, scope) = openScoped(key, server)
            return Account(server, ctx, scope)
        }

        /** The login over any transport (the tests run it against a stand-in). */
        fun open(key: ProxyKey, t: Transport): Ctx = openScoped(key, t).first

        /** The login: the opened account and the key's scope. */
        fun openScoped(key: ProxyKey, t: Transport): Pair<Ctx, String> {
            val r = t.post("/api/p/v1/login", JSONObject().put("key", key.loginKey))
            val accountKey = key.openWrap(r.getString("wrap"))
            val keys = AccountFlows.openDecryptOnly(r.getString("userid"), accountKey, key.openDk(r.getString("dk")), r.getString("publicKey"))
            val scope = if (r.optString("scope") == OWN) OWN else READ
            // fetch: the public route that says whose data request an inbox event answers (inbox rules, `shared`);
            // over a stand-in without it such events are left for a client that can ask
            val fetch: ((String) -> ByteArray)? = (t as? Server)?.let { server -> { path -> server.get(path) } }
            return Ctx(t, keys, acting = READ_ONLY, fetch = fetch) to scope
        }
    }
}
