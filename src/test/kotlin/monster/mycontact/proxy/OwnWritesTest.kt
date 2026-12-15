package monster.mycontact.proxy

import monster.mycontact.android.e2e.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.Base64

/**
 * Changing own contacts through CardDAV (local-proxy-draft.md §11.4): a whole Proxy against the stand-in server
 * ([World] over HTTP) with a key of scope "own", requests through [Http] with the local password.
 */
class OwnWritesTest {
    private val w = World().also { it.scope = "own" }
    private val url = w.serve()
    private val state = State(Files.createTempDirectory("monster-proxy-writes").toFile())
    private val proxy = Proxy(state, url).also {
        it.setKey(w.keyText)
        it.sync()
    }
    private val http = Http(proxy) { null }
    private val auth = "Basic " + Base64.getEncoder().encodeToString("monster:${state.localPassword()}".toByteArray())
    private val admin = "Basic " + Base64.getEncoder().encodeToString("admin:${state.adminPassword()}".toByteArray())

    init {
        state.setLocalWrite(true)
    }

    @After
    fun close() {
        proxy.stop()
        w.close()
    }

    private fun req(method: String, path: String, body: String = "", vararg headers: Pair<String, String>) =
        http.route(CardDav.Request(method, path, mapOf("Host" to "127.0.0.1:8380", "Authorization" to auth) + headers.toMap(), body))

    private fun book(id: String) = "/dav/books/$id/"

    private fun vcard(vararg lines: String) = (listOf("BEGIN:VCARD", "VERSION:3.0") + lines + "END:VCARD").joinToString("\r\n") + "\r\n"

    private fun token(bookId: String) = Regex("<D:sync-token>([^<]+)</D:sync-token>").find(
        req("PROPFIND", book(bookId), "<D:propfind xmlns:D=\"DAV:\"><D:prop><D:sync-token/></D:prop></D:propfind>", "Depth" to "0").body)!!.groupValues[1]

    private fun ownIdOf(name: String) = proxy.view().snapshot!!.cards.first { it.name == name }.ownId!!

    @Test
    fun createChangeAndDelete() {
        val before = token(w.book1)
        val created = req("PUT", book(w.book1) + "abc-123.vcf", vcard("FN:Nina Neu", "N:Neu;Nina;;;", "TEL;TYPE=CELL:+49 170 1111111",
            "UID:client-uid-1", "X-CUSTOM:kept"), "If-None-Match" to "*")
        assertEquals(created.body, 201, created.status)
        val etag = created.headers["ETag"]!!
        // on the server: a new own contact in this address book (b), the client's lines kept, its UID too
        val id = ownIdOf("abc-123.vcf")
        val stored = w.own(id)!!
        assertEquals(listOf(w.book1), Json.strings(stored.getJSONArray("b")))
        assertEquals("Nina", stored.getJSONObject("n").getString("g"))
        assertTrue(Json.strings(stored.getJSONArray("raw")).containsAll(listOf("UID:client-uid-1", "X-CUSTOM:kept")))
        // served under the client's name with that ETag, and the sync token moved on
        val get = req("GET", book(w.book1) + "abc-123.vcf")
        assertEquals(200, get.status)
        assertEquals(etag, get.headers["ETag"])
        assertTrue(get.body.contains("UID:client-uid-1"))
        assertTrue(before != token(w.book1))
        // a sync keeps the name
        proxy.sync()
        assertEquals(etag, req("GET", book(w.book1) + "abc-123.vcf").headers["ETag"])

        // a change: If-Match required, a stale one refused
        val changed = vcard("FN:Nina Neu", "N:Neu;Nina;;;", "TEL;TYPE=CELL:+49 170 2222222", "UID:client-uid-1", "X-CUSTOM:kept")
        assertEquals(428, req("PUT", book(w.book1) + "abc-123.vcf", changed).status)
        assertEquals(412, req("PUT", book(w.book1) + "abc-123.vcf", changed, "If-Match" to "\"stale\"").status)
        assertEquals(412, req("PUT", book(w.book1) + "abc-123.vcf", changed, "If-None-Match" to "*").status)
        val ok = req("PUT", book(w.book1) + "abc-123.vcf", changed, "If-Match" to etag)
        assertEquals(ok.body, 204, ok.status)
        assertEquals("+49 170 2222222", w.own(id)!!.getJSONArray("p").getJSONObject(0).getString("n"))
        val etag2 = ok.headers["ETag"]!!
        assertFalse(etag == etag2)

        // delete: a stale ETag refused, then gone (the server's trash), and from the copy
        assertEquals(412, req("DELETE", book(w.book1) + "abc-123.vcf", "", "If-Match" to etag).status)
        assertEquals(204, req("DELETE", book(w.book1) + "abc-123.vcf", "", "If-Match" to etag2).status)
        assertNull(w.own(id))
        assertTrue(id in w.deleted)
        assertEquals(404, req("GET", book(w.book1) + "abc-123.vcf").status)
        assertEquals(404, req("DELETE", book(w.book1) + "abc-123.vcf").status)
    }

