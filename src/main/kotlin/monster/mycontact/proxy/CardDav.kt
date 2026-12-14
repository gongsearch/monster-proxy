package monster.mycontact.proxy

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import javax.xml.parsers.DocumentBuilderFactory

/**
 * CardDAV (RFC 6352 subset, ported from the server's CardDav.java), read-only, one collection per address book chosen
 * for this proxy (local-proxy-draft.md §2):
 *
 * ```
 * /.well-known/carddav            → /dav/
 * /dav/                           root (current-user-principal)
 * /dav/principals/monster/        the principal (addressbook-home-set)
 * /dav/books/                     the address book home
 * /dav/books/{book}/              an address book: the account's (its id) or a shared phonebook ("pb-" + id)
 * /dav/books/{book}/{card}.vcf    a contact: me.vcf, r-{owner}.vcf, o-{id}.vcf, mycontact-pb-….vcf
 * ```
 *
 * PROPFIND, REPORT addressbook-multiget / addressbook-query / sync-collection (RFC 6578, the proxy's own tokens), GET
 * of vCard 3.0 or 4.0 (address-data version, Accept) with photos inline.
 *
 * Writing (local-proxy-draft.md §11.4): PUT and DELETE of own contacts in the account's address books ([OwnWrites]),
 * only when the request's [Writer] may (private mode, a key of scope "own", the password's write switch on); the
 * write privileges are advertised only then and only for those. Received contacts, the own card, shared phonebooks
 * and anything else: 403 ([OWN_ONLY]). PROPPATCH, MKCOL, MOVE, COPY and the like: 403.
 */
class CardDav(private val writes: OwnWrites? = null, private val view: () -> View) {

    /**
     * Whether the request's password may change own contacts ([why] not, as the answer's text) and who it is ([by]:
     * "this computer" or the device's name, for the note of a merged change).
     */
    class Writer(val may: Boolean, val by: String, val why: String?) {
        companion object {
            val NONE = Writer(false, "", "Read-only.")
        }
    }

    /** What one request sees: the snapshot (null before the first sync), the sync tokens, the chosen books. */
    class View(val snapshot: Snapshot?, val log: ChangeLog?, val chosen: Set<String>?) {
        val books: List<AddressBook> get() = snapshot?.collections?.filter { chosen == null || it.id in chosen } ?: emptyList()
        fun book(id: String) = books.firstOrNull { it.id == id }
    }

