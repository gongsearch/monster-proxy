package monster.mycontact.proxy

import com.unboundid.asn1.ASN1OctetString
import com.unboundid.ldap.listener.LDAPListener
import com.unboundid.ldap.listener.LDAPListenerClientConnection
import com.unboundid.ldap.listener.LDAPListenerConfig
import com.unboundid.ldap.listener.LDAPListenerExceptionHandler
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
import java.util.concurrent.ConcurrentHashMap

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
    private var reaper: java.util.concurrent.ScheduledExecutorService? = null

    /** The open connections: per client address (the cap), and each one's state (the idle timeouts). */
    private val perAddress = ConcurrentHashMap<String, Int>()
    private val open = ConcurrentHashMap<LDAPListenerClientConnection, Handler>()
    /** This listener speaks LDAPS (set at [start]); else device passwords count only as [Access.deviceAllowed] says. */
    @Volatile private var secure = false
    @Volatile private var lastErrorLog = 0L

    /** A connection ended (however): its slot is free; the address's entry goes with its last connection. */
    private fun release(connection: LDAPListenerClientConnection) {
        open.remove(connection)?.let { h -> perAddress.compute(h.addressKey) { _, n -> if (n == null || n <= 1) null else n - 1 } }
    }

    /**
     * Frees the slots of connections that are over without the library having said so (its reader thread ended, or
     * its socket is closed): the count of an address must not depend on a callback arriving.
     */
    private fun sweep() {
        for (c in open.keys) {
            val over = c.state == Thread.State.TERMINATED || runCatching { c.socket?.isClosed != false }.getOrDefault(true)
            if (over) release(c)
        }
    }

    /** Listens on [address]; with [ssl] as LDAPS. Returns the port. */
    @Synchronized
    fun start(address: String, port: Int, ssl: javax.net.ssl.SSLContext? = null): Int {
        val config = LDAPListenerConfig(port, Handler(null))
        config.listenAddress = InetAddress.getByName(address)
        config.maxConnections = MAX_CONNECTIONS
        // small: a search is a base and a filter. The library decodes filters recursively, so a short message bounds
        // the nesting an unauthenticated client can send (security review M12; see also [Handler.newInstance])
        config.maxMessageSizeBytes = MAX_MESSAGE
        secure = ssl != null
        config.exceptionHandler = object : LDAPListenerExceptionHandler {
            override fun connectionCreationFailure(socket: java.net.Socket?, cause: Throwable?) {}
            override fun connectionTerminated(connection: LDAPListenerClientConnection, cause: LDAPException?) {
                release(connection)
            }
        }
        if (ssl != null) config.serverSocketFactory = ssl.serverSocketFactory
        val l = LDAPListener(config)
        l.startListening()
        listener = l
        if (reaper == null) reaper = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "monster-proxy-ldap-idle").apply { isDaemon = true } }
            .also { it.scheduleWithFixedDelay({ runCatching { reap() } }, 1, 1, java.util.concurrent.TimeUnit.SECONDS) }
        return l.listenPort
    }

    @Synchronized
    fun stop() {
        listener?.shutDown(true)
        listener = null
        reaper?.shutdownNow()
        reaper = null
    }

    /**
     * Closes connections that did not bind within [BIND_SECONDS] (a socket held open without logging in) and bound
     * ones idle for [IDLE_MINUTES].
     */
    internal fun reap(now: Long = System.currentTimeMillis()) {
        sweep()
        for ((c, h) in open) {
            val limit = if (h.bound) IDLE_MINUTES * 60_000L else BIND_SECONDS * 1000L
            if (now - h.lastActivity > limit) runCatching { c.close() }
        }
    }

    private inner class Handler(private val connection: LDAPListenerClientConnection?) : LDAPListenerRequestHandler() {
        @Volatile var bound = false
        @Volatile var lastActivity = System.currentTimeMillis()
        val addressKey: String = Limiter.key(connection?.socket?.inetAddress)

        override fun newInstance(connection: LDAPListenerClientConnection): LDAPListenerRequestHandler {
            val remote = connection.socket?.inetAddress
            val key = Limiter.key(remote)
            val cap = if (remote?.isLoopbackAddress == true) PER_LOOPBACK else PER_ADDRESS
            // at the cap: first drop the ones that are over already, so ended connections never lock an address out
            if ((perAddress[key] ?: 0) >= cap) sweep()
            val count = perAddress.merge(key, 1, Int::plus) ?: 1
            if (count > cap) {
                perAddress.compute(key) { _, n -> if (n == null || n <= 1) null else n - 1 }
                throw LDAPException(ResultCode.BUSY, "Too many connections from this address")
            }
            // The connection is its own reader thread, and the library decodes each message there before any handler
            // runs. A message nested deeply enough overflows that thread's stack (an Error, before bind): end the
            // connection quietly and free its slot, with one short log line and no stack trace (security review M12).
            connection.setUncaughtExceptionHandler { _, e ->
                // at most one line in ten seconds, however many such connections come
                val now = System.currentTimeMillis()
                if (now - lastErrorLog > 10_000L) {
                    lastErrorLog = now
                    monster.mycontact.android.e2e.Log.w("proxy.Ldap", "An LDAP connection was closed: ${e.javaClass.simpleName}")
                }
                runCatching { connection.close() }
                release(connection)
            }
            return Handler(connection).also { open[connection] = it }
        }

        override fun processBindRequest(id: Int, request: BindRequestProtocolOp, controls: List<Control>): LDAPMessage {
            bound = false
            lastActivity = System.currentTimeMillis()
            if (request.credentialsType != BindRequestProtocolOp.CRED_TYPE_SIMPLE) return bind(id, ResultCode.AUTH_METHOD_NOT_SUPPORTED, "Simple bind with the local password")
            val given = request.simplePassword?.stringValue() ?: ""
            if (given.isEmpty()) return bind(id, ResultCode.INAPPROPRIATE_AUTHENTICATION, "Bind with the local password or a device password from the proxy's status page")
            val remote = connection?.socket?.inetAddress
            val limited = access.limited(remote)
            if (limited && access.limiter.blocked(remote)) return bind(id, ResultCode.BUSY, "Too many failed attempts, try again in a minute")
            if (access.check(null, given, remote, if (secure) Access.Channel.TLS else Access.Channel.PLAIN_LDAP) == null) {
                if (limited) access.limiter.failed(remote)
                return bind(id, ResultCode.INVALID_CREDENTIALS, null)
            }
            bound = true
            return bind(id, ResultCode.SUCCESS, null)
        }

        private fun bind(id: Int, code: ResultCode, message: String?) = LDAPMessage(id, BindResponseProtocolOp(code.intValue(), null, message, null, null))

        override fun processSearchRequest(id: Int, request: SearchRequestProtocolOp, controls: List<Control>): LDAPMessage {
            lastActivity = System.currentTimeMillis()
            try {
                // the root DSE, so clients find the naming context before they bind
                if (request.baseDN.isEmpty() && request.scope == SearchScope.BASE) {
                    val root = Entry("")
                    root.addAttribute("objectClass", "top")
                    root.addAttribute("namingContexts", BASE)
                    root.addAttribute("supportedLDAPVersion", "3")
                    root.addAttribute("vendorName", "mycontact.monster")
                    // the exact version only after bind (security review M25)
                    if (bound) root.addAttribute("vendorVersion", "monster-proxy " + Main.VERSION)
                    send(id, root, request)
                    return done(id, ResultCode.SUCCESS, null)
                }
                if (!bound) return done(id, ResultCode.INSUFFICIENT_ACCESS_RIGHTS, "Bind with the local password first")
                if (depth(request.filter) > MAX_FILTER_DEPTH) return done(id, ResultCode.ADMIN_LIMIT_EXCEEDED, "The filter is nested too deeply")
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
            } catch (e: StackOverflowError) {
                return done(id, ResultCode.ADMIN_LIMIT_EXCEEDED, null)
            } catch (e: OutOfMemoryError) {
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
        const val MAX_CONNECTIONS = 200
        /** One LDAP message (a bind, a search with its filter). */
        const val MAX_MESSAGE = 8 * 1024
        /** Nested and/or/not in a search filter; deeper ones are refused before they are matched. */
        const val MAX_FILTER_DEPTH = 32

        /** How deep [filter] nests (1: a plain test), counted without recursion; stops counting past [MAX_FILTER_DEPTH]. */
        fun depth(filter: com.unboundid.ldap.sdk.Filter): Int {
            var level = listOf(filter)
            var depth = 0
            while (level.isNotEmpty()) {
                depth++
                if (depth > MAX_FILTER_DEPTH) return depth
                val next = ArrayList<com.unboundid.ldap.sdk.Filter>()
                for (f in level) {
                    when (f.filterType) {
                        com.unboundid.ldap.sdk.Filter.FILTER_TYPE_AND, com.unboundid.ldap.sdk.Filter.FILTER_TYPE_OR -> next.addAll(f.components)
                        com.unboundid.ldap.sdk.Filter.FILTER_TYPE_NOT -> f.notComponent?.let { next.add(it) }
                    }
                }
                level = next
            }
            return depth
        }
        /** Open connections per client address (IPv6: per /64); programs on this computer may hold more. */
        const val PER_ADDRESS = 16
        const val PER_LOOPBACK = 64
        /** A connection must bind within this time; a bound one is closed when idle this long. */
        const val BIND_SECONDS = 10L
        const val IDLE_MINUTES = 10L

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

        /** A line of postalAddress (RFC 4517 §3.3.28): a backslash and $ escaped as \5C and \24; the lines are joined with $. */
        fun escapePostal(line: String) = line.replace("\\", "\\5C").replace("$", "\\24")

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
                val lines = listOf(s(a, "s"), join(s(a, "pc"), s(a, "c")), s(a, "co")).filter { it.isNotEmpty() }.map { escapePostal(it) }
                if (lines.isNotEmpty()) e.addAttribute("postalAddress", lines.joinToString("$"))
            }
            if (s(c, "nk").isNotEmpty()) e.addAttribute("description", s(c, "nk"))
            val w = c.optJSONArray("w")?.optJSONObject(0)
            if (s(w, "u").isNotEmpty()) e.addAttribute("labeledURI", s(w, "u"))
            return e
        }
    }
}
