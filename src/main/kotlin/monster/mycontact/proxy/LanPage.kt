package monster.mycontact.proxy

import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * The status page's LAN part (local-proxy-draft.md §5): the LAN switch with the plain-port switches and their warning,
 * the addresses for the devices, the certificate (self-signed with its fingerprint, own files, or Let's Encrypt
 * through ACME) and the device passwords (add: shown once; revoke). Rendered into [StatusPage]; plain HTML.
 */
class LanPage(private val net: Network) {
    private fun h(s: String?) = CardDav.x(s ?: "")
    private fun time(ms: Long): String = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

    private fun form(csrf: String, action: String, inner: String, button: String, cls: String = "") =
        "<form method=\"post\" action=\"$action\" class=\"$cls\"><input type=\"hidden\" name=\"csrf\" value=\"${h(csrf)}\">$inner<button>${h(button)}</button></form>"

    private fun box(name: String, on: Boolean, label: String) = "<label><input type=\"checkbox\" name=\"$name\" value=\"1\"${if (on) " checked" else ""}> $label</label><br>"

    private fun text(name: String, value: String, placeholder: String = "", type: String = "text") =
        "<input type=\"$type\" name=\"$name\" value=\"${h(value)}\" placeholder=\"${h(placeholder)}\" autocomplete=\"off\">"

    /** The addresses LAN devices use: the configured names, else this machine's LAN addresses. */
    fun hosts(): List<String> {
        val l = net.lan
        val all = (l.names + Access.lanAddresses().map { it.hostAddress.substringBefore('%') }).distinct()
        return all.map { if (it.contains(':')) "[$it]" else it }.ifEmpty { listOf("<this computer's LAN address>") }
    }