    class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String) {
        fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    class Response(val status: Int, val body: String = "", val contentType: String? = null, val headers: Map<String, String> = emptyMap())

    fun handle(r: Request, writer: Writer = Writer.NONE): Response {
        val dav = mapOf("DAV" to "1, 3, addressbook")
        if (r.method == "OPTIONS") return Response(200, headers = dav + ("Allow" to "OPTIONS, GET, HEAD, PUT, DELETE, PROPFIND, REPORT"))
        val parts = try {
            r.path.removePrefix(ROOT.trimEnd('/')).split('/').filter { it.isNotEmpty() }.map { URLDecoder.decode(it, Charsets.UTF_8) }
        } catch (_: IllegalArgumentException) {
            return Response(400, "Bad path", TEXT, dav)
        }
        val out = try {
            when (r.method) {
                "PROPFIND" -> propfind(r, parts, writer)
                "REPORT" -> report(r, parts, writer)
                "GET", "HEAD" -> get(r, parts)
                "PUT", "DELETE" -> write(r, parts, writer)
                "PROPPATCH", "MKCOL", "MOVE", "COPY", "POST", "LOCK", "UNLOCK" ->
                    Response(403, "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<D:error xmlns:D=\"DAV:\"><D:need-privileges/></D:error>", XML)
                else -> Response(405)
            }
        } catch (e: BadRequest) {
            Response(400, e.message ?: "Bad request", TEXT)
        }
        return Response(out.status, if (r.method == "HEAD") "" else out.body, out.contentType, dav + out.headers)
    }

    private class BadRequest(message: String) : Exception(message)

    // ------------------------------------------------------------------ writing (OwnWrites)

    /** PUT or DELETE of /dav/books/{book}/{card}: only own contacts in the account's address books, only if [w] may. */
    private fun write(r: Request, parts: List<String>, w: Writer): Response {
        if (parts.size != 3 || parts[0] != "books") return Response(403, OWN_ONLY, TEXT)
        val v = view()
        val b = v.book(parts[1]) ?: return Response(404, "No such address book.", TEXT)
        if (b.kind != "book") return Response(403, OWN_ONLY, TEXT)
        val name = parts[2]
        val card = v.snapshot!!.cardsIn(b.id).firstOrNull { it.name == name }
        if (if (card != null) card.ownId == null else reserved(name)) return Response(403, OWN_ONLY, TEXT)
        if (r.method == "DELETE" && card == null) return Response(404, "No such contact.", TEXT)
        if (!w.may || writes == null) return Response(403, w.why ?: "Read-only.", TEXT)
        return if (r.method == "PUT") writes.put(b.id, name, r.body, r.header("If-Match"), r.header("If-None-Match"), w.by)
            else writes.delete(b.id, name, r.header("If-Match"), w.by)
    }

    /** Write privileges for [b] (and the own cards in it) for this request: an account's address book, a writer that may. */
    private fun writable(b: AddressBook, w: Writer) = w.may && writes != null && b.kind == "book"

    // ------------------------------------------------------------------ XML

    private data class Prop(val ns: String, val name: String)

    private fun parse(body: String): Document = try {
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = true
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        f.setFeature("http://xml.org/sax/features/external-general-entities", false)
        f.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        f.isXIncludeAware = false
        f.isExpandEntityReferences = false
        val b = f.newDocumentBuilder()
        b.setErrorHandler(null)
        b.parse(ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)))
    } catch (e: Exception) {
        throw BadRequest("Not well-formed XML")
    }

    private fun children(parent: Node?): List<Element> {
        if (parent == null) return emptyList()
        val nodes = parent.childNodes
        return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
    }

    private fun child(parent: Node?, ns: String, name: String): Element? = children(parent).firstOrNull { it.localName == name && it.namespaceURI == ns }

    /** The requested properties; null = all (allprop or an empty body). */
    private fun requested(parent: Element): List<Prop>? {
        val prop = child(parent, D, "prop") ?: return null
        return children(prop).map { Prop(it.namespaceURI ?: "", it.localName) }
    }

    /** The vCard version asked for in address-data (version="4.0"), else 3.0. */
    private fun versionOf(parent: Element): String {
        val data = child(child(parent, D, "prop"), C, "address-data") ?: return "3.0"
        return if (data.getAttribute("version") == "4.0") "4.0" else "3.0"
    }

    private fun prefix(ns: String) = when (ns) {
        D -> "D"
        C -> "C"
        CS -> "CS"
        else -> null
    }

    private fun element(p: Prop, value: String?): String {
        val prefix = prefix(p.ns)
        val open = if (prefix != null) "$prefix:${p.name}" else "X:${p.name} xmlns:X=\"${x(p.ns)}\""
        val close = if (prefix != null) "$prefix:${p.name}" else "X:${p.name}"
        return if (value.isNullOrEmpty()) "<$open/>" else "<$open>$value</$close>"
    }

    private fun response(out: StringBuilder, href: String, available: Map<Prop, String>, requested: List<Prop>?) {
        out.append("<D:response><D:href>").append(x(href)).append("</D:href>")
        val found = StringBuilder()
        val missing = StringBuilder()
        if (requested == null) {
            for ((k, v) in available) if (k.name != "address-data") found.append(element(k, v))
        } else {
            for (p in requested) if (available.containsKey(p)) found.append(element(p, available[p])) else missing.append(element(p, null))
        }
        if (found.isNotEmpty()) out.append("<D:propstat><D:prop>").append(found).append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>")
        if (missing.isNotEmpty()) out.append("<D:propstat><D:prop>").append(missing).append("</D:prop><D:status>HTTP/1.1 404 Not Found</D:status></D:propstat>")
        out.append("</D:response>")
    }

    private fun gone(out: StringBuilder, href: String) {
        out.append("<D:response><D:href>").append(x(href)).append("</D:href><D:status>HTTP/1.1 404 Not Found</D:status></D:response>")
    }

    private fun multistatus(body: StringBuilder) = Response(207, HEAD + body + "</D:multistatus>", XML)

    private fun href(path: String) = "<D:href>${x(path)}</D:href>"

    private fun common(displayName: String?, type: String, privileges: String = READ_ONLY): MutableMap<Prop, String> {
        val m = LinkedHashMap<Prop, String>()
        m[Prop(D, "resourcetype")] = type
        if (displayName != null) m[Prop(D, "displayname")] = x(displayName)
        m[Prop(D, "current-user-principal")] = href(PRINCIPAL)
        m[Prop(D, "principal-collection-set")] = href(ROOT + "principals/")
        m[Prop(C, "addressbook-home-set")] = href(HOME)
        m[Prop(D, "current-user-privilege-set")] = privileges
        return m
    }

    private fun bookPath(b: AddressBook) = HOME + b.id + "/"

    private fun cardPath(b: AddressBook, card: Card) = bookPath(b) + URLEncoder.encode(card.name, Charsets.UTF_8).replace("+", "%20")

    private fun collectionProps(v: View, b: AddressBook, w: Writer): Map<Prop, String> {
        val m = common(b.name, "<D:collection/><C:addressbook/>", if (writable(b, w)) READ_WRITE else READ_ONLY)
        val token = v.log?.token() ?: ""
        m[Prop(C, "addressbook-description")] = x(b.name)
        m[Prop(C, "supported-address-data")] = "<C:address-data-type content-type=\"text/vcard\" version=\"3.0\"/>" +
            "<C:address-data-type content-type=\"text/vcard\" version=\"4.0\"/>"
        m[Prop(C, "max-resource-size")] = "10000000"
        m[Prop(D, "sync-token")] = x(token)
        m[Prop(CS, "getctag")] = x(token)
        m[Prop(D, "owner")] = href(PRINCIPAL)
        m[Prop(D, "supported-report-set")] = "<D:supported-report><D:report><C:addressbook-multiget/></D:report></D:supported-report>" +
            "<D:supported-report><D:report><C:addressbook-query/></D:report></D:supported-report>" +
            "<D:supported-report><D:report><D:sync-collection/></D:report></D:supported-report>"
        return m
    }

    private fun cardProps(v: View, b: AddressBook, card: Card, withData: Boolean, version: String, w: Writer): Map<Prop, String> {
        val m = LinkedHashMap<Prop, String>()
        m[Prop(D, "resourcetype")] = ""
        m[Prop(D, "getetag")] = x(card.etag)
        m[Prop(D, "getcontenttype")] = "text/vcard; charset=utf-8"
        m[Prop(D, "current-user-privilege-set")] = if (card.ownId != null && writable(b, w)) READ_WRITE_CARD else READ_ONLY
        if (withData) m[Prop(C, "address-data")] = x(render(v, card, version))
        return m
    }

    fun render(v: View, card: Card, version: String = "3.0"): String =
        VCards.toVcard(card.contact, card.uid, card.categories, v.snapshot?.photoOf(card), version)

    private fun wantsData(requested: List<Prop>?) = requested != null && Prop(C, "address-data") in requested

    // ------------------------------------------------------------------ requests

    private fun bodyRoot(r: Request): Element? = if (r.body.isBlank()) null else parse(r.body).documentElement

    private fun propfind(r: Request, parts: List<String>, w: Writer): Response {
        val root = bodyRoot(r)
        val requested = root?.let { if (child(it, D, "prop") != null) requested(it) else null }
        val version = root?.let { versionOf(it) } ?: "3.0"
        val deep = r.header("Depth") != "0"
        val v = view()
        val out = StringBuilder()
        when {
            parts.isEmpty() -> response(out, ROOT, common("mycontact.monster", "<D:collection/>"), requested)
            parts[0] == "principals" && parts.size == 1 -> response(out, ROOT + "principals/", common(null, "<D:collection/>"), requested)
            parts[0] == "principals" && parts.size == 2 && parts[1] == State.USER -> {
                val m = common("mycontact.monster", "<D:principal/>")
                m[Prop(D, "principal-URL")] = href(PRINCIPAL)
                response(out, PRINCIPAL, m, requested)
            }
            parts[0] == "books" && parts.size == 1 -> {
                response(out, HOME, common(null, "<D:collection/>"), requested)
                if (deep) for (b in v.books) response(out, bookPath(b), collectionProps(v, b, w), requested)
            }
            parts[0] == "books" && parts.size == 2 -> {
                val b = v.book(parts[1]) ?: return Response(404)
                response(out, bookPath(b), collectionProps(v, b, w), requested)
                if (deep) for (card in v.snapshot!!.cardsIn(b.id)) response(out, cardPath(b, card), cardProps(v, b, card, wantsData(requested), version, w), requested)
            }
            parts[0] == "books" && parts.size == 3 -> {
                val b = v.book(parts[1]) ?: return Response(404)
                val card = v.snapshot!!.cardsIn(b.id).firstOrNull { it.name == parts[2] } ?: return Response(404)
                response(out, cardPath(b, card), cardProps(v, b, card, wantsData(requested), version, w), requested)
            }
            else -> return Response(404)
        }
        return multistatus(out)
    }

    /** A card name of [b] from an href (absolute or a path), or null if it is not in this collection. */
    private fun nameOf(b: AddressBook, href: String): String? {
        var path = href.trim()
        try {
            if (path.startsWith("http://") || path.startsWith("https://")) path = URI(path).rawPath
            path = URLDecoder.decode(path, Charsets.UTF_8)
        } catch (e: Exception) {
            return null
        }
        return if (path.startsWith(bookPath(b))) path.substring(bookPath(b).length) else null
    }

    private fun report(r: Request, parts: List<String>, w: Writer): Response {
        if (parts.size != 2 || parts[0] != "books") return Response(403)
        val v = view()
        val b = v.book(parts[1]) ?: return Response(404)
        val root = parse(r.body).documentElement
        val requested = requested(root)
        val version = versionOf(root)
        val data = wantsData(requested)
        val cards = v.snapshot!!.cardsIn(b.id).associateBy { it.name }
        val out = StringBuilder()
        when (root.localName) {
            "addressbook-multiget" -> for (e in children(root)) {
                if (e.localName != "href") continue
                val card = nameOf(b, e.textContent)?.let { cards[it] }
                if (card == null) gone(out, e.textContent.trim()) else response(out, cardPath(b, card), cardProps(v, b, card, data, version, w), requested)
            }
            // filters are not applied: the collection is small, clients filter themselves (as the server)
            "addressbook-query" -> for (card in cards.values) response(out, cardPath(b, card), cardProps(v, b, card, data, version, w), requested)
            "sync-collection" -> {
                val token = child(root, D, "sync-token")?.textContent?.trim().orEmpty()
                val log = v.log
                if (token.isEmpty() || log == null) {
                    for (card in cards.values) response(out, cardPath(b, card), cardProps(v, b, card, data, version, w), requested)
                } else {
                    val since = log.since(token) ?: return Response(403,
                        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<D:error xmlns:D=\"DAV:\"><D:valid-sync-token/></D:error>", XML)
                    val (changed, removed) = log.changes(b.id, since)
                    for (name in changed) {
                        val card = cards[name]
                        if (card != null) response(out, cardPath(b, card), cardProps(v, b, card, data, version, w), requested)
                        else gone(out, bookPath(b) + URLEncoder.encode(name, Charsets.UTF_8).replace("+", "%20"))
                    }
                    for (name in removed) gone(out, bookPath(b) + URLEncoder.encode(name, Charsets.UTF_8).replace("+", "%20"))
                }
                out.append("<D:sync-token>").append(x(log?.token() ?: "")).append("</D:sync-token>")
            }
            else -> return Response(403)
        }
        return multistatus(out)
    }

    private fun get(r: Request, parts: List<String>): Response {
        val v = view()
        val version = if (r.header("Accept")?.contains("version=4.0") == true) "4.0" else "3.0"
        if (parts.size == 2 && parts[0] == "books") {
            // the whole address book as one .vcf (simple clients, downloads)
            val b = v.book(parts[1]) ?: return Response(404)
            return Response(200, v.snapshot!!.cardsIn(b.id).joinToString("") { render(v, it, version) }, VCARD)
        }
        if (parts.size != 3 || parts[0] != "books") return Response(if (parts.isEmpty()) 200 else 404, "mycontact.monster CardDAV (monster-proxy)", TEXT)
        val b = v.book(parts[1]) ?: return Response(404)
        val card = v.snapshot!!.cardsIn(b.id).firstOrNull { it.name == parts[2] } ?: return Response(404)
        val none = r.header("If-None-Match")
        if (none != null && (none.trim() == "*" || none.contains(card.etag))) return Response(304, headers = mapOf("ETag" to card.etag))
        return Response(200, render(v, card, version), VCARD, mapOf("ETag" to card.etag))
    }

    companion object {
        const val ROOT = "/dav/"
        const val HOME = "/dav/books/"
        const val PRINCIPAL = "/dav/principals/" + State.USER + "/"
        private const val D = "DAV:"
        private const val C = "urn:ietf:params:xml:ns:carddav"
        private const val CS = "http://calendarserver.org/ns/"
        const val XML = "application/xml; charset=utf-8"
        const val TEXT = "text/plain; charset=utf-8"
        const val VCARD = "text/vcard; charset=utf-8"
        private const val HEAD = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<D:multistatus xmlns:D=\"DAV:\" xmlns:C=\"$C\" xmlns:CS=\"$CS\">"
        private const val READ_ONLY = "<D:privilege><D:read/></D:privilege><D:privilege><D:read-current-user-privilege-set/></D:privilege>"
        /** An address book the request may write to: change, add and remove cards (not its properties). */
        private const val READ_WRITE = READ_ONLY + "<D:privilege><D:write/></D:privilege><D:privilege><D:write-content/></D:privilege>" +
            "<D:privilege><D:bind/></D:privilege><D:privilege><D:unbind/></D:privilege>"
        /** An own contact the request may change. */
        private const val READ_WRITE_CARD = READ_ONLY + "<D:privilege><D:write/></D:privilege><D:privilege><D:write-content/></D:privilege>"

        /** The answer to a write anywhere but an own contact. */
        const val OWN_ONLY = "Only your own contacts can be changed here (not received contacts, your own card or shared phonebooks)."

        /** Names of cards the proxy makes itself (the own card, received contacts): never a new own contact's. */
        fun reserved(name: String) = name == "me.vcf" || name.startsWith("r-")

        /** XML text and attributes: & < > " escaped, characters XML 1.0 forbids (C0 controls, lone surrogates) left out. */
        fun x(s: String): String = Phones.x(s)
    }
}
