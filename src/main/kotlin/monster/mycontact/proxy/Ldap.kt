package monster.mycontact.proxy

import com.unboundid.asn1.ASN1OctetString
import com.unboundid.ldap.listener.LDAPListener
import com.unboundid.ldap.listener.LDAPListenerClientConnection
import com.unboundid.ldap.listener.LDAPListenerConfig
import com.unboundid.ldap.listener.LDAPListenerRequestHandler
import com.unboundid.ldap.protocol.AddRequestProtocolOp
import com.unboundid.ldap.protocol.AddResponseProtocolOp
import com.unboundid.ldap.protocol.BindRequestProtocolOp
import com.unboundid.ldap.protocol.BindResponseProtocolOp
import com.unboundid.ldap.protocol.CompareRequestProtocolOp
import com.unboundid.ldap.protocol.CompareResponseProtocolOp
import com.unboundid.ldap.protocol.DeleteRequestProtocolOp
import com.unboundid.ldap.protocol.DeleteResponseProtocolOp
import com.unboundid.ldap.protocol.ExtendedRequestProtocolOp
import com.unboundid.ldap.protocol.ExtendedResponseProtocolOp
import com.unboundid.ldap.protocol.LDAPMessage
import com.unboundid.ldap.protocol.ModifyDNRequestProtocolOp
import com.unboundid.ldap.protocol.ModifyDNResponseProtocolOp
import com.unboundid.ldap.protocol.ModifyRequestProtocolOp
import com.unboundid.ldap.protocol.ModifyResponseProtocolOp
import com.unboundid.ldap.protocol.SearchRequestProtocolOp
import com.unboundid.ldap.protocol.SearchResultDoneProtocolOp
import com.unboundid.ldap.sdk.Control
import com.unboundid.ldap.sdk.DN
import com.unboundid.ldap.sdk.Entry
import com.unboundid.ldap.sdk.LDAPException
import com.unboundid.ldap.sdk.RDN
import com.unboundid.ldap.sdk.ResultCode
import com.unboundid.ldap.sdk.SearchScope
import monster.mycontact.android.e2e.Json
import org.json.JSONObject
import java.net.InetAddress

/**
 * The contacts over LDAP (ported from the server's Ldap.java, UnboundID), read-only, on 127.0.0.1 (in LAN mode LDAPS on
 * the LAN, and plain LDAP there if switched on): simple bind (any bind DN) with the local password from this computer
 * or a device password from anywhere ([Access]), then search
 *
 * - `ou=contacts,dc=mycontact,dc=monster`: every contact of the chosen address books once;
 * - `ou=<book>,ou=books,dc=mycontact,dc=monster`: one address book (its id, as in the CardDAV path).
 *
 * Entries are inetOrgPerson (cn, sn, givenName, mail, telephoneNumber, mobile, homePhone, o, ou, title,
 * postalAddress …); filters (substring, equality, and/or/not) are matched by UnboundID.
 */
class Ldap(private val view: () -> CardDav.View, private val access: Access) {
    /** Only the local password, from this computer (phase 1, the tests). */
    constructor(view: () -> CardDav.View, password: () -> String) : this(view, localOnly(password))

    private var listener: LDAPListener? = null

    /** Listens on [address]; with [ssl] as LDAPS. Returns the port. */
    fun start(address: String, port: Int, ssl: javax.net.ssl.SSLContext? = null): Int {
        val config = LDAPListenerConfig(port, Handler(null))
        config.listenAddress = InetAddress.getByName(address)
        config.maxConnections = 200
        config.maxMessageSizeBytes = 64 * 1024
        if (ssl != null) config.serverSocketFactory = ssl.serverSocketFactory
        val l = LDAPListener(config)
        l.startListening()
        listener = l
        return l.listenPort
    }

    fun stop() {
        listener?.shutDown(true)
        listener = null
    }

