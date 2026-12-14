package monster.mycontact.proxy

import monster.mycontact.proxy.Fixtures.PERSONAL
import monster.mycontact.proxy.Fixtures.WORK
import monster.mycontact.proxy.Fixtures.anna
import monster.mycontact.proxy.Fixtures.bert
import monster.mycontact.proxy.Fixtures.carl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CardDavTest {
    private var snapshot = Fixtures.snapshot(anna, bert, carl)
    private val log = ChangeLog.fresh().also { it.advance(snapshot) }
    private var chosen: Set<String>? = null
    private val dav = CardDav { CardDav.View(snapshot, log, chosen) }

    private fun req(method: String, path: String, body: String = "", vararg headers: Pair<String, String>) =
        dav.handle(CardDav.Request(method, path, mapOf(*headers), body))

    private val propAll = """<?xml version="1.0"?><D:propfind xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:carddav" xmlns:CS="http://calendarserver.org/ns/">
        <D:prop><D:resourcetype/><D:displayname/><D:getetag/><D:sync-token/><CS:getctag/><C:addressbook-home-set/><D:current-user-principal/></D:prop></D:propfind>"""

    @Test
    fun discovery() {
        val root = req("PROPFIND", "/dav/", propAll, "Depth" to "0")
        assertEquals(207, root.status)
        assertTrue(root.body.contains("<D:current-user-principal><D:href>/dav/principals/monster/</D:href></D:current-user-principal>"))
        val principal = req("PROPFIND", "/dav/principals/monster/", propAll, "Depth" to "0")
        assertTrue(principal.body.contains("<C:addressbook-home-set><D:href>/dav/books/</D:href></C:addressbook-home-set>"))
        val home = req("PROPFIND", "/dav/books/", propAll, "Depth" to "1")
        assertTrue(home.body.contains("<D:href>/dav/books/$PERSONAL/</D:href>"))
        assertTrue(home.body.contains("<D:displayname>Work</D:displayname>"))
        assertTrue(home.body.contains("<C:addressbook/>"))
        // only the chosen books
        chosen = setOf(WORK)
        val some = req("PROPFIND", "/dav/books/", propAll, "Depth" to "1")
        assertFalse(some.body.contains(PERSONAL))
        assertEquals(404, req("PROPFIND", "/dav/books/$PERSONAL/", propAll, "Depth" to "0").status)
    }

    @Test
    fun collectionListing() {
        val r = req("PROPFIND", "/dav/books/$WORK/", propAll, "Depth" to "1")
        assertEquals(207, r.status)
        assertTrue(r.body.contains("<D:href>/dav/books/$WORK/r-anna.vcf</D:href>"))
        assertTrue(r.body.contains("<D:href>/dav/books/$WORK/o-bert.vcf</D:href>"))
        assertFalse(r.body.contains("o-carl.vcf"))
        assertTrue(r.body.contains("<D:getetag>${CardDav.x(anna.etag)}</D:getetag>"))
        assertTrue(r.body.contains("<D:sync-token>${log.token()}</D:sync-token>"))
        // a property it does not have: 404 in its own propstat
        val missing = req("PROPFIND", "/dav/books/$WORK/", """<D:propfind xmlns:D="DAV:"><D:prop><D:quota-used-bytes/></D:prop></D:propfind>""", "Depth" to "0")
        assertTrue(missing.body.contains("<D:quota-used-bytes/></D:prop><D:status>HTTP/1.1 404 Not Found</D:status>"))
    }

    @Test
    fun multigetAndQuery() {
        val body = """<C:addressbook-multiget xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:carddav"><D:prop><D:getetag/><C:address-data/></D:prop>
            <D:href>/dav/books/$WORK/r-anna.vcf</D:href><D:href>http://127.0.0.1:8380/dav/books/$WORK/o-bert.vcf</D:href><D:href>/dav/books/$WORK/nobody.vcf</D:href>
            </C:addressbook-multiget>"""
        val r = req("REPORT", "/dav/books/$WORK/", body)
        assertEquals(207, r.status)
        assertTrue(r.body.contains("FN:Anna Schmidt"))
        assertTrue(r.body.contains("PHOTO;ENCODING=b;TYPE=JPEG:CQgH"))
        assertTrue(r.body.contains("FN:Bert Meier"))
        assertTrue(r.body.contains("<D:href>/dav/books/$WORK/nobody.vcf</D:href><D:status>HTTP/1.1 404 Not Found</D:status>"))
        val v4 = req("REPORT", "/dav/books/$WORK/", body.replace("<C:address-data/>", "<C:address-data content-type=\"text/vcard\" version=\"4.0\"/>"))
        assertTrue(v4.body.contains("VERSION:4.0"))
        val query = req("REPORT", "/dav/books/$PERSONAL/", """<C:addressbook-query xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:carddav"><D:prop><D:getetag/></D:prop></C:addressbook-query>""")
        assertTrue(query.body.contains("r-anna.vcf") && query.body.contains("o-carl.vcf") && !query.body.contains("o-bert.vcf"))
    }

    private fun syncReport(token: String) = """<D:sync-collection xmlns:D="DAV:" xmlns:C="urn:ietf:params:xml:ns:carddav"><D:sync-token>$token</D:sync-token>
        <D:sync-level>1</D:sync-level><D:prop><D:getetag/></D:prop></D:sync-collection>"""

    @Test
    fun syncCollection() {
        val first = req("REPORT", "/dav/books/$PERSONAL/", syncReport(""))
        assertEquals(207, first.status)
        assertTrue(first.body.contains("r-anna.vcf") && first.body.contains("o-carl.vcf"))
        val t1 = Regex("<D:sync-token>([^<]+)</D:sync-token>").find(first.body)!!.groupValues[1]

        // nothing changed: an empty answer with the same token
        val same = req("REPORT", "/dav/books/$PERSONAL/", syncReport(t1))
        assertFalse(same.body.contains("<D:response>"))
        assertTrue(same.body.contains("<D:sync-token>$t1</D:sync-token>"))

        // Anna changes, Carl goes, Bert comes into Personal
        val anna2 = Fixtures.card("r-anna.vcf", Fixtures.contact("Anna", "Schmidt-Neu", "+49 170 5550123"), PERSONAL, WORK)
        val bert2 = Fixtures.card("o-bert.vcf", Fixtures.contact("Bert", "Meier", "040 5550999"), PERSONAL, WORK)
        snapshot = Fixtures.snapshot(anna2, bert2, at = 2_000L)
        assertTrue(log.advance(snapshot))
        val delta = req("REPORT", "/dav/books/$PERSONAL/", syncReport(t1))
        assertTrue(delta.body.contains("<D:href>/dav/books/$PERSONAL/r-anna.vcf</D:href><D:propstat>"))
        assertTrue(delta.body.contains("<D:href>/dav/books/$PERSONAL/o-bert.vcf</D:href><D:propstat>"))
        assertTrue(delta.body.contains("<D:href>/dav/books/$PERSONAL/o-carl.vcf</D:href><D:status>HTTP/1.1 404 Not Found</D:status>"))
        val t2 = Regex("<D:sync-token>([^<]+)</D:sync-token>").find(delta.body)!!.groupValues[1]
        assertFalse(t1 == t2)
        // in Work: Anna, and Bert (his categories changed); Carl was never there
        val work = req("REPORT", "/dav/books/$WORK/", syncReport(t1))
        assertTrue(work.body.contains("r-anna.vcf"))
        assertFalse(work.body.contains("o-carl.vcf"))

        // a token of another epoch (a new state folder) or a made-up one: the client must load anew
        assertEquals(403, req("REPORT", "/dav/books/$PERSONAL/", syncReport("data:,mcp1-other-1")).status)
        assertEquals(403, req("REPORT", "/dav/books/$PERSONAL/", syncReport(t2.substringBeforeLast('-') + "-99")).status)
        assertTrue(req("REPORT", "/dav/books/$PERSONAL/", syncReport("bogus")).body.contains("valid-sync-token"))
    }

    @Test
    fun getAndReadOnly() {
        val g = req("GET", "/dav/books/$WORK/r-anna.vcf")
        assertEquals(200, g.status)
        assertEquals(anna.etag, g.headers["ETag"])
        assertTrue(g.body.startsWith("BEGIN:VCARD\r\nVERSION:3.0"))
        assertEquals(304, req("GET", "/dav/books/$WORK/r-anna.vcf", "", "If-None-Match" to anna.etag).status)
        assertTrue(req("GET", "/dav/books/$WORK/r-anna.vcf", "", "Accept" to "text/vcard;version=4.0").body.contains("VERSION:4.0"))
        assertEquals(404, req("GET", "/dav/books/$PERSONAL/o-bert.vcf").status)
        val all = req("GET", "/dav/books/$WORK/")
        assertEquals(2, Regex("BEGIN:VCARD").findAll(all.body).count())
        assertEquals(403, req("PUT", "/dav/books/$WORK/new.vcf", "BEGIN:VCARD\r\nEND:VCARD\r\n").status)
        assertEquals(403, req("DELETE", "/dav/books/$WORK/r-anna.vcf").status)
        assertEquals(400, req("PROPFIND", "/dav/books/", "<!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><x>&e;</x>").status)
        assertEquals("1, 3, addressbook", req("OPTIONS", "/dav/").headers["DAV"])
    }

    @Test
    fun beforeTheFirstSync() {
        val empty = CardDav { CardDav.View(null, null, null) }
        val r = empty.handle(CardDav.Request("PROPFIND", "/dav/books/", mapOf("Depth" to "1"), ""))
        assertEquals(207, r.status)
        assertEquals(404, empty.handle(CardDav.Request("GET", "/dav/books/$WORK/r-anna.vcf", emptyMap(), "")).status)
    }
}
