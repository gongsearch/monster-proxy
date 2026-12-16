package monster.mycontact.proxy

import monster.mycontact.android.api.ApiException
import monster.mycontact.android.e2e.B64
import monster.mycontact.android.e2e.Transport
import monster.mycontact.crypto.AccountKeys
import monster.mycontact.crypto.Aead
import monster.mycontact.crypto.Box
import monster.mycontact.crypto.Identity
import monster.mycontact.crypto.Kdf
import monster.mycontact.crypto.Tokens
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress

/**
 * A stand-in server with one account ("me") that receives a contact from Bob (owner-signed mailbox key with an
 * individual address in pa), has an own contact and one linked to Bob (additions), its own profile with a photo, and
 * is a member of a shared phonebook Bob manages. Records the routes called: the proxy key reaches only reading ones,
 * and with [scope] "own" also the own contact and photo writes (compare-and-set as the server: rc 5 with the current
 * version, own/delete of a gone one {rc 0, gone}, [deleteLimit] deletes, then 409 limit; photos/delete only of
 * photos the key put). [serve] answers over HTTP (for a whole Proxy).
 */
class World : AutoCloseable {
    val me = UUID.randomUUID().toString()
    val bob = UUID.randomUUID().toString()
    val ak = Aead.newKey()
    val myId = Identity.generate()
    var bobId = Identity.generate()
    private val keyId = "testkey0001"
    private val secret = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
    val keyText = "mcp_$keyId." + B64.url(secret)

    val book1 = UUID.randomUUID().toString()
    val book2 = UUID.randomUUID().toString()
    val mailbox = UUID.randomUUID().toString()
    val viewId = UUID.randomUUID().toString()
    val groupKey = Aead.newKey()
    val ownId = UUID.randomUUID().toString()
    val linkedId = UUID.randomUUID().toString()
    val photoId = UUID.randomUUID().toString()
    val photoKey = Aead.newKey()
    val photo = byteArrayOf(-1, -40, -1, -32, 1, 2, 3, 4)
    val pbId = UUID.randomUUID().toString()
    val pbKey = Aead.newKey()
    val myPart = UUID.randomUUID().toString()
    val bobPart = UUID.randomUUID().toString()

    /** Bob's view as he renders it for the group I am in. */
    var view = JSONObject().put("c", JSONObject()
        .put("n", JSONObject().put("g", "Bob").put("f", "Builder"))
        .put("p", JSONArray().put(JSONObject().put("t", "Mobile").put("n", "+49 170 5550123")))
        .put("m", JSONArray()
            .put(JSONObject().put("id", "e1").put("t", "Home").put("al", 1))
            .put(JSONObject().put("t", "Work").put("a", "bob@work.example"))
            .put(JSONObject().put("id", "e2").put("t", "Home").put("al", 1))))
        .put("ph", JSONObject().put("id", photoId).put("k", B64.enc(photoKey)).put("t", "image/jpeg"))
    var viewVersion = 3L
    /** Who signs my mailbox key (Bob, unless a test lets the server slip in its own). */
    var mailboxSigner: () -> Identity = { bobId }
    /** False: the server hands out my mailbox key unsigned (a "converted" one, allowed only while [mig] lists it). */
    var signedKey = true
    /** The list's mig (converted mailboxes → the highest key version allowed unsigned), or null. */
    var mig: JSONObject? = null
    /** The key the server hands out for Bob. */
    var bobServed: () -> Identity = { bobId }
    var ownContacts = mutableMapOf(
        ownId to JSONObject().put("n", JSONObject().put("g", "Olga").put("f", "Own")).put("p", JSONArray().put(JSONObject().put("t", "Home").put("n", "040 5550999"))),
        linkedId to JSONObject().put("lk", "").put("nt", "met at the fair").put("p", JSONArray().put(JSONObject().put("t", "Work").put("n", "+49 40 777777"))),
    )
    val calls = java.util.concurrent.CopyOnWriteArrayList<String>() // read by tests while the proxy's threads still add
    val listVersion = 1L
    /** The key's scope ("read" or "own"), as the login answers it. */
    var scope = "read"
    /** Own contact id → its version (1 unless written). */
    val ownVersions = HashMap<String, Long>()
    /** Deleted own contacts (the trash): id → its version then. */
    val deleted = LinkedHashMap<String, Long>()
    var deleteLimit = 200
    private var deletes = 0
    /** Sealed photos the key stored (id → blob). */
    val putPhotos = LinkedHashMap<String, ByteArray>()
    /** Runs before an own/put is answered (a change made elsewhere at that moment). */
    var beforePut: ((String) -> Unit)? = null
    /** The server out of reach (HTTP: every request answers 503). */
    @Volatile var down = false

