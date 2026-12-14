package monster.mycontact.proxy

import monster.mycontact.android.e2e.Json
import monster.mycontact.android.e2e.ListMarks
import monster.mycontact.business.Field
import monster.mycontact.crypto.Kdf
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.time.Instant

class CompanyModeTest {
    private lateinit var dir: File
    private lateinit var world: CompanyWorld
    private var mode: CompanyMode? = null
    private var marks: ListMarks.Store? = null

    @Before
    fun setUp() {
        marks = ListMarks.store
        dir = Files.createTempDirectory("company").toFile()
        world = CompanyWorld()
    }

    @After
    fun tearDown() {
        mode?.stop()
        world.close()
        dir.deleteRecursively()
        marks?.let { ListMarks.store = it }
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private fun company(bridgePort: Int = 0, token: String? = TOKEN, webhook: String? = null): CompanyMode {
        val state = State(File(dir, "state"))
        ListMarks.store = state.marks
        return CompanyMode(state, world.url, CompanyMode.Options(bridgePort, "127.0.0.1", null, token, webhook)).also { mode = it }
    }

    private fun card(v: CardDav.View, name: String, book: String = CompanyCards.CUSTOMERS) = v.snapshot!!.cardsIn(book).firstOrNull { it.name == name }

    private fun vcard(v: CardDav.View, name: String) = card(v, name)?.let { VCards.toVcard(it.contact, it.uid, it.categories, null) }

    // ------------------------------------------------------------------ the mapping (no server)

    @Test
    fun onlyTheGivenFields() {
        val contact = JSONObject().put("n", JSONObject().put("g", "Anna").put("f", "Schmidt").put("c", "Schmidt GmbH").put("vf", JSONArray().put("x")))
            .put("m", JSONArray().put(JSONObject().put("id", "m1").put("a", "a@example.org").put("vf", JSONArray().put(JSONObject().put("st", "s"))))
                .put(JSONObject().put("id", "m2").put("a", "b@example.org")))
            .put("p", JSONArray().put(JSONObject().put("id", "p1").put("n", "1")))
            .put("e", JSONArray().put(JSONObject().put("id", "e1").put("t", "Birthday").put("d", "1990-01-02")))
        val given = CompanyCards.given(contact, listOf(Field("name", "n", 0, "ok", 0), Field("mail", "m1", 1, "ok", 1),
            Field("phone", "p-gone", 0, "ok", 0), Field("birthday", "e1", 0, "declined", 0), Field("address", null, 0, "declined", 0)))
        assertEquals(JSONObject().put("g", "Anna").put("f", "Schmidt").toString(), given.getJSONObject("n").toString())
        assertEquals(listOf("m1"), Json.objects(given.getJSONArray("m")).map { it.getString("id") })
        assertFalse("no attestations", given.toString().contains("vf"))
        assertFalse(given.has("p")) // the entry is no longer in the card (withdrawn)
        assertFalse(given.has("e")) // declined
        val company = CompanyCards.given(contact, listOf(Field("company", "n", 0, "ok", 0)))
        assertEquals("{\"n\":{\"c\":\"Schmidt GmbH\"}}", company.toString())
        assertEquals(0, CompanyCards.given(contact, emptyList()).length())
        // a request id that does not fit a path becomes a hash
        assertEquals("dr-rq-one", CompanyCards.requestBook("rq-one").id)
        assertTrue(AddressBook.ID.matches(CompanyCards.requestBook("rq_with_underscores").id))
    }

    // ------------------------------------------------------------------ against the stand-in server

    @Test
    fun customersAsAddressBooks() {
        val c = company()
        c.setKey(world.keyText)
        c.pull()
        val v = c.view()
        assertEquals("Monster <Shop> GmbH", v.snapshot!!.title)
        assertEquals(listOf(CompanyCards.CUSTOMERS), v.books.map { it.id })
        val anna = vcard(v, CompanyCards.cardName(world.anna.id))!!
        assertTrue(anna.contains("N:Schmidt;Anna;;;"))
        assertTrue(anna.contains("EMAIL;TYPE=INTERNET,HOME:anna@example.org"))
        assertTrue(anna.contains("TEL;TYPE=CELL:+49 170 5550101"))
        assertFalse("not asked", anna.contains("anna@work.example"))
        assertFalse("declined", anna.contains("BDAY"))
        assertFalse("the company name was not asked of Anna", anna.contains("Schmidt GmbH"))
        val bob = vcard(v, CompanyCards.cardName(world.bob.id))!!
        assertTrue(bob.contains("FN:Builder & Sons"))
        assertFalse(bob.contains("Bob") || bob.contains("5550202"))

        // LDAP: the same, once each
        val entries = Ldap.entries(v)
        assertEquals(setOf("Anna Schmidt", "Builder & Sons"), entries.filter { it.parsedDN.isDescendantOf(Ldap.CONTACTS, false) }.map { it.getAttributeValue("cn") }.toSet())
        val ldapAnna = entries.first { it.getAttributeValue("cn") == "Anna Schmidt" }
        assertEquals(listOf("anna@example.org"), ldapAnna.getAttributeValues("mail").toList())

        // status
        val st = c.status()
        assertEquals("Monster <Shop> GmbH", st.name)
        assertEquals(2, st.customers)
        assertNull(st.error)
        assertNotNull(st.pulled)

        // one address book per data request, on request
        c.saveSettings(CompanyMode.Settings(carddav = true, perRequest = true))
        c.pull()
        val per = c.view()
        assertEquals(listOf(CompanyCards.CUSTOMERS, "dr-rq-one-000000001", "dr-rq-two-000000002"), per.books.map { it.id })
        assertNotNull(card(per, CompanyCards.cardName(world.anna.id), "dr-rq-one-000000001"))
        assertNull(card(per, CompanyCards.cardName(world.anna.id), "dr-rq-two-000000002"))

        // switched off: nothing served, and no customers' cards in the copy
        c.saveSettings(CompanyMode.Settings(carddav = false))
        assertNull(c.view().snapshot)
        c.pull()
        assertNull(c.copy!!.snapshot)
        assertEquals(2, c.status().customers)
    }

    @Test
    fun withdrawalAndStopSharingVanishWithSyncTokens() {
        val c = company()
        c.setKey(world.keyText)
        c.pull()
        val dav = CardDav { c.view() }
        val first = dav.handle(CardDav.Request("REPORT", "/dav/books/customers/", emptyMap(), syncReport("")))
        assertEquals(207, first.status)
        val t1 = Regex("<D:sync-token>([^<]+)</D:sync-token>").find(first.body)!!.groupValues[1]

        // Anna withdraws her mobile, Bob stops sharing
        world.change(world.anna) { it.getJSONArray("p").remove(0) }
        world.stopSharing(world.bob)
        c.pull()
        val v = c.view()
        val anna = vcard(v, CompanyCards.cardName(world.anna.id))!!
        assertFalse(anna.contains("TEL"))
        assertTrue(anna.contains("anna@example.org"))
        assertNull(card(v, CompanyCards.cardName(world.bob.id)))
        assertTrue(Ldap.entries(v).none { it.getAttributeValue("cn") == "Builder & Sons" })

        val delta = dav.handle(CardDav.Request("REPORT", "/dav/books/customers/", emptyMap(), syncReport(t1)))
        assertTrue(delta.body.contains("<D:href>/dav/books/customers/${CompanyCards.cardName(world.anna.id)}</D:href><D:propstat>"))
        assertTrue(delta.body.contains("<D:href>/dav/books/customers/${CompanyCards.cardName(world.bob.id)}</D:href><D:status>HTTP/1.1 404 Not Found</D:status>"))

        // the bridge's logs have them, as with the Docker bridge
        val withdrawn = File(dir, "state/withdrawn.jsonl").readText()
        assertTrue(withdrawn.contains("\"kind\":\"p\"") && withdrawn.contains("\"id\":\"p1\"") && withdrawn.contains(world.anna.id))

        // the copy survives a restart (sealed), with the same sync tokens
        c.stop()
        val again = company()
        assertEquals(c.copy!!.log!!.token(), again.view().log!!.token())
        assertNull(card(again.view(), CompanyCards.cardName(world.bob.id)))
    }

    @Test
    fun bridgeEndpointsWebhookAndRevokedKey() {
        val port = freePort()
        val secret = "webhook-secret-of-the-portal"
        val c = company(bridgePort = port, webhook = secret)
        c.setKey(world.keyText)
        c.start()
        c.pull()
        val base = "http://127.0.0.1:$port"
        assertEquals(200, call("$base/health", null).first)
        assertEquals(401, call("$base/customers", "wrong-token-wrong-token-wrong-token").first)
        val (status, customers) = call("$base/customers", TOKEN)
        assertEquals(200, status)
        assertEquals(setOf(world.anna.id, world.bob.id), Json.objects(customers!!.getJSONArray("customers")).map { it.getString("userId") }.toSet())
        assertEquals(0, call("$base/withdrawn?after=0", TOKEN).second!!.getInt("last"))
        assertEquals(0, call("$base/removed?after=0", TOKEN).second!!.getInt("last"))
        assertEquals("per_update", call("$base/usage", TOKEN).second!!.getString("plan"))

        // a caller's POST /pull updates the address books too
        world.change(world.anna) { it.getJSONArray("m").remove(0) }
        assertEquals(200, call("$base/pull", TOKEN, post = true).first)
        assertFalse(vcard(c.view(), CompanyCards.cardName(world.anna.id))!!.contains("anna@example.org"))
        assertEquals("m1", call("$base/withdrawn?after=0", TOKEN).second!!.getJSONArray("entries").getJSONObject(0).getString("id"))

        // the webhook: only signed and fresh; then a pull
        val body = JSONObject().put("type", "update").put("at", Instant.now().toString()).toString().toByteArray()
        assertEquals(401, call("$base/webhook", null, post = true, body = body, signature = "00").first)
        world.stopSharing(world.bob)
        val sig = Kdf.hmacSha256(secret.toByteArray(), body).joinToString("") { "%02x".format(it) }
        assertEquals(202, call("$base/webhook", null, post = true, body = body, signature = sig).first)
        waitFor { card(c.view(), CompanyCards.cardName(world.bob.id)) == null }
        // the same call again (a replay): refused, also after a restart
        assertEquals(409, call("$base/webhook", null, post = true, body = body, signature = sig).first)
        assertFalse(company(webhook = secret).firstTime(sig))
        mode = c

        // the key revoked: the error is shown, the copy deleted, nothing served (not GET /customers either)
        world.revoked = true
        try {
            c.pull()
            fail("must fail")
        } catch (_: Exception) {
        }
        assertTrue(c.status().error!!.contains("revoked"))
        assertTrue(c.status().notice!!.contains("deleted"))
        assertNull(c.view().snapshot)
        assertFalse(File(dir, "state/${CompanyMode.COPY}").exists())
        waitFor { runCatching { call("$base/customers", TOKEN).first }.getOrDefault(0) == 401 }
    }

    @Test
    fun outageAndMaximumAge() {
        var now = System.currentTimeMillis()
        val state = State(File(dir, "state"))
        ListMarks.store = state.marks
        val c = CompanyMode(state, world.url, CompanyMode.Options(0, "127.0.0.1", null, TOKEN, null)) { now }.also { mode = it }
        c.setKey(world.keyText)
        c.pull()
        // the server gone: the last copy is served, with the date it goes
        world.close()
        try {
            c.pull()
            fail("must fail")
        } catch (_: Exception) {
        }
        assertTrue(c.status().error!!.contains("cannot be reached"))
        assertTrue(c.status().error!!.contains("until"))
        assertNotNull(card(c.view(), CompanyCards.cardName(world.anna.id)))
        assertNotNull(StatusPage.ageWarning(now - 2 * 86_400_000L, now + 1, "pull", now))
        // 7 days without a pull: nothing served, and at the next failed pull the copy is deleted
        now += CompanyMode.MAX_AGE + 1
        assertNull(c.view().snapshot)
        try {
            c.pull()
        } catch (_: Exception) {
        }
        assertFalse(File(dir, "state/${CompanyMode.COPY}").exists())
        assertTrue(c.status().notice!!.contains("No pull since"))
    }

    @Test
    fun keptCustomerIsRefilteredAndCapped() {
        val contact = JSONObject().put("n", JSONObject().put("g", "Anna").put("f", "S"))
            .put("m", JSONArray().put(JSONObject().put("id", "m1").put("a", "a@example.org")))
            .put("p", JSONArray().put(JSONObject().put("id", "p1").put("n", "1")))
        fun pull(c: JSONObject?, fields: List<Field>) = monster.mycontact.business.Pull("2026-12-14T00:00:00Z",
            listOf(monster.mycontact.business.Customer("u-1", null, "rq-1", "K", fields, c)), emptyList())
        val all = listOf(Field("name", "n", 0, "ok", 0), Field("mail", "m1", 0, "ok", 0), Field("phone", "p1", 0, "ok", 0))
        val t0 = 1_000_000L
        val first = CompanyCards.snapshot(pull(contact, all), null, "co", "Co", false, t0)
        assertTrue(first.cards.single().contact.has("p"))
        // unreadable, and the phone no longer asked: kept without it
        val second = CompanyCards.snapshot(pull(null, all.take(2)), first, "co", "Co", false, t0 + 1000)
        assertFalse(second.cards.single().contact.has("p"))
        assertTrue(second.cards.single().contact.has("m"))
        assertEquals(t0 + 1000, second.kept[CompanyCards.cardName("u-1")])
        // still unreadable after 30 days: gone
        val third = CompanyCards.snapshot(pull(null, all), second, "co", "Co", false, t0 + 1000 + Snapshot.KEEP_UNREADABLE)
        assertTrue(third.cards.isEmpty())
    }

    @Test
    fun keyKindsAndModes() {
        val state = State(File(dir, "state"))
        ListMarks.store = state.marks
        val proxy = Proxy(state, world.url)
        try {
            proxy.setKey(world.keyText)
            assertNotNull(proxy.company)
            assertTrue(proxy.hasKey())
            // a proxy key in a folder in company mode is refused
            try {
                proxy.setKey("mcp_abcdefgh." + "A".repeat(43))
                fail("must be refused")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains("company mode"))
            }
            proxy.sync()
            assertEquals(2, proxy.view().snapshot!!.cards.size)
            assertEquals("testcompany1", proxy.status().keyId)
            // a new start in the same folder is in company mode again
            val again = Proxy(state, world.url)
            assertNotNull(again.company)
            assertEquals(2, again.view().snapshot!!.cards.size)
            again.stop()
            proxy.forget()
            assertNull(proxy.company)
            assertFalse(proxy.hasKey())
            assertFalse(File(dir, "state/${CompanyMode.COPY}").exists())
            // a key the server does not know
            try {
                proxy.setKey(world.keyText.dropLast(3) + "AAA")
                fail("must be refused")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains("does not know"))
            }
        } finally {
            proxy.stop()
        }
        assertEquals(5, CompanyMode.clampMinutes(1))
        assertEquals(7 * 24 * 60, CompanyMode.clampMinutes(1_000_000))
    }

    @Test
    fun statusPage() {
        val state = State(File(dir, "state"))
        ListMarks.store = state.marks
        val proxy = Proxy(state, world.url, companyOptions = CompanyMode.Options(0, "127.0.0.1", null, TOKEN, null))
        try {
            val page = StatusPage(proxy, { null })
            assertTrue(page.render("t", null).body.contains("company API key (<code>mcm_…</code>"))
            proxy.setKey(world.keyText)
            proxy.sync()
            val html = page.render("t", null).body
            assertTrue(html.contains("Company mode"))
            assertTrue(html.contains("Monster &lt;Shop&gt; GmbH"))
            assertTrue(html.contains("mcm_testcompany1…"))
            assertTrue(html.contains(">2, as of "))
            assertFalse("the private mode's key form is not shown", html.contains("placeholder=\"mcp_…\""))
            assertTrue(html.contains("/dav/books/customers/"))
            assertEquals("Saved. Pulling now.", page.act("/company", mapOf("carddav" to listOf("1"), "perRequest" to listOf("1"), "minutes" to listOf("2"))))
            assertTrue(proxy.company!!.settings().perRequest)
            assertEquals(5, proxy.company!!.settings().minutes)
            world.revoked = true
            try {
                proxy.sync()
            } catch (_: Exception) {
            }
            assertTrue(page.render("t", null).body.contains("revoked"))
        } finally {
            proxy.stop()
        }
    }

    private fun waitFor(condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!condition()) {
            if (System.currentTimeMillis() > end) fail("timed out")
            Thread.sleep(50)
        }
    }

    private fun syncReport(token: String) = """<D:sync-collection xmlns:D="DAV:"><D:sync-token>$token</D:sync-token><D:sync-level>1</D:sync-level><D:prop><D:getetag/></D:prop></D:sync-collection>"""

    private fun call(url: String, token: String?, post: Boolean = false, body: ByteArray? = null, signature: String? = null): Pair<Int, JSONObject?> {
        val c = URI.create(url).toURL().openConnection() as HttpURLConnection
        if (post) c.requestMethod = "POST"
        token?.let { c.setRequestProperty("Authorization", "Bearer $it") }
        signature?.let { c.setRequestProperty("X-Monster-Signature", it) }
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body) }
        }
        val status = c.responseCode
        val text = (if (status < 400) c.inputStream else c.errorStream)?.use { String(it.readAllBytes()) }
        return status to text?.takeIf { it.isNotBlank() }?.let { JSONObject(it) }
    }

    companion object {
        const val TOKEN = "a-bridge-token-of-at-least-32-characters"
    }
}