    /** Lines for "For your programs": the LAN addresses of CardDAV, LDAP and the phone directories. */
    fun programs(): String {
        val l = net.lan
        if (!l.enabled) return ""
        val out = StringBuilder()
        val host = hosts().first()
        net.httpsBound?.let { p ->
            out.append("<tr><td>CardDAV (LAN)</td><td><code>${h("https://$host:$p/dav/")}</code>, user <code>${State.USER}</code>, a device password</td></tr>")
            out.append("<tr><td>Desk phones (LAN)</td><td>")
            for (k in Phones.KINDS) out.append("<code>${h("https://$host:$p${Phones.PREFIX}$k.xml")}</code><br>")
            out.append("</td></tr>")
        }
        net.ldapsBound?.let { p -> out.append("<tr><td>LDAPS (LAN)</td><td><code>${h("ldaps://$host:$p")}</code>, base <code>${Ldap.CONTACTS}</code>, a device password</td></tr>") }
        if (l.plainHttp) net.httpBound?.let { p ->
            out.append("<tr><td>Plain HTTP (LAN)</td><td><code>${h("http://$host:$p/dav/")}</code>, phones: <code>${h("http://$host:$p${Phones.PREFIX}yealink.xml")}</code> …</td></tr>")
        }
        if (l.plainLdap) net.ldapBound?.let { p -> out.append("<tr><td>Plain LDAP (LAN)</td><td><code>${h("ldap://$host:$p")}</code></td></tr>") }
        return out.toString()
    }

    /** [writes]: the device passwords' write switches are shown (private mode); [scope] the key's. */
    fun render(csrf: String, shown: String?, writes: Boolean = false, scope: String? = null): String {
        val l = net.lan
        val out = StringBuilder()
        out.append("<h2>LAN</h2>")
        out.append("<p>Lets desk phones and other computers in your network read the contacts, each with its own device password. ")
        out.append("This page stays reachable on this computer only.</p>")
        net.listenProblem?.let { out.append("<p class=\"err\">${h(it)}</p>") }
        val inner = StringBuilder()
        inner.append(box("lan", l.enabled, "LAN mode: HTTPS on port ${l.httpsPort} and LDAPS on port ${l.ldapsPort}"))
        inner.append(box("plainHttp", l.plainHttp, "also plain HTTP on port ${net.httpBound ?: Main.HTTP_PORT} in the LAN"))
        inner.append(box("plainLdap", l.plainLdap, "also plain LDAP on port ${net.ldapBound ?: Main.LDAP_PORT} in the LAN"))
        inner.append("<p class=\"err\"><b>Plain HTTP and LDAP:</b> only for devices that cannot do TLS (many desk phones). Then device passwords and ")
        inner.append("contacts cross your network unencrypted: anyone on it (Wi-Fi guests, a compromised device) can read them. Prefer HTTPS and LDAPS.</p>")
        inner.append("<label>More names of this computer in the LAN (comma separated; its own name and addresses always work): ")
        inner.append(text("names", l.names.joinToString(", "), "nas.fritz.box")).append("</label>")
        out.append(form(csrf, "/lan", inner.toString(), "Save LAN settings"))
        if (l.enabled) {
            out.append("<p>Reach it at ${hosts().joinToString(", ") { "<code>${h(it)}</code>" }} (HTTPS ${net.httpsBound ?: "not listening"}, LDAPS ${net.ldapsBound ?: "off"}).</p>")
        }

        // the certificate
        out.append("<h2>Certificate (HTTPS, LDAPS)</h2>")
        val c = net.certificate()
        if (c != null) {
            out.append("<table>")
            out.append("<tr><td>In use</td><td>${h(when (c.source) { "files" -> "your own files"; "acme" -> "from ACME (${net.tlsSettings.directoryUrl()})"; else -> "self-signed" })}</td></tr>")
            out.append("<tr><td>Name</td><td><code>${h(c.name)}</code>${c.dnsNames().takeIf { it.isNotEmpty() }?.let { " (" + h(it.joinToString(", ")) + ")" } ?: ""}</td></tr>")
            out.append("<tr><td>Issuer</td><td>${h(c.issuer)}</td></tr>")
            out.append("<tr><td>Valid until</td><td>${h(time(c.notAfter))}</td></tr>")
            out.append("<tr><td>SHA-256</td><td><code style=\"word-break:break-all\">${h(c.fingerprint)}</code></td></tr></table>")
            if (c.source == "self") out.append("<p>Self-signed: clients ask once whether to trust it; compare this fingerprint. The certificate is <code>${h(java.io.File(net.dir, Tls.CERT).absolutePath)}</code>.</p>")
        } else out.append("<p>Made when LAN mode is first switched on.</p>")
        net.certProblem?.let { out.append("<p class=\"err\">${h(it)}</p>") }
        val t = net.tlsSettings
        val ci = StringBuilder()
        fun radio(v: String, label: String) = "<label><input type=\"radio\" name=\"mode\" value=\"$v\"${if (t.mode == v) " checked" else ""}> $label</label><br>"
        ci.append(radio("self", "self-signed (made here)"))
        ci.append(radio("files", "my own files (PEM, e.g. from certbot or acme.sh); reloaded when they change"))
        ci.append("<label>Full chain: ").append(text("chainFile", t.chainFile, "/etc/letsencrypt/live/contacts.example.com/fullchain.pem")).append("</label>")
        ci.append("<label>Key: ").append(text("keyFile", t.keyFile, "/etc/letsencrypt/live/contacts.example.com/privkey.pem")).append("</label><br>")
        ci.append(radio("acme", "Let's Encrypt (built-in ACME client); renewed 30 days before expiry"))
        ci.append("<label>Domain (its DNS points to this computer's LAN address): ").append(text("domain", t.domain, "contacts.example.com")).append("</label>")
        ci.append("<label>Contact address (optional): ").append(text("email", t.email, "you@example.com")).append("</label>")
        ci.append("<label>ACME server: <select name=\"directory\">")
        val custom = t.directory !in listOf("letsencrypt", "staging", "")
        ci.append("<option value=\"letsencrypt\"${if (t.directory == "letsencrypt" || t.directory.isEmpty()) " selected" else ""}>Let's Encrypt</option>")
        ci.append("<option value=\"staging\"${if (t.directory == "staging") " selected" else ""}>Let's Encrypt staging (test certificates)</option>")
        ci.append("<option value=\"custom\"${if (custom) " selected" else ""}>another (URL below)</option></select></label> ")
        ci.append(text("directoryUrl", if (custom) t.directory else "", "https://acme.example/directory")).append("<br>")
        ci.append("<label><input type=\"radio\" name=\"challenge\" value=\"dns\"${if (t.challenge != "http") " checked" else ""}> DNS-01 by dynamic update (RFC 2136): ")
        ci.append("the right choice in a LAN, nothing needs to be reachable from the internet</label><br>")
        ci.append("<label>DNS server (primary of the zone, host[:port]): ").append(text("dnsServer", t.dnsServer, "ns1.example.com")).append("</label>")
        ci.append("<label>Zone (empty: the domain without its first part): ").append(text("zone", t.zone, "example.com")).append("</label>")
        ci.append("<label>TSIG key name: ").append(text("tsigName", t.tsigName, "acme-key")).append("</label>")
        ci.append("<label>TSIG algorithm: ").append(text("tsigAlgorithm", t.tsigAlgorithm, "hmac-sha256")).append("</label>")
        ci.append("<label>TSIG secret (base64; ${if (net.hasTsigSecret()) "stored, leave empty to keep it" else "not set"}): ")
            .append(text("tsigSecret", "", "", "password")).append("</label><br>")
        ci.append("<label><input type=\"radio\" name=\"challenge\" value=\"http\"${if (t.challenge == "http") " checked" else ""}> HTTP-01: only if port 80 of this domain ")
        ci.append("reaches this computer from the internet (a router forwarding); most LANs cannot do this</label><br>")
        ci.append("<label>Port the proxy answers the challenge on (80 needs rights; else forward 80 to e.g. 8088): ").append(text("httpPort", t.httpPort.toString())).append("</label>")
        out.append(form(csrf, "/tls", ci.toString(), "Save certificate settings"))
        if (t.mode == "acme") {
            if (net.acmeRunning) out.append("<p>Getting a certificate now… ${h(net.acmeProgress)}</p>")
            net.acmeError?.let { out.append("<p class=\"err\">ACME: ${h(it)} (until a certificate exists the self-signed one is used)</p>") }
            if (t.challenge == "dns" && Rfc2136.weak(t.tsigAlgorithm)) out.append("<p class=\"err\">The TSIG algorithm ${h(t.tsigAlgorithm)} is weak; " +
                "use hmac-sha256 or hmac-sha512 (a new key on the DNS server: tsig-keygen -a hmac-sha256 acme-key).</p>")
            out.append(form(csrf, "/acme", "", "Get a certificate now", "inline"))
        }
        if (t.mode == "self" || c?.source == "self") out.append(form(csrf, "/newcert", "", "Make a new self-signed certificate", "inline"))

        // devices
        out.append("<h2>Devices</h2><p>Each device in the LAN logs in with user <code>${State.USER}</code> and its own password. ")
        out.append("The local password works from this computer only.</p>")
        shown?.let { token -> net.reveal(token)?.let { (label, pw) ->
            out.append("<p class=\"ok\">The password for <b>${h(label)}</b>, shown only now: <code>${h(pw)}</code></p>")
        } }
        val list = net.devices.list()
        if (list.isNotEmpty()) {
            out.append("<table>")
            for (d in list) {
                out.append("<tr><td>${h(d.label)}</td><td><small>added ${h(time(d.created))}${d.lastUsed?.let { ", last used " + h(time(it)) } ?: ", not used yet"}</small></td><td>")
                out.append(form(csrf, "/revoke", "<input type=\"hidden\" name=\"id\" value=\"${h(d.id)}\">", "Revoke", "inline")).append("</td></tr>")
                if (writes) out.append("<tr><td></td><td colspan=\"2\">").append(StatusPage.writeSwitch(csrf, d.id, d.label, d.write, scope)).append("</td></tr>")
            }
            out.append("</table>")
        }
        out.append(form(csrf, StatusPage.ADD_DEVICE, "<label>Name of the device: " + text("label", "", "Desk phone reception") + "</label>", "Add a device"))
        return out.toString()
    }

    /** "/device": adds one; returns the query that shows its password once ("shown=<token>"), or a message's ([flash]). */
    fun addDevice(form: Map<String, List<String>>, flash: (String) -> String): String = try {
        val (d, pw) = net.devices.add(form["label"]?.firstOrNull().orEmpty())
        "shown=" + net.keepReveal(d.label, pw)
    } catch (e: IllegalArgumentException) {
        "m=" + flash("Not added: ${e.message}")
    }

    fun act(path: String, form: Map<String, List<String>>): String {
        fun on(name: String) = form[name]?.contains("1") == true
        fun v(name: String) = form[name]?.firstOrNull().orEmpty().trim()
        return when (path) {
            "/lan" -> {
                net.change(net.lan.copy(enabled = on("lan"), plainHttp = on("plainHttp"), plainLdap = on("plainLdap"), names = LanSettings.parseNames(v("names"))))
                if (on("lan")) "LAN settings saved; the listeners restart in a moment." else "LAN mode is off; this computer only."
            }
            "/revoke" -> if (net.devices.revoke(v("id"))) "The device's password no longer works." else "No such device."
            "/newcert" -> {
                net.newSelfSigned()
                "A new self-signed certificate; clients must accept the new fingerprint."
            }
            "/acme" -> {
                net.acmeNow()
                "Getting a certificate; reload this page in a minute."
            }
            "/tls" -> {
                val dirChoice = v("directory")
                val next = net.tlsSettings.copy(
                    mode = v("mode").takeIf { it in listOf("self", "files", "acme") } ?: "self",
                    chainFile = v("chainFile"), keyFile = v("keyFile"),
                    domain = v("domain").lowercase().trimEnd('.'), email = v("email"),
                    directory = if (dirChoice == "custom") v("directoryUrl") else dirChoice.takeIf { it in listOf("letsencrypt", "staging") } ?: "letsencrypt",
                    challenge = if (v("challenge") == "http") "http" else "dns",
                    dnsServer = v("dnsServer"), zone = v("zone").trimEnd('.'), tsigName = v("tsigName"),
                    tsigAlgorithm = v("tsigAlgorithm").ifEmpty { "hmac-sha256" }, httpPort = v("httpPort").toIntOrNull() ?: 80,
                )
                val secret = v("tsigSecret").takeIf { it.isNotEmpty() }
                if (secret != null && runCatching { Base64.getDecoder().decode(secret) }.isFailure) return "Not saved: the TSIG secret must be base64."
                if (next.mode == "files" && (next.chainFile.isEmpty() || next.keyFile.isEmpty())) return "Not saved: both files are needed."
                if (next.mode == "acme") next.acmeProblem(secret != null || net.hasTsigSecret())?.let { return "Not saved: missing $it." }
                net.changeTls(next, secret)
                when (next.mode) {
                    "acme" -> "Saved; getting a certificate if none is there (reload in a minute)." +
                        if (next.challenge == "dns" && Rfc2136.weak(next.tsigAlgorithm)) " Warning: ${next.tsigAlgorithm} is a weak TSIG algorithm; prefer hmac-sha256." else ""
                    "files" -> "Saved; your files are loaded (see below)."
                    else -> "Saved: the self-signed certificate."
                }
            }
            else -> "?"
        }
    }

    companion object {
        val ACTIONS = setOf("/lan", "/revoke", "/newcert", "/acme", "/tls")
    }
}

/** Device passwords to show once: kept in memory for 10 minutes under a random token, gone when shown. */
class Reveals {
    private class Entry(val label: String, val password: String, val at: Long)
    private val map = ConcurrentHashMap<String, Entry>()
    private val random = SecureRandom()

    fun keep(label: String, password: String): String {
        val now = System.currentTimeMillis()
        map.entries.removeIf { now - it.value.at > 600_000L }
        val token = ByteArray(18).also { random.nextBytes(it) }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        map[token] = Entry(label, password, now)
        return token
    }

    fun take(token: String): Pair<String, String>? = map.remove(token)?.takeIf { System.currentTimeMillis() - it.at <= 600_000L }?.let { it.label to it.password }
}