    private inner class Handler(private val connection: LDAPListenerClientConnection?) : LDAPListenerRequestHandler() {
        @Volatile private var bound = false

        override fun newInstance(connection: LDAPListenerClientConnection): LDAPListenerRequestHandler = Handler(connection)

        override fun processBindRequest(id: Int, request: BindRequestProtocolOp, controls: List<Control>): LDAPMessage {
            bound = false
            if (request.credentialsType != BindRequestProtocolOp.CRED_TYPE_SIMPLE) return bind(id, ResultCode.AUTH_METHOD_NOT_SUPPORTED, "Simple bind with the local password")
            val given = request.simplePassword?.stringValue() ?: ""
            if (given.isEmpty()) return bind(id, ResultCode.INAPPROPRIATE_AUTHENTICATION, "Bind with the local password or a device password from the proxy's status page")
            val remote = connection?.socket?.inetAddress
            if (access.limiter.blocked(remote)) return bind(id, ResultCode.BUSY, "Too many failed attempts, try again in a minute")
            if (access.check(null, given, remote) == null) {
                access.limiter.failed(remote)
                return bind(id, ResultCode.INVALID_CREDENTIALS, null)
            }
            bound = true
            return bind(id, ResultCode.SUCCESS, null)
        }

        private fun bind(id: Int, code: ResultCode, message: String?) = LDAPMessage(id, BindResponseProtocolOp(code.intValue(), null, message, null, null))

        override fun processSearchRequest(id: Int, request: SearchRequestProtocolOp, controls: List<Control>): LDAPMessage {
            try {
                // the root DSE, so clients find the naming context before they bind
                if (request.baseDN.isEmpty() && request.scope == SearchScope.BASE) {
                    val root = Entry("")
                    root.addAttribute("objectClass", "top")
                    root.addAttribute("namingContexts", BASE)
                    root.addAttribute("supportedLDAPVersion", "3")
                    root.addAttribute("vendorName", "mycontact.monster")
                    root.addAttribute("vendorVersion", "monster-proxy " + Main.VERSION)
                    send(id, root, request)
                    return done(id, ResultCode.SUCCESS, null)
                }
                if (!bound) return done(id, ResultCode.INSUFFICIENT_ACCESS_RIGHTS, "Bind with the local password first")
                val base = DN(request.baseDN)
                val top = DN(BASE)
                if (!top.isAncestorOf(base, true) && !base.isAncestorOf(top, true)) return done(id, ResultCode.NO_SUCH_OBJECT, null)
                val limit = if (request.sizeLimit > 0) minOf(request.sizeLimit, MAX_RESULTS) else MAX_RESULTS
                var sent = 0
                for (entry in entries(view())) {
                    if (!inScope(entry, base, request.scope) || !request.filter.matchesEntry(entry)) continue
                    if (sent == limit) return done(id, ResultCode.SIZE_LIMIT_EXCEEDED, null)
                    send(id, entry, request)
                    sent++
                }
                return done(id, ResultCode.SUCCESS, null)
            } catch (e: LDAPException) {
                return done(id, e.resultCode, e.diagnosticMessage)
            } catch (e: Exception) {
                monster.mycontact.android.e2e.Log.w("proxy.Ldap", "LDAP search failed", e)
                return done(id, ResultCode.OTHER, null)
            }
        }

        private fun send(id: Int, entry: Entry, request: SearchRequestProtocolOp) {
            val wanted = request.attributes
            var out = entry
            if (wanted.isNotEmpty() && !wanted.contains("*")) {
                val none = wanted.size == 1 && wanted[0] == "1.1"
                out = Entry(entry.dn)
                if (!none) for (name in wanted) if (entry.hasAttribute(name)) out.addAttribute(entry.getAttribute(name))
            }
            if (request.typesOnly()) {
                val types = Entry(out.dn)
                out.attributes.forEach { types.addAttribute(it.name, *arrayOf<ByteArray>()) }
                out = types
            }
            connection!!.sendSearchResultEntry(id, out)
        }

        private fun done(id: Int, code: ResultCode, message: String?) = LDAPMessage(id, SearchResultDoneProtocolOp(code.intValue(), null, message, null))

        override fun processAddRequest(id: Int, request: AddRequestProtocolOp, controls: List<Control>) =
            LDAPMessage(id, AddResponseProtocolOp(ResultCode.UNWILLING_TO_PERFORM.intValue(), null, READ_ONLY, null))

        override fun processDeleteRequest(id: Int, request: DeleteRequestProtocolOp, controls: List<Control>) =
            LDAPMessage(id, DeleteResponseProtocolOp(ResultCode.UNWILLING_TO_PERFORM.intValue(), null, READ_ONLY, null))

        override fun processModifyRequest(id: Int, request: ModifyRequestProtocolOp, controls: List<Control>) =
            LDAPMessage(id, ModifyResponseProtocolOp(ResultCode.UNWILLING_TO_PERFORM.intValue(), null, READ_ONLY, null))

        override fun processModifyDNRequest(id: Int, request: ModifyDNRequestProtocolOp, controls: List<Control>) =
            LDAPMessage(id, ModifyDNResponseProtocolOp(ResultCode.UNWILLING_TO_PERFORM.intValue(), null, READ_ONLY, null))

        override fun processCompareRequest(id: Int, request: CompareRequestProtocolOp, controls: List<Control>) =
            LDAPMessage(id, CompareResponseProtocolOp(ResultCode.UNWILLING_TO_PERFORM.intValue(), null, READ_ONLY, null))

        override fun processExtendedRequest(id: Int, request: ExtendedRequestProtocolOp, controls: List<Control>) =
            LDAPMessage(id, ExtendedResponseProtocolOp(ResultCode.UNWILLING_TO_PERFORM.intValue(), null, "Not supported", null, null, null as ASN1OctetString?))
    }

