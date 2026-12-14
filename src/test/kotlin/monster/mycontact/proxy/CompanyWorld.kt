package monster.mycontact.proxy

import com.sun.net.httpserver.HttpServer
import monster.mycontact.android.api.ApiException
import monster.mycontact.android.e2e.B64
import monster.mycontact.android.e2e.Json
import monster.mycontact.crypto.AccountKeys
import monster.mycontact.crypto.Aead
import monster.mycontact.crypto.Box
import monster.mycontact.crypto.Identity
import monster.mycontact.crypto.Kdf
import monster.mycontact.crypto.Tokens
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.util.UUID

/**
 * A stand-in server for company mode, over HTTP on 127.0.0.1 (the library's bridge takes a server address): one
 * company with two customers who answered data requests.
 *
 * - Anna (request "rq-one-000000001", ref K-1): gave her name, one mail address (m1) and her mobile (p1), declined her
 *   birthday; her card has more (a work address m2, a birthday, a company name), which must not show.
 * - Bob (request "rq-two-000000002", ref K-2): gave his company name.
 *
 * Tests change the cards ([cards]), end a share ([stopSharing]), revoke the key ([revoked]).
 */
class CompanyWorld : AutoCloseable {
    val me = UUID.randomUUID().toString()
    val ak = Aead.newKey()
    val myId = Identity.generate()
    private val keyId = "testcompany1"
    private val secret = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
    val keyText = "mcm_$keyId." + B64.url(secret)

    class Customer(val id: String, val identity: Identity, val mailbox: String, val view: String, val groupKey: ByteArray, val request: String, val ref: String,
                   val fields: JSONArray)

    val anna = Customer(UUID.randomUUID().toString(), Identity.generate(), UUID.randomUUID().toString(), UUID.randomUUID().toString(), Aead.newKey(),
        "rq-one-000000001", "K-1", JSONArray()
            .put(JSONObject().put("t", "name").put("e", "n").put("l", 0).put("s", "ok"))
            .put(JSONObject().put("t", "mail").put("e", "m1").put("l", 1).put("s", "ok"))
            .put(JSONObject().put("t", "phone").put("e", "p1").put("l", 0).put("s", "ok"))
            .put(JSONObject().put("t", "birthday").put("e", JSONObject.NULL).put("l", 0).put("s", "declined")))
    val bob = Customer(UUID.randomUUID().toString(), Identity.generate(), UUID.randomUUID().toString(), UUID.randomUUID().toString(), Aead.newKey(),
        "rq-two-000000002", "K-2", JSONArray().put(JSONObject().put("t", "company").put("e", "n").put("l", 0).put("s", "ok")))

    /** The cards as each customer shares them with the company. */
    val cards = mutableMapOf(
        anna.id to JSONObject()
            .put("n", JSONObject().put("g", "Anna").put("f", "Schmidt").put("c", "Schmidt GmbH"))
            .put("m", JSONArray().put(JSONObject().put("id", "m1").put("t", "Home").put("a", "anna@example.org"))
                .put(JSONObject().put("id", "m2").put("t", "Work").put("a", "anna@work.example")))
            .put("p", JSONArray().put(JSONObject().put("id", "p1").put("t", "Mobile").put("n", "+49 170 5550101")))
            .put("e", JSONArray().put(JSONObject().put("id", "e1").put("t", "Birthday").put("d", "1990-01-02"))),
        bob.id to JSONObject().put("n", JSONObject().put("g", "Bob").put("f", "Builder").put("c", "Builder & Sons"))
            .put("p", JSONArray().put(JSONObject().put("id", "p9").put("t", "Work").put("n", "+49 40 5550202"))),
    )
    private val versions = HashMap<String, Long>()
    private val sharing = linkedSetOf(anna.id, bob.id)

    @Volatile var revoked = false
    val calls = java.util.Collections.synchronizedList(ArrayList<String>())

    private var listData: String = ""
    private var listVersion = 1L

    init {
        putList(JSONObject().put("lv", 1).put("fps", JSONObject()).put("in", JSONArray(listOf(anna, bob).map { entry(it) })))
    }

    private fun entry(c: Customer) = JSONObject().put("m", c.mailbox).put("o", c.id).put("c", "2026-12-01T00:00:00Z")
        .put("dr", JSONObject().put("id", c.request).put("ref", c.ref).put("f", c.fields))