    @Test
    fun aChangeMadeElsewhereMeanwhileIsMerged() {
        val name = "o-${w.ownId}.vcf"
        val etag = req("GET", book(w.book2) + name).headers["ETag"]!!
        // the app changes the family name and the note just before the proxy writes; the proxy's client changes the
        // family name too and adds a mail
        w.beforePut = { id ->
            w.beforePut = null
            w.changeOwn(id) { c ->
                c.getJSONObject("n").put("f", "Elsewhere")
                c.put("nt", "from the app")
            }
        }
        val r = req("PUT", book(w.book2) + name, vcard("N:Client;Olga;;;", "FN:Olga Client", "TEL;TYPE=HOME:040 5550999", "EMAIL;TYPE=HOME:olga@example.org"),
            "If-Match" to etag)
        assertEquals(r.body, 204, r.status)
        assertNull("merged: no ETag, the client fetches the merged card", r.headers["ETag"])
        val c = w.own(w.ownId)!!
        assertEquals("the server's value stays", "Elsewhere", c.getJSONObject("n").getString("f"))
        assertTrue("the client's goes into the note", c.getString("nt").contains("Changed on this computer through the local proxy") &&
            c.getString("nt").contains("Client"))
        assertTrue(c.getString("nt").contains("from the app"))
        assertEquals("the client's own change is taken", "olga@example.org", c.getJSONArray("m").getJSONObject(0).getString("a"))
        // its address book stays (the earlier form: in the list's ob, now in b)
        assertEquals(listOf(w.book2), Json.strings(c.getJSONArray("b")))
        assertTrue(req("GET", book(w.book2) + name).body.contains("Changed on this computer"))
    }

    @Test
    fun aContactInTwoBooksLeavesOnlyOne() {
        val put = req("PUT", book(w.book1) + "two.vcf", vcard("FN:Tom Two", "N:Two;Tom;;;"), "If-None-Match" to "*")
        assertEquals(201, put.status)
        val id = ownIdOf("two.vcf")
        // the web puts it into Work too
        w.changeOwn(id) { it.put("b", org.json.JSONArray().put(w.book1).put(w.book2)) }
        proxy.sync()
        val etag = req("GET", book(w.book2) + "two.vcf").headers["ETag"]!!
        assertEquals(204, req("DELETE", book(w.book2) + "two.vcf", "", "If-Match" to etag).status)
        assertEquals(listOf(w.book1), Json.strings(w.own(id)!!.getJSONArray("b")))
        assertEquals(404, req("GET", book(w.book2) + "two.vcf").status)
        assertEquals(200, req("GET", book(w.book1) + "two.vcf").status)
    }