    /** Changes an own contact as another device would (a new version). */
    fun changeOwn(id: String, edit: (JSONObject) -> Unit) {
        edit(ownContacts.getValue(id))
        ownVersions[id] = (ownVersions[id] ?: 1L) + 1
    }

    /** An own contact as the server holds it (opened). */
    fun own(id: String): JSONObject? = ownContacts[id]

    init {
        ownContacts[linkedId]!!.put("lk", bob)
    }

    private fun list(): JSONObject = JSONObject()
        .put("lv", listVersion)
        .put("ab", JSONArray().put(JSONObject().put("id", book1).put("n", "Personal").put("auto", true)).put(JSONObject().put("id", book2).put("n", "Work")))
        .put("tg", JSONObject()).put("abv", 1)
        .put("in", JSONArray().put(JSONObject().put("m", mailbox).put("o", bob).put("c", "2026-12-01T00:00:00Z").put("b", JSONArray().put(book1).put(book2))))
        .put("ob", JSONObject().put(ownId, JSONArray().put(book2)))
        .put("ol", JSONObject().put(linkedId, bob))
        .put("pb", JSONArray().put(JSONObject().put("id", pbId).put("st", "active").put("s", "1").put("p", myPart).put("by", bob).put("sg", 1)))
        .put("fps", JSONObject())
        .also { l -> mig?.let { l.put("mig", JSONObject(it.toString())) } }

    private val profile = JSONObject().put("n", JSONObject().put("g", "Mia").put("f", "Me"))
        .put("m", JSONArray().put(JSONObject().put("id", "x1").put("t", "Home").put("a", "mia@example.org").put("g", JSONArray().put("g1"))))

    private fun seal(purpose: String, value: Any, aad: ByteArray) = B64.enc(Aead.seal(AccountKeys.derive(ak, purpose), value.toString().toByteArray(), aad))

    val transport = Transport { path, body -> answer(path, body) }

    val blobs = { id: String ->
        calls.add("/api/v2/photos/blob/$id")
        putPhotos[id] ?: run {
            if (id != photoId) throw ApiException(404, "not_found")
            Aead.seal(photoKey, photo, Tokens.photoAad(UUID.fromString(photoId)))
        }
    }

    private fun ownKey() = AccountKeys.derive(ak, "own-contacts")

    private fun writing(path: String) {
        if (scope != "own") throw ApiException(403, "proxy_key_scope")
    }