    private fun putList(l: JSONObject) {
        listData = B64.enc(Aead.seal(AccountKeys.derive(ak, "connections"), l.toString().toByteArray(), Tokens.listAad(me)))
    }

    /** The customer ends the share: the mailbox is gone (no upsert), as on the server. */
    fun stopSharing(c: Customer) {
        sharing.remove(c.id)
    }

    /** The customer changes what the company sees (a new view version). */
    fun change(c: Customer, edit: (JSONObject) -> Unit) {
        edit(cards.getValue(c.id))
        versions[c.id] = (versions[c.id] ?: 1) + 1
    }

    private val http: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { h ->
        h.createContext("/") { ex ->
            try {
                val path = ex.requestURI.path
                val (status, bytes) = try {
                    val body = ex.requestBody.use { String(it.readAllBytes()) }
                    200 to answer(path, if (body.isBlank()) JSONObject() else JSONObject(body)).toString().toByteArray()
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
    }

    val url = "http://127.0.0.1:${http.address.port}"

    override fun close() = http.stop(0)

    @Synchronized
    private fun answer(path: String, body: JSONObject): JSONObject {
        calls.add(path)
        if (revoked && path != "/api/account/logout") throw ApiException(401, "invalid_key")
        return when (path) {
            "/api/b/v1/login" -> {
                if (body.getString("key") != keyId + "." + B64.enc(Kdf.hmacSha256(secret, "monster-bkey:auth".toByteArray()))) throw ApiException(401, "invalid_key")
                val wrap = Aead.seal(Kdf.hmacSha256(secret, "monster-bkey:wrap".toByteArray()), ak, "monster-bkey:$keyId".toByteArray())
                JSONObject().put("userid", me).put("wrap", B64.enc(wrap)).put("identity", B64.enc(myId.wrap(ak, me))).put("publicKey", B64.enc(myId.bundle().encoded()))
            }
            "/api/v2/business/state" -> JSONObject().put("registered", true).put("name", "Monster <Shop> GmbH").put("domain", "shop.example")
            "/api/v2/business/usage" -> JSONObject().put("plan", "per_update").put("months", JSONObject())
            "/api/v2/list/get" -> JSONObject().put("data", listData).put("version", listVersion).put("inbox", JSONArray())
            "/api/v2/list/put" -> {
                listData = body.getString("data")
                listVersion++
                JSONObject().put("rc", 0).put("version", listVersion)
            }
            "/api/v2/keys" -> {
                val keys = JSONObject()
                for (id in Json.strings(body.optJSONArray("ids"))) listOf(anna, bob).firstOrNull { it.id == id }?.let { keys.put(id, B64.enc(it.identity.bundle().encoded())) }
                JSONObject().put("keys", keys).put("rot", JSONObject()).put("gone", JSONArray())
            }
            "/api/v2/sync" -> {
                val upserts = JSONArray()
                for (m in Json.objects(body.optJSONArray("mailboxes")).map { it.getString("m") }) {
                    val c = listOf(anna, bob).firstOrNull { it.mailbox == m } ?: continue
                    if (c.id !in sharing) continue
                    val key = JSONObject().put("k", B64.enc(c.groupKey)).put("kv", 1).put("p", c.view)
                    val wrapped = Box.sealSigned(c.identity, myId.bundle(), "mailbox:$m", key.toString().toByteArray())
                    upserts.put(JSONObject().put("mailbox", m).put("wrappedKey", B64.enc(wrapped)).put("keyVersion", 1).put("viewVersion", versions[c.id] ?: 1)
                        .put("updated", "2026-12-12T10:00:00Z"))
                }
                JSONObject().put("upserts", upserts).put("deletes", JSONArray()).put("retry", JSONArray()).put("cursor", "c1").put("full", true)
            }
            "/api/v2/views/read" -> {
                val out = JSONObject()
                for (id in Json.strings(body.optJSONArray("ids"))) {
                    val c = listOf(anna, bob).firstOrNull { it.view == id } ?: continue
                    val view = JSONObject().put("c", cards.getValue(c.id)).put("v", 1)
                    out.put(id, JSONObject().put("keyVersion", 1).put("version", versions[c.id] ?: 1)
                        .put("data", B64.enc(Aead.seal(c.groupKey, view.toString().toByteArray(), Tokens.viewAad(UUID.fromString(id), 1)))))
                }
                JSONObject().put("views", out)
            }
            "/api/account/logout", "/api/logout" -> JSONObject()
            else -> throw ApiException(403, "apikey_scope")
        }
    }
}
