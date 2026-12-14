package monster.mycontact.proxy

import monster.mycontact.proxy.Fixtures.PERSONAL
import monster.mycontact.proxy.Fixtures.WORK
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

/** The desk phone directories, compared line by line with the server's format (CardDav.java, phonebook()). */
class PhonesTest {
    private fun p(t: String, n: String, l: String? = null) = JSONObject().put("t", t).put("n", n).apply { if (l != null) put("l", l) }

    private val zoe = Fixtures.card("o-zoe.vcf", JSONObject().put("n", JSONObject().put("g", "Zoë").put("f", "Müller & <Söhne>"))
        .put("p", JSONArray().put(p("Mobile", "+49 (170) 555-0123")).put(p("Home", "040 555")).put(p("Work", "030 1", "Büro \"2\"")).put(p("Fax", "040 9"))), PERSONAL)
    private val acme = Fixtures.card("o-acme.vcf", JSONObject().put("n", JSONObject().put("c", "ACME")).put("p", JSONArray().put(p("Work", "0800 1")))
        .put("cp", JSONArray().put(JSONObject().put("nm", "Reception").put("p", "0800 2"))), WORK)
    private val oma = Fixtures.card("o-oma.vcf", JSONObject().put("nk", "Oma\u0001").put("p", JSONArray().put(p("Home", "07 1"))), PERSONAL, WORK)
    private val none = Fixtures.card("o-none.vcf", Fixtures.contact("No", "Number", mail = "no@example.org"), PERSONAL)
    private val cards = listOf(zoe, acme, oma, none)

    private fun wellFormed(xml: String) {
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun yealink() {
        val xml = Phones.render("yealink", cards)!!
        assertEquals("""<?xml version="1.0" encoding="UTF-8"?>
<YealinkIPPhoneBook>
<Title>mycontact.monster</Title>
<Menu Name="mycontact.monster">
<Unit Name="ACME" Phone1="08001" Phone2="08002" Phone3="" default_photo="Resource:"/>
<Unit Name="Oma" Phone1="071" Phone2="" Phone3="" default_photo="Resource:"/>
<Unit Name="Zoë Müller &amp; &lt;Söhne&gt;" Phone1="+491705550123" Phone2="040555" Phone3="0301" default_photo="Resource:"/>
</Menu>
</YealinkIPPhoneBook>
""", xml)
        wellFormed(xml)
    }

    @Test
    fun snom() {
        val xml = Phones.render("snom", cards)!!
        assertEquals("""<?xml version="1.0" encoding="UTF-8"?>
<SnomIPPhoneDirectory>
<Title>mycontact.monster</Title>
<Prompt>Prompt</Prompt>
<DirectoryEntry><Name>ACME (Work)</Name><Telephone>08001</Telephone></DirectoryEntry>
<DirectoryEntry><Name>ACME (Reception)</Name><Telephone>08002</Telephone></DirectoryEntry>
<DirectoryEntry><Name>Oma</Name><Telephone>071</Telephone></DirectoryEntry>
<DirectoryEntry><Name>Zoë Müller &amp; &lt;Söhne&gt; (Mobile)</Name><Telephone>+491705550123</Telephone></DirectoryEntry>
<DirectoryEntry><Name>Zoë Müller &amp; &lt;Söhne&gt; (Home)</Name><Telephone>040555</Telephone></DirectoryEntry>
<DirectoryEntry><Name>Zoë Müller &amp; &lt;Söhne&gt; (Büro &quot;2&quot;)</Name><Telephone>0301</Telephone></DirectoryEntry>
<DirectoryEntry><Name>Zoë Müller &amp; &lt;Söhne&gt; (Fax)</Name><Telephone>0409</Telephone></DirectoryEntry>
</SnomIPPhoneDirectory>
""", xml)
        wellFormed(xml)
    }

    @Test
    fun grandstream() {
        val xml = Phones.render("grandstream", cards)!!
        val ph = { type: String, n: String -> "<Phone type=\"$type\"><phonenumber>$n</phonenumber><accountindex>1</accountindex></Phone>" }
        assertEquals("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<AddressBook>\n" +
            "<Contact><LastName>ACME</LastName><FirstName></FirstName>${ph("Work", "08001")}${ph("Work", "08002")}</Contact>\n" +
            "<Contact><LastName>Oma</LastName><FirstName></FirstName>${ph("Home", "071")}</Contact>\n" +
            "<Contact><LastName>Müller &amp; &lt;Söhne&gt;</LastName><FirstName>Zoë</FirstName>${ph("Cell", "+491705550123")}${ph("Home", "040555")}${ph("Work", "0301")}${ph("Work", "0409")}</Contact>\n" +
            "</AddressBook>\n", xml)
        wellFormed(xml)
    }

    @Test
    fun paths() {
        val v = CardDav.View(Fixtures.snapshot(zoe, acme, oma, none), null, null)
        fun get(path: String, method: String = "GET") = Phones.handle(CardDav.Request(method, path, emptyMap(), ""), v)
        val all = get("/dav/phonebook/yealink.xml")
        assertEquals(200, all.status)
        assertEquals("text/xml; charset=utf-8", all.contentType)
        assertEquals(3, Regex("<Unit ").findAll(all.body).count()) // Oma is in two books: once
        assertEquals(get("/dav/phonebook/grandstream.xml").body, get("/dav/phonebook/grandstream/phonebook.xml").body)
        assertEquals(get("/dav/phonebook/snom.xml").body, get("/dav/phonebook/snom/phonebook.xml").body)
        val work = get("/dav/phonebook/$WORK/yealink.xml").body
        assertTrue(work.contains("ACME") && work.contains("Oma") && !work.contains("Zoë"))
        assertEquals(get("/dav/phonebook/$WORK/grandstream.xml").body, get("/dav/phonebook/$WORK/grandstream/phonebook.xml").body)
        assertEquals(404, get("/dav/phonebook/cisco.xml").status)
        assertEquals(404, get("/dav/phonebook/yealink.xml/x").status)
        assertEquals(404, get("/dav/phonebook/nope/yealink.xml").status)
        assertEquals(405, get("/dav/phonebook/yealink.xml", "PUT").status)
        assertEquals("", get("/dav/phonebook/yealink.xml", "HEAD").body)
        // a book not chosen for this proxy is not served
        val chosen = CardDav.View(Fixtures.snapshot(zoe, acme), null, setOf(PERSONAL))
        assertEquals(404, Phones.handle(CardDav.Request("GET", "/dav/phonebook/$WORK/snom.xml", emptyMap(), ""), chosen).status)
        assertTrue(!Phones.handle(CardDav.Request("GET", "/dav/phonebook/snom.xml", emptyMap(), ""), chosen).body.contains("ACME"))
    }

    @Test
    fun escaping() {
        assertEquals("a&amp;b&lt;c&gt;d&quot;e'f\tg", Phones.x("a&b<c>d\"e'f\tg\u0000\u001F￾"))
        assertEquals("😀", Phones.x("😀"))
        assertEquals("ab", Phones.x("a\uD800b"))
    }
}