    companion object {
        const val BASE = "dc=mycontact,dc=monster"
        const val CONTACTS = "ou=contacts,$BASE"
        const val BOOKS = "ou=books,$BASE"
        const val MAX_RESULTS = 2000

        /** Access with the local password only (no devices, no LAN). */
        fun localOnly(password: () -> String): Access {
            val dir = java.nio.file.Files.createTempDirectory("monster-proxy-ldap").toFile().apply { deleteOnExit() }
            val state = object : SecretStore {
                override fun load(name: String) = if (name == State.PASSWORD) password() else null
                override fun save(name: String, value: String) {}
                override fun delete(name: String) {}
            }
            return Access(State(dir, state), Devices(dir), { LanSettings() })
        }
        private const val READ_ONLY = "The directory is read-only; change contacts in the app"

        private fun inScope(entry: Entry, base: DN, scope: SearchScope): Boolean {
            val dn = entry.parsedDN
            return when (scope) {
                SearchScope.BASE -> dn == base
                SearchScope.ONE -> base == dn.parent
                else -> base.isAncestorOf(dn, true)
            }
        }

        fun bookDn(book: AddressBook) = "ou=" + book.id + "," + BOOKS

        /** The tree: the base, ou=contacts with every contact once, ou=books with each chosen address book. */
        fun entries(v: CardDav.View): List<Entry> {
            val out = ArrayList<Entry>()
            out.add(Entry(BASE).apply { addAttribute("objectClass", "top", "domain"); addAttribute("dc", "mycontact") })
            out.add(Entry(CONTACTS).apply { addAttribute("objectClass", "top", "organizationalUnit"); addAttribute("ou", "contacts") })
            out.add(Entry(BOOKS).apply { addAttribute("objectClass", "top", "organizationalUnit"); addAttribute("ou", "books") })
            val s = v.snapshot ?: return out
            val books = v.books
            val seen = HashSet<String>()
            for (b in books) for (card in s.cardsIn(b.id)) if (seen.add(card.name)) entry(card, CONTACTS)?.let { out.add(it) }
            for (b in books) {
                out.add(Entry(bookDn(b)).apply {
                    addAttribute("objectClass", "top", "organizationalUnit")
                    addAttribute("ou", b.id)
                    addAttribute("description", b.name)
                })
                for (card in s.cardsIn(b.id)) entry(card, bookDn(b))?.let { out.add(it) }
            }
            return out
        }

        private fun s(o: JSONObject?, k: String): String {
            val v = o?.opt(k) ?: return ""
            return if (v == JSONObject.NULL) "" else v.toString().trim()
        }

        private fun join(vararg parts: String) = parts.filter { it.isNotEmpty() }.joinToString(" ")

        /** A contact as inetOrgPerson (the server's Ldap.entry); null if it has nothing to show it by. */
        fun entry(card: Card, parent: String): Entry? {
            val c = card.contact
            val n = c.optJSONObject("n")
            val company = s(n, "c")
            val o0 = c.optJSONArray("o")?.optJSONObject(0)
            val org = company.ifEmpty { s(o0, "c") }
            val person = join(s(n, "p"), s(n, "g"), s(n, "m"), s(n, "f"), s(n, "s"))
            var cn = if (company.isNotEmpty()) join(company, s(n, "lf")) else person.ifEmpty { s(c, "nk") }
            val phones = LinkedHashSet<String>()
            val mobiles = LinkedHashSet<String>()
            val homes = LinkedHashSet<String>()
            val faxes = LinkedHashSet<String>()
            val mails = LinkedHashSet<String>()
            for (p in Json.objects(c.optJSONArray("p"))) {
                val number = s(p, "n")
                if (number.isEmpty()) continue
                when (s(p, "t")) {
                    "Mobile", "Mobile work" -> mobiles.add(number)
                    "Home" -> homes.add(number)
                    "Fax", "Fax work" -> faxes.add(number)
                    else -> phones.add(number)
                }
            }
            for (cp in Json.objects(c.optJSONArray("cp"))) {
                if (s(cp, "p").isNotEmpty()) phones.add(s(cp, "p"))
                if (s(cp, "m").isNotEmpty()) mails.add(s(cp, "m"))
            }
            for (m in Json.objects(c.optJSONArray("m"))) if (s(m, "a").isNotEmpty()) mails.add(s(m, "a"))
            if (cn.isEmpty()) cn = phones.firstOrNull() ?: mobiles.firstOrNull() ?: mails.firstOrNull() ?: ""
            if (cn.isEmpty()) return null

            val e = Entry(DN(RDN("uid", card.uid), DN(parent)))
            e.addAttribute("objectClass", "top", "person", "organizationalPerson", "inetOrgPerson")
            e.addAttribute("uid", card.uid)
            e.addAttribute("cn", cn)
            e.addAttribute("displayName", cn)
            // sn is required by person; companies and contacts without a family name use their whole name
            e.addAttribute("sn", if (s(n, "f").isNotEmpty() && company.isEmpty()) s(n, "f") else cn)
            if (company.isEmpty() && s(n, "g").isNotEmpty()) e.addAttribute("givenName", s(n, "g"))
            if (org.isNotEmpty()) e.addAttribute("o", org)
            if (s(o0, "d").isNotEmpty()) e.addAttribute("ou", s(o0, "d"))
            if (s(o0, "ti").isNotEmpty()) e.addAttribute("title", s(o0, "ti"))
            if (phones.isNotEmpty()) e.addAttribute("telephoneNumber", phones)
            if (mobiles.isNotEmpty()) e.addAttribute("mobile", mobiles)
            if (homes.isNotEmpty()) e.addAttribute("homePhone", homes)
            if (faxes.isNotEmpty()) e.addAttribute("facsimileTelephoneNumber", faxes)
            if (mails.isNotEmpty()) e.addAttribute("mail", mails)
            val a = c.optJSONArray("a")?.optJSONObject(0)
            if (a != null) {
                if (s(a, "s").isNotEmpty()) e.addAttribute("street", s(a, "s"))
                if (s(a, "pc").isNotEmpty()) e.addAttribute("postalCode", s(a, "pc"))
                if (s(a, "c").isNotEmpty()) e.addAttribute("l", s(a, "c"))
                if (s(a, "r").isNotEmpty()) e.addAttribute("st", s(a, "r"))
                val lines = listOf(s(a, "s"), join(s(a, "pc"), s(a, "c")), s(a, "co")).filter { it.isNotEmpty() }.map { it.replace("$", "\\24") }
                if (lines.isNotEmpty()) e.addAttribute("postalAddress", lines.joinToString("$"))
            }
            if (s(c, "nk").isNotEmpty()) e.addAttribute("description", s(c, "nk"))
            val w = c.optJSONArray("w")?.optJSONObject(0)
            if (s(w, "u").isNotEmpty()) e.addAttribute("labeledURI", s(w, "u"))
            return e
        }
    }
}