    @Test
    fun photos() {
        val image = java.awt.image.BufferedImage(1000, 500, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val png = java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(image, "png", it) }.toByteArray()
        val b64 = Base64.getEncoder().encodeToString(png)
        val r = req("PUT", book(w.book1) + "pic.vcf", vcard("FN:Pia Pic", "N:Pic;Pia;;;", "PHOTO;ENCODING=b;TYPE=PNG:$b64"), "If-None-Match" to "*")
        assertEquals(r.body, 201, r.status)
        val id = ownIdOf("pic.vcf")
        val ph = w.own(id)!!.getJSONObject("ph")
        assertTrue(w.putPhotos.containsKey(ph.getString("id")))
        assertEquals("image/jpeg", ph.getString("t"))
        // normalised: a JPEG at most 720 wide, served inline
        val served = proxy.view().snapshot!!.photoOf(proxy.view().snapshot!!.cards.first { it.name == "pic.vcf" })!!
        val back = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(served.data))
        assertEquals(720, back.width)
        val get = req("GET", book(w.book1) + "pic.vcf")
        assertTrue(get.body.contains("PHOTO;ENCODING=b;TYPE=JPEG:"))
        // the same card back (its photo as served): the photo stays, nothing uploaded
        val photosBefore = w.putPhotos.size
        val same = req("PUT", book(w.book1) + "pic.vcf", get.body.replace("FN:Pia Pic", "FN:Pia Pic").replace("N:Pic;Pia;;;", "N:Pic;Pia;Maria;;"),
            "If-Match" to get.headers["ETag"]!!)
        assertEquals(same.body, 204, same.status)
        assertEquals(photosBefore, w.putPhotos.size)
        assertEquals(ph.getString("id"), w.own(id)!!.getJSONObject("ph").getString("id"))
        // without a photo: removed from the contact
        val etag = req("GET", book(w.book1) + "pic.vcf").headers["ETag"]!!
        assertEquals(204, req("PUT", book(w.book1) + "pic.vcf", vcard("FN:Pia Pic", "N:Pic;Pia;;;"), "If-Match" to etag).status)
        assertFalse(w.own(id)!!.has("ph"))
        // not an image
        assertEquals(415, req("PUT", book(w.book1) + "bad.vcf", vcard("FN:Bad Pic", "N:Pic;Bad;;;", "PHOTO;ENCODING=b;TYPE=JPEG:AAAAAAAA")).status)
    }

    @Test
    fun onlyOwnContactsAndOnlyWhenAllowed() {
        val text = vcard("FN:X Y", "N:Y;X;;;")
        // received contacts, the own card, a phonebook, a collection, a reserved name
        assertEquals(403, req("PUT", book(w.book1) + "r-${w.bob}.vcf", text, "If-Match" to "*").status)
        assertEquals(403, req("DELETE", book(w.book1) + "r-${w.bob}.vcf").status)
        assertEquals(403, req("PUT", book(w.book1) + "me.vcf", text).status)
        assertEquals(403, req("DELETE", book(w.book1) + "me.vcf").status)
        assertTrue(req("PUT", book(w.book1) + "me.vcf", text).body.contains("Only your own contacts"))
        assertEquals(403, req("PUT", book("pb-${w.pbId}") + "new.vcf", text).status)
        assertEquals(403, req("PUT", book(w.book1), text).status)
        assertEquals(403, req("PUT", book(w.book1) + "r-new.vcf", text).status)
        assertEquals(403, req("PROPPATCH", book(w.book1), "").status)
        assertEquals(404, req("PUT", book("nobook") + "x.vcf", text).status)
        assertEquals(403, req("PUT", book(w.book1) + "group.vcf", vcard("FN:Group", "X-ADDRESSBOOKSERVER-KIND:group")).status)
        // the switch off: 403, and the privileges say read-only
        val props = "<D:propfind xmlns:D=\"DAV:\"><D:prop><D:current-user-privilege-set/></D:prop></D:propfind>"
        assertTrue(req("PROPFIND", book(w.book1), props, "Depth" to "0").body.contains("<D:write-content/>"))
        assertFalse(req("PROPFIND", book("pb-${w.pbId}"), props, "Depth" to "0").body.contains("<D:write-content/>"))
        val listing = req("PROPFIND", book(w.book1), props, "Depth" to "1").body
        assertFalse("a received contact stays read-only", Regex("r-${w.bob}\\.vcf</D:href><D:propstat><D:prop><D:current-user-privilege-set>[^/]*<D:privilege><D:read/></D:privilege><D:privilege><D:read-current-user-privilege-set/></D:privilege><D:privilege><D:write/>")
            .containsMatchIn(listing))
        state.setLocalWrite(false)
        val off = req("PUT", book(w.book1) + "x.vcf", text)
        assertEquals(403, off.status)
        assertTrue(off.body.contains("switched off"))
        assertFalse(req("PROPFIND", book(w.book1), props, "Depth" to "0").body.contains("<D:write-content/>"))
        // the switch on the status page (admin password, the page's token)
        val page = http.route(CardDav.Request("POST", "/write", mapOf("Host" to "127.0.0.1:8380", "Authorization" to admin), "csrf=${http.csrf}&target=local&on=1"))
        assertEquals(303, page.status)
        assertTrue(state.localWrite())
        assertTrue(http.route(CardDav.Request("GET", "/", mapOf("Host" to "127.0.0.1:8380", "Authorization" to admin), "")).body.contains("may change own contacts"))
        // a device password: off by default
        val (device, pw) = http.access.devices.add("Desk")
        val dev = "Basic " + Base64.getEncoder().encodeToString("monster:$pw".toByteArray())
        val r = http.route(CardDav.Request("PUT", book(w.book1) + "d.vcf", mapOf("Host" to "127.0.0.1:8380", "Authorization" to dev), text))
        assertEquals(403, r.status)
        http.access.devices.setWrite(device.id, true)
        val r2 = http.route(CardDav.Request("PUT", book(w.book1) + "d.vcf", mapOf("Host" to "127.0.0.1:8380", "Authorization" to dev), text))
        assertEquals(r2.body, 201, r2.status)
        // forgetting the key turns every switch off
        state.forgetAccount(privateMode = true)
        assertFalse(state.localWrite())
        assertFalse(http.access.devices.list().first().write)
    }

    @Test
    fun aReadKeyNeverWrites() {
        w.scope = "read"
        proxy.setKey(w.keyText)
        val r = req("PUT", book(w.book1) + "x.vcf", vcard("FN:X Y", "N:Y;X;;;"))
        assertEquals(403, r.status)
        assertTrue(r.body.contains("may only read"))
        val props = "<D:propfind xmlns:D=\"DAV:\"><D:prop><D:current-user-privilege-set/></D:prop></D:propfind>"
        assertFalse(req("PROPFIND", book(w.book1), props, "Depth" to "0").body.contains("<D:write"))
        assertFalse(w.calls.any { it.startsWith("/api/v2/own/") })
    }

    @Test
    fun theDeleteLimitAndTheServerOutOfReach() {
        w.deleteLimit = 0
        val name = "o-${w.ownId}.vcf"
        val d = req("DELETE", book(w.book2) + name)
        assertEquals(403, d.status)
        assertTrue(d.body.contains("200 contacts today"))
        assertNotNull(w.own(w.ownId))
        assertEquals(200, req("GET", book(w.book2) + name).status)
        // the server out of reach: 503 with Retry-After, nothing changed in the copy
        w.down = true
        val r = req("PUT", book(w.book1) + "later.vcf", vcard("FN:Lena Later", "N:Later;Lena;;;"))
        assertEquals(503, r.status)
        assertEquals(OwnWrites.RETRY, r.headers["Retry-After"])
        assertEquals(404, req("GET", book(w.book1) + "later.vcf").status)
    }

    @Test
    fun vcardFields() {
        val stored = Fixtures.contact("A", "B", "1").put("lk", "x").put("b", org.json.JSONArray().put("bk"))
            .put("raw", org.json.JSONArray().put("X-OLD:1").put("BEGIN:VCARD"))
        val incoming = Fixtures.contact("C", "D").put("raw", org.json.JSONArray().put("CATEGORIES:Personal").put("UID:mycontact-o-id1").put("X-NEW:2"))
        val out = OwnWrites.fromVcard(stored, incoming, "id1")
        assertEquals("C", out.getJSONObject("n").getString("g"))
        assertFalse("the card had no phone", out.has("p"))
        assertEquals("x", out.getString("lk"))
        assertEquals(listOf("X-NEW:2", "BEGIN:VCARD"), Json.strings(out.getJSONArray("raw")))
        assertTrue(OwnWrites.matches("W/\"a\", \"b\"", "\"b\"") && OwnWrites.matches("*", "\"z\"") && !OwnWrites.matches("\"a\"", "\"b\""))
    }

    /** A12: a client that drops unknown properties does not delete the stored bank accounts, keys and sizes. */
    @Test
    fun droppedExtensionsStay() {
        val stored = Fixtures.contact("A", "B", "1").put("ba", org.json.JSONArray().put(org.json.JSONObject().put("t", "Home").put("ib", "DE89370400440532013000")))
            .put("sz", org.json.JSONArray().put(org.json.JSONObject().put("t", "Shoes").put("v", "42")))
        val plain = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:C D\r\nN:D;C;;;\r\nEND:VCARD\r\n"
        val kept = OwnWrites.fromVcard(stored, Fixtures.contact("C", "D"), "id1", plain)
        assertEquals("C", kept.getJSONObject("n").getString("g"))
        assertEquals(1, kept.getJSONArray("ba").length())
        assertEquals(1, kept.getJSONArray("sz").length())
        // a client that keeps them: what it removed is gone
        val keeping = "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:C D\r\nX-SIZE;TYPE=shoes:42\r\nEND:VCARD\r\n"
        val incoming = Fixtures.contact("C", "D").put("sz", org.json.JSONArray().put(org.json.JSONObject().put("t", "Shoes").put("v", "42")))
        val gone = OwnWrites.fromVcard(stored, incoming, "id1", keeping)
        assertFalse(gone.has("ba"))
        assertEquals(1, gone.getJSONArray("sz").length())
        assertEquals(setOf("DE89370400440532013000"), OwnWrites.ibans(stored))
    }
}
