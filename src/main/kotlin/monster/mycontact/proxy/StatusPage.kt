package monster.mycontact.proxy

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The status page (http://127.0.0.1:<port>/, user [State.ADMIN_USER] with the admin password): set the proxy key,
 * choose the address books, the CardDAV and LDAP addresses with the local password for the programs, the last sync,
 * the copy's age and errors. Plain HTML, no scripts. Messages after a form are kept here and named in the address by
 * a random id (never text from the address: another site could put anything there).
 */
class StatusPage(private val proxy: Proxy, private val ldapPort: () -> Int?, private val net: Network? = null) {
    private val lan = net?.let { LanPage(it) }
    private val flashes = Flashes()

    /** Keeps [message] for the page after the redirect; returns its id. */
    fun flash(message: String): String = flashes.keep(message)

    /** The message of [id] (once), or null. */
    fun takeFlash(id: String?): String? = id?.let { flashes.take(it) }

    @Volatile var httpPort: Int = 0

    private fun h(s: String?) = CardDav.x(s ?: "")

    private fun time(ms: Long): String = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

    fun render(csrf: String, message: String?, shown: String? = null): CardDav.Response {
        val st = proxy.status()
        val v = proxy.view()
        val all = v.snapshot?.collections ?: emptyList()
        val chosen = v.chosen
        val base = "http://127.0.0.1:$httpPort"
        val out = StringBuilder()
        fun form(action: String, inner: String, button: String, cls: String = "") =
            "<form method=\"post\" action=\"$action\" class=\"$cls\"><input type=\"hidden\" name=\"csrf\" value=\"${h(csrf)}\">$inner<button>${h(button)}</button></form>"
        out.append("<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\">")
        out.append("<title>monster-proxy</title><style>")
        out.append("body{font:15px/1.45 system-ui,sans-serif;max-width:46rem;margin:2rem auto;padding:0 1rem;color:#222}h1{font-size:1.4rem}")
        out.append("h2{font-size:1.1rem;margin-top:2rem}code,.mono{font-family:ui-monospace,monospace;background:#f3f3f3;padding:.1rem .3rem;border-radius:3px}")
        out.append(".err{background:#fde8e8;border-left:4px solid #c62828;padding:.5rem .8rem}.ok{background:#e8f5e9;border-left:4px solid #2e7d32;padding:.5rem .8rem}")
        out.append("table{border-collapse:collapse}td{padding:.2rem .8rem .2rem 0;vertical-align:top}form{margin:.6rem 0}button{margin-top:.4rem}")
        out.append("input[type=password],input[type=text]{width:100%;box-sizing:border-box;font-family:ui-monospace,monospace}.inline{display:inline-block;margin-right:.6rem}")
        out.append("</style></head><body><h1>monster-proxy ${h(Main.VERSION)}</h1>")
        out.append("<p>Your contacts of mycontact.monster, opened on this computer and served to your programs over CardDAV and LDAP. ")
        out.append(if (proxy.company == null && proxy.scope == Account.OWN) "Your own contacts can be changed over CardDAV by the passwords you allow below; " +
            "everything else is read-only.</p>" else "Read-only: change contacts in the app or on the web.</p>")
        if (message != null) out.append("<p class=\"ok\">${h(message)}</p>")
        if (st.error != null) out.append("<p class=\"err\">${h(st.error)}</p>")
        if (proxy.company == null) {
            st.notice?.let { out.append("<p class=\"err\">${h(it)}</p>") }
            ageWarning(st.at, st.expires, "sync")?.let { out.append("<p class=\"err\">${h(it)}</p>") }
        }

        // company mode (CompanyPage) shows its own state and key in place of the private mode's
        val company = proxy.company
        val privateStart = out.length
        out.append("<h2>State</h2><table>")
        out.append("<tr><td>Server</td><td><code>${h(proxy.serverUrl)}</code></td></tr>")
        out.append("<tr><td>Proxy key</td><td>${if (st.keyId != null) "<code>mcp_${h(st.keyId)}…</code>" + scopeText(proxy.scope) else "none yet"}</td></tr>")
        out.append("<tr><td>Contacts</td><td>${if (st.at != null && v.snapshot != null) "as of ${h(time(st.at))} (${h(age(st.at))} old), ${v.snapshot.cards.size} cards" else "none"}" +
            "${if (st.syncing) " (syncing now)" else ""}</td></tr>")
        out.append("<tr><td>Live updates</td><td>${if (st.live) "connected" else "not connected (syncs every 5 minutes)"}</td></tr>")
        v.snapshot?.problems?.takeIf { it.isNotEmpty() }?.let { p -> out.append("<tr><td>Not readable now</td><td>${p.joinToString("<br>") { h(it) }}</td></tr>") }
        out.append("</table>")
        if (st.keyId != null) out.append(form("/sync", "", "Sync now", "inline"))

        out.append("<h2>${if (st.keyId == null) "Set up: paste your proxy key" else "Replace the proxy key"}</h2>")
        out.append("<p>Make one in the app or on the web: Settings → Local proxies → New proxy key. It reads; one made with \"may change own contacts\" " +
            "also creates, changes and deletes your own contacts (never received contacts, your profile, sharing or phonebooks). ")
        out.append("It is kept in the state folder, readable by your user only.</p>")
        out.append(form("/key", "<input type=\"password\" name=\"key\" placeholder=\"mcp_…\" autocomplete=\"off\" required>", "Use this key"))
        if (st.keyId == null) out.append("<p>A company: paste a company API key (<code>mcm_…</code>, company portal → API keys) for company mode.</p>")
        if (company != null) {
            out.setLength(privateStart)
            out.append(CompanyPage.section(company, csrf))
        }

        if (all.isNotEmpty()) {
            out.append("<h2>Address books</h2><p>Each address book is its own CardDAV collection and LDAP subtree.</p>")
            val boxes = StringBuilder()
            for (b in all) {
                val on = chosen == null || b.id in chosen
                boxes.append("<label><input type=\"checkbox\" name=\"b\" value=\"${h(b.id)}\"${if (on) " checked" else ""}> ${h(b.name)}")
                boxes.append(if (b.kind == "phonebook") " <small>(shared phonebook)</small>" else "").append("</label><br>")
            }
            boxes.append("<label><input type=\"checkbox\" name=\"all\" value=\"1\"${if (chosen == null) " checked" else ""}> all, also those added later</label><br>")
            out.append(form("/books", boxes.toString(), "Save"))
        }

        out.append("<h2>For your programs</h2><p>The local password reads contacts (CardDAV, LDAP, desk phones on this computer) and, if you switch it on below, ")
        out.append("changes your own contacts over CardDAV; ")
        out.append("it does not open this page, which takes the user <code>${State.ADMIN_USER}</code> and the admin password ")
        out.append("(<code>monster-proxy page</code> prints it).</p><table>")
        out.append("<tr><td>User</td><td><code>${State.USER}</code></td></tr>")
        out.append("<tr><td>Password</td><td><code>${h(proxy.state.localPassword())}</code></td></tr>")
        out.append("<tr><td>CardDAV</td><td><code>$base/dav/</code> (or <code>$base/</code>, found through /.well-known/carddav)</td></tr>")
        for (b in v.books) out.append("<tr><td></td><td>${h(b.name)}: <code>${h("$base${CardDav.HOME}${b.id}/")}</code></td></tr>")
        val lp = ldapPort()
        if (lp != null) {
            out.append("<tr><td>LDAP</td><td><code>ldap://127.0.0.1:$lp</code>, base <code>${Ldap.CONTACTS}</code>, bind DN anything (e.g. <code>cn=${State.USER}</code>)</td></tr>")
            for (b in v.books) out.append("<tr><td></td><td>${h(b.name)}: <code>${h(Ldap.bookDn(b))}</code></td></tr>")
        } else out.append("<tr><td>LDAP</td><td>off</td></tr>")
        out.append("<tr><td>Desk phones</td><td>${Phones.KINDS.joinToString(", ") { "<code>$base${Phones.PREFIX}$it.xml</code>" }}</td></tr>")
        lan?.let { out.append(it.programs()) }
        out.append("</table>")
        out.append(form("/password", "", "Make a new local password", "inline"))
        if (company == null) out.append(writeSwitch(csrf, "local", "the local password", proxy.state.localWrite(), proxy.scope))

        lan?.let { out.append(it.render(csrf, shown, writes = company == null, scope = proxy.scope)) }

        if (st.keyId != null) {
            out.append("<h2>Remove</h2><p>Forgets the proxy key and deletes the local copy of your contacts, the learnt keys, the chosen address books and the local password from this computer.</p>")
            out.append(form("/forget", "", "Forget the key and the copy"))
        }
        out.append("<p><small>State folder: <code>${h(proxy.state.dir.absolutePath)}</code></small></p></body></html>")
        return CardDav.Response(200, out.toString(), "text/html; charset=utf-8")
    }

    /** A form's action; returns the message to show. */
    fun act(path: String, form: Map<String, List<String>>): String = when (path) {
        WRITE -> {
            val on = form["on"]?.firstOrNull() == "1"
            val target = form["target"]?.firstOrNull().orEmpty()
            when {
                proxy.company != null -> "Company mode never writes."
                target == "local" -> {
                    proxy.state.setLocalWrite(on)
                    if (on) "The local password may now change your own contacts." else "The local password only reads now."
                }
                (net?.devices ?: Devices(proxy.state.dir)).setWrite(target, on) -> if (on) "The device may now change your own contacts." else "The device only reads now."
                else -> "No such device."
            }
        }
        "/key" -> try {
            proxy.setKey(form["key"]?.firstOrNull().orEmpty())
            "The key works. Syncing now."
        } catch (e: Exception) {
            "Not taken: ${e.message}"
        }
        "/books" -> {
            if (form["all"]?.contains("1") == true) proxy.state.chooseBooks(null)
            else proxy.state.chooseBooks(form["b"].orEmpty().filter { AddressBook.ID.matches(it) }.toSet())
            "Saved."
        }
        "/sync" -> {
            proxy.syncSoon(0)
            "Syncing now."
        }
        "/password" -> {
            proxy.state.newLocalPassword()
            "A new local password; give it to your programs."
        }
        "/forget" -> {
            proxy.forget()
            "The key and the local copy are gone."
        }
        in LanPage.ACTIONS -> lan?.act(path, form) ?: "LAN mode is not available here"
        in CompanyPage.ACTIONS -> proxy.company?.let { CompanyPage.act(it, form) } ?: "Not in company mode"
        else -> "?"
    }

    /** "Add a device": the query that shows its password once (or a message). */
    fun addDevice(form: Map<String, List<String>>): String = lan?.addDevice(form) { flash(it) } ?: ("m=" + flash("LAN mode is not available here"))

    companion object {
        private const val DAY = 86_400_000L

        /** "5 minutes", "3 hours", "2 days". */
        fun age(at: Long, now: Long = System.currentTimeMillis()): String {
            val d = (now - at).coerceAtLeast(0)
            return when {
                d < 3_600_000L -> "${d / 60_000L} minutes"
                d < 2 * DAY -> "${d / 3_600_000L} hours"
                else -> "${d / DAY} days"
            }
        }

        /** A warning once the copy is a day old: when it will be deleted unless a [what] (sync, pull) works before. */
        fun ageWarning(at: Long?, expires: Long?, what: String, now: Long = System.currentTimeMillis()): String? {
            if (at == null || expires == null || now - at < DAY) return null
            return "No $what has worked for ${age(at, now)}: the local copy is served as of ${Proxy.day(at)} and deleted on ${Proxy.day(expires)} " +
                "(then nothing is served) unless a $what works before."
        }

        const val ADD_DEVICE = "/device"
        /** The write switch of a password (target: "local" or a device's id; on: 1 or 0). */
        const val WRITE = "/write"
        val ACTIONS = setOf("/key", "/books", "/sync", "/password", "/forget", ADD_DEVICE, WRITE) + LanPage.ACTIONS + CompanyPage.ACTIONS

        /** What the key may, after its id on the page. */
        fun scopeText(scope: String?) = when (scope) {
            Account.OWN -> " — may change own contacts"
            Account.READ -> " — read only"
            else -> ""
        }

        /**
         * The write switch of one password ([target]: "local" or a device id) as a small form: its state and a button
         * to turn it over. With a read-only key it says that the switch has no effect.
         */
        fun writeSwitch(csrf: String, target: String, who: String, on: Boolean, scope: String?): String {
            val h = { v: String -> CardDav.x(v) }
            val state = if (on) "<b>on</b>: ${h(who)} may create, change and delete your own contacts over CardDAV" else "off: ${h(who)} only reads"
            val note = if (on && scope != Account.OWN) " <small>(the proxy key only reads, so nothing can be changed)</small>" else ""
            return "<form method=\"post\" action=\"$WRITE\" class=\"inline\"><input type=\"hidden\" name=\"csrf\" value=\"${h(csrf)}\">" +
                "<input type=\"hidden\" name=\"target\" value=\"${h(target)}\"><input type=\"hidden\" name=\"on\" value=\"${if (on) "0" else "1"}\">" +
                "Writing: $state$note <button>${if (on) "Switch writing off" else "Allow writing"}</button></form>"
        }
    }
}

/** Messages for the page after a form: kept for 10 minutes under a random id, shown once. */
class Flashes {
    private class Entry(val text: String, val at: Long)
    private val map = java.util.concurrent.ConcurrentHashMap<String, Entry>()
    private val random = java.security.SecureRandom()

    fun keep(text: String): String {
        val now = System.currentTimeMillis()
        map.entries.removeIf { now - it.value.at > 600_000L }
        if (map.size > 1000) map.clear()
        val id = ByteArray(12).also { random.nextBytes(it) }.let { java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        map[id] = Entry(text.take(500), now)
        return id
    }

    fun take(id: String): String? = map.remove(id)?.takeIf { System.currentTimeMillis() - it.at <= 600_000L }?.text
}