    @Synchronized
    private fun answer(path: String, body: JSONObject): JSONObject {
        calls.add(path)
        return when (path) {
            "/api/v2/own/put" -> {
                writing(path)
                val id = body.getString("id")
                beforePut?.invoke(id)
                val contact = JSONObject(String(Aead.open(ownKey(), B64.dec(body.getString("data")), Tokens.ownContactAad(me, id))))
                val current = if (ownContacts.containsKey(id)) ownVersions[id] ?: 1L else deleted[id] ?: 0L
                val asked = body.getLong("version")
                if (asked != current) return JSONObject().put("rc", 5).put("version", current)
                ownContacts[id] = contact
                deleted.remove(id)
                ownVersions[id] = current + 1
                JSONObject().put("rc", 0).put("version", current + 1)
            }
            "/api/v2/own/delete" -> {
                writing(path)
                val id = body.getString("id")
                if (!ownContacts.containsKey(id)) return JSONObject().put("rc", 0).put("gone", true)
                val current = ownVersions[id] ?: 1L
                if (body.getLong("version") != current) return JSONObject().put("rc", 5).put("version", current)
                if (++deletes > deleteLimit) {
                    deletes--
                    throw ApiException(409, "limit")
                }
                ownContacts.remove(id)
                ownVersions.remove(id)
                deleted[id] = current + 1
                JSONObject().put("rc", 0).put("version", current + 1)
            }
            "/api/v2/photos/put" -> {
                writing(path)
                putPhotos[body.getString("id")] = B64.dec(body.getString("data"))
                JSONObject().put("rc", 0)
            }
            "/api/v2/photos/delete" -> {
                writing(path)
                val id = body.getString("id")
                if (id == photoId) throw ApiException(403, "proxy_key_scope")
                JSONObject().put("rc", if (putPhotos.remove(id) != null) 0 else 1)
            }
            "/api/p/v1/login" -> {
                if (body.getString("key") != keyId + "." + B64.enc(Kdf.hmacSha256(secret, "monster-pkey:auth".toByteArray()))) throw ApiException(401, "invalid_key")
                val wrap = Aead.seal(Kdf.hmacSha256(secret, "monster-pkey:wrap".toByteArray()), ak, "monster-pkey:$keyId".toByteArray())
                val dk = Aead.seal(Kdf.hmacSha256(secret, "monster-pkey:wrap".toByteArray()), myId.decryptionKey(), "monster-pkey-dk:$keyId".toByteArray())
                JSONObject().put("userid", me).put("wrap", B64.enc(wrap)).put("dk", B64.enc(dk)).put("publicKey", B64.enc(myId.bundle().encoded())).put("scope", scope)
            }
            "/api/v2/list/get" -> JSONObject().put("data", B64.enc(Aead.seal(AccountKeys.derive(ak, "connections"), list().toString().toByteArray(), Tokens.listAad(me))))
                .put("version", 7).put("inbox", JSONArray())
            "/api/v2/keys" -> {
                val keys = JSONObject()
                for (id in monster.mycontact.android.e2e.Json.strings(body.optJSONArray("ids"))) if (id == bob) keys.put(bob, B64.enc(bobServed().bundle().encoded()))
                JSONObject().put("keys", keys).put("rot", JSONObject())
            }
            "/api/v2/account/data" -> JSONObject().put("data", seal("profile", profile, Tokens.profileAad(me)))
                .put("photo", seal("profile", JSONObject().put("id", photoId).put("k", B64.enc(photoKey)).put("t", "image/jpeg"), Tokens.photoRefAad(me))).put("version", 2)
            "/api/v2/sync" -> {
                val upserts = JSONArray()
                if ((body.optJSONArray("mailboxes")?.length() ?: 0) > 0) {
                    val key = JSONObject().put("k", B64.enc(groupKey)).put("kv", 1).put("p", viewId).put("g", "grp")
                        .put("pa", JSONObject().put("e1", JSONObject().put("a", "bob.abcdefgh@bob.example")))
                    val wrapped = if (signedKey) Box.sealSigned(mailboxSigner(), myId.bundle(), "mailbox:$mailbox", key.toString().toByteArray())
                        else Box.seal(myId.bundle(), "mailbox:$mailbox", key.toString().toByteArray())
                    upserts.put(JSONObject().put("mailbox", mailbox).put("wrappedKey", B64.enc(wrapped)).put("keyVersion", 1).put("viewVersion", viewVersion)
                        .put("updated", "2026-12-12T10:00:00Z"))
                }
                val own = JSONArray()
                for ((id, c) in ownContacts) own.put(JSONObject().put("id", id).put("version", ownVersions[id] ?: 1L).put("updated", "2026-12-12T10:00:00Z")
                    .put("data", B64.enc(Aead.seal(AccountKeys.derive(ak, "own-contacts"), c.toString().toByteArray(), Tokens.ownContactAad(me, id)))))
                JSONObject().put("upserts", upserts).put("ownUpserts", own).put("cursor", "c1").put("full", true)
            }
            "/api/v2/views/read" -> JSONObject().put("views", JSONObject().put(viewId, JSONObject().put("keyVersion", 1).put("version", viewVersion)
                .put("data", B64.enc(Aead.seal(groupKey, view.toString().toByteArray(), Tokens.viewAad(UUID.fromString(viewId), 1))))))
            "/api/v2/phonebooks/get" -> {
                val settings = JSONObject().put("n", "Office").put("m", JSONArray()
                    .put(JSONObject().put("s", "1").put("u", me).put("p", myPart).put("l", "Mia"))
                    .put(JSONObject().put("s", "2").put("u", bob).put("p", bobPart).put("l", "Bob").put("mg", true)))
                val box = Box.sealSigned(bobId, myId.bundle(), "pb-member:$pbId:1", pbKey)
                JSONObject().put("phonebooks", JSONArray().put(JSONObject().put("id", pbId).put("version", 1)
                    .put("data", B64.enc(Aead.seal(pbKey, settings.toString().toByteArray(), Tokens.phonebookAad(pbId))))
                    .put("keys", JSONObject().put("m:1", B64.enc(box))).put("updated", "2026-12-12T10:00:00Z")))
            }
            "/api/v2/phonebooks/parts/get" -> {
                fun part(id: String, data: JSONObject) = JSONObject().put("part", id).put("updated", "2026-12-12T10:00:00Z")
                    .put("data", B64.enc(Aead.seal(pbKey, data.toString().toByteArray(), Tokens.phonebookPartAad(pbId, id))))
                val bobs = JSONObject().put("e", JSONArray().put(JSONObject().put("k", "o-1").put("c", JSONObject().put("n", JSONObject().put("g", "Reception"))
                    .put("p", JSONArray().put(JSONObject().put("t", "Work").put("n", "+49 40 1234567"))))))
                val mine = JSONObject().put("e", JSONArray().put(JSONObject().put("k", "o-2").put("c", JSONObject().put("n", JSONObject().put("g", "Front desk"))
                    .put("p", JSONArray().put(JSONObject().put("t", "Work").put("n", "040 1234567"))))))
                JSONObject().put("parts", JSONArray().put(part(bobPart, bobs)).put(part(myPart, mine)))
            }
            "/api/account/logout" -> JSONObject()
            else -> throw ApiException(403, "proxy_key_scope")
        }
    }

