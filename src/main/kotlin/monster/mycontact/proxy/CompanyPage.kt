package monster.mycontact.proxy

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The status page's section for company mode (StatusPage shows it in place of the private mode's key and state): the
 * company, the key, the last pull and the customers, the bridge's address and token, the webhook, the switches.
 * Its forms post to the status page's actions (/key, /sync) and to /company (the switches).
 */
object CompanyPage {
    val ACTIONS = setOf("/company")

    private fun h(s: String?) = CardDav.x(s ?: "")

    private fun time(ms: Long): String = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(ms))

    private fun form(csrf: String, action: String, inner: String, button: String, cls: String = "") =
        "<form method=\"post\" action=\"$action\" class=\"$cls\"><input type=\"hidden\" name=\"csrf\" value=\"${h(csrf)}\">$inner<button>${h(button)}</button></form>"

    fun section(c: CompanyMode, csrf: String): String {
        val st = c.status()
        val s = st.settings
        val out = StringBuilder()
        out.append("<h2>Company mode</h2><p>The customers who answered your data requests, pulled with your company API key and opened on this computer. ")
        out.append("The same JSON endpoints as the Docker bridge of monster-business, and (if switched on) an address book of your customers over CardDAV and LDAP.</p>")
        st.bridgeError?.let { out.append("<p class=\"err\">${h(it)}</p>") }
        st.notice?.let { out.append("<p class=\"err\">${h(it)}</p>") }
        StatusPage.ageWarning(st.pulled, st.expires, "pull")?.let { out.append("<p class=\"err\">${h(it)}</p>") }
        out.append("<table>")
        out.append("<tr><td>Server</td><td><code>${h(c.serverUrl)}</code></td></tr>")
        out.append("<tr><td>Company</td><td>${if (st.name != null) h(st.name) else "not known yet"}${if (st.registered == false) " (not registered)" else ""}</td></tr>")
        out.append("<tr><td>API key</td><td>${if (st.keyId != null) "<code>mcm_${h(st.keyId)}…</code>" + (if (st.error == null) " works" else " (see the error above)") else "none"}</td></tr>")
        out.append("<tr><td>Customers</td><td>${if (st.pulled != null) "${st.customers}, as of ${h(time(st.pulled))} (${h(StatusPage.age(st.pulled))} old)" else "not pulled yet"}${if (st.pulling) " (pulling now)" else ""}</td></tr>")
        out.append("<tr><td>Pulls</td><td>at start, every ${c.minutes()} minutes${if (st.minutesFixed) " (set on the command line)" else ""}, " +
            "on the webhook and with POST /pull</td></tr>")
        c.view().snapshot?.problems?.takeIf { it.isNotEmpty() }?.let { p -> out.append("<tr><td>Not readable now</td><td>${p.joinToString("<br>") { h(it) }}</td></tr>") }
        out.append("</table>")
        out.append(form(csrf, "/sync", "", "Pull now", "inline"))

        out.append("<h2>Bridge endpoints</h2>")
        if (st.bridge != null) {
            out.append("<p>As the Docker bridge (README of monster-business): <code>POST /pull</code>, <code>GET /customers</code>, ")
            out.append("<code>/removed?after=n</code>, <code>/withdrawn?after=n</code>, <code>/usage</code>, <code>/health</code>, with ")
            out.append("<code>Authorization: Bearer &lt;token&gt;</code>. The logs of removals and withdrawn values are kept in the state folder.</p><table>")
            out.append("<tr><td>Address</td><td><code>${h(st.bridge)}/</code></td></tr>")
            out.append("<tr><td>Token</td><td><code>${h(c.bridgeToken())}</code></td></tr>")
            out.append("<tr><td>Webhook</td><td><code>${h(st.bridge)}/webhook</code> (forward the portal's webhook here; ${if (st.webhook) "secret set" else "no secret set yet: the webhook is refused"})</td></tr>")
            out.append("</table>")
        } else out.append("<p>Off (--bridge-port 0).</p>")

        out.append("<h2>Settings</h2>")
        val inner = StringBuilder()
        inner.append("<label><input type=\"checkbox\" name=\"carddav\" value=\"1\"${if (s.carddav) " checked" else ""}> Customers over CardDAV and LDAP ")
        inner.append("(only the fields each customer gave; a customer who stops sharing, or a withdrawn value, is gone with the next pull)</label><br>")
        inner.append("<label><input type=\"checkbox\" name=\"perRequest\" value=\"1\"${if (s.perRequest) " checked" else ""}> also one address book per data request</label><br>")
        if (!st.minutesFixed) {
            inner.append("<label>Pull every <input type=\"number\" name=\"minutes\" min=\"${CompanyMode.MIN_MINUTES}\" max=\"${CompanyMode.MAX_MINUTES}\" value=\"${s.minutes}\" style=\"width:6rem\"> minutes ")
            inner.append("(${CompanyMode.MIN_MINUTES} to ${CompanyMode.MAX_MINUTES}; the business terms ask for a pull at least every 7 days)</label><br>")
        }
        inner.append("<label>Webhook secret (as set in the company portal; empty: unchanged) <input type=\"password\" name=\"webhook\" autocomplete=\"off\"></label>")
        if (st.webhook) inner.append("<label><input type=\"checkbox\" name=\"nowebhook\" value=\"1\"> remove the webhook secret</label><br>")
        out.append(form(csrf, "/company", inner.toString(), "Save"))

        out.append("<h2>Replace the API key</h2><p>Make one in the company portal (API keys). It is kept in the state folder, readable by your user only.</p>")
        out.append(form(csrf, "/key", "<input type=\"password\" name=\"key\" placeholder=\"mcm_…\" autocomplete=\"off\" required>", "Use this key"))
        return out.toString()
    }

    /** /company: the switches; returns the message to show. */
    fun act(c: CompanyMode, form: Map<String, List<String>>): String {
        val before = c.settings()
        val minutes = form["minutes"]?.firstOrNull()?.trim()?.toIntOrNull()?.let { CompanyMode.clampMinutes(it) } ?: before.minutes
        c.saveSettings(CompanyMode.Settings(form["carddav"]?.contains("1") == true, form["perRequest"]?.contains("1") == true, minutes))
        when {
            form["nowebhook"]?.contains("1") == true -> c.saveWebhookSecret(null)
            !form["webhook"]?.firstOrNull().isNullOrBlank() -> c.saveWebhookSecret(form["webhook"]!!.first())
        }
        return "Saved. Pulling now."
    }
}