    private var http: HttpServer? = null

    /** Answers over HTTP on 127.0.0.1 (a Proxy logs in and syncs as with the real server); returns its address. */
    @Synchronized
    fun serve(): String {
        val h = http ?: HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { h ->
            h.createContext("/") { ex ->
                try {
                    val path = ex.requestURI.path
                    val (status, bytes) = try {
                        if (down) throw ApiException(503, "down")
                        if (ex.requestMethod == "GET" && path.startsWith("/api/v2/photos/blob/")) 200 to blobs(path.substringAfterLast('/'))
                        else {
                            val body = ex.requestBody.use { String(it.readAllBytes()) }
                            200 to answer(path, if (body.isBlank()) JSONObject() else JSONObject(body)).toString().toByteArray()
                        }
                    } catch (e: ApiException) {
                        e.status to JSONObject().put("error", e.code ?: "x").toString().toByteArray()
                    }
                    ex.sendResponseHeaders(status, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                } finally {
                    ex.close()
                }
            }
            h.start()
            http = h
        }
        return "http://127.0.0.1:${h.address.port}"
    }

    override fun close() {
        http?.stop(0)
    }

    companion object {
        /** The routes a proxy key may call (local-proxy-draft.md §3.1). */
        val READ_ROUTES = setOf("/api/p/v1/login", "/api/v2/list/get", "/api/v2/keys", "/api/v2/sync", "/api/v2/views/read", "/api/v2/account/data",
            "/api/v2/groups/list", "/api/v2/phonebooks/get", "/api/v2/phonebooks/parts/get", "/api/logout", "/api/account/logout")
    }
}
