package monster.mycontact.proxy

import java.io.File

/**
 * The command line's LAN part (for headless machines: the status page is on 127.0.0.1 only):
 *
 * ```
 * serve --lan [--lan-plain] [--https-port 8443] [--ldaps-port 6360 (0: off)] [--lan-address 0.0.0.0]
 *       [--tls-chain fullchain.pem --tls-key privkey.pem]
 * devices                      lists the device passwords' devices
 * device-add <name>            adds a device, prints its password once
 * device-revoke <id>           revokes one (works on a running proxy)
 * ```
 *
 * Environment: MONSTER_PROXY_LAN=1, MONSTER_PROXY_LAN_PLAIN=1, MONSTER_PROXY_HTTPS_PORT, MONSTER_PROXY_LDAPS_PORT,
 * MONSTER_PROXY_LAN_ADDRESS, MONSTER_PROXY_TLS_CHAIN, MONSTER_PROXY_TLS_KEY. What is given is stored (lan.json,
 * tls.json), as if set on the status page.
 */
object LanCli {
    class Options(val lan: Boolean, val plain: Boolean, val httpsPort: Int?, val ldapsPort: Int?, val address: String?, val chain: String?, val key: String?)

    private fun env(name: String) = System.getenv(name)?.takeIf { it.isNotBlank() }
    private fun yes(name: String) = env(name)?.lowercase() in setOf("1", "true", "yes", "on")

    /** Takes the LAN options out of [rest]. */
    fun options(rest: MutableList<String>, option: (String) -> String?): Options = Options(
        lan = rest.remove("--lan") || yes("MONSTER_PROXY_LAN"),
        plain = rest.remove("--lan-plain") || yes("MONSTER_PROXY_LAN_PLAIN"),
        httpsPort = option("--https-port")?.toIntOrNull() ?: env("MONSTER_PROXY_HTTPS_PORT")?.toIntOrNull(),
        ldapsPort = option("--ldaps-port")?.toIntOrNull() ?: env("MONSTER_PROXY_LDAPS_PORT")?.toIntOrNull(),
        address = option("--lan-address") ?: env("MONSTER_PROXY_LAN_ADDRESS"),
        chain = option("--tls-chain") ?: env("MONSTER_PROXY_TLS_CHAIN"),
        key = option("--tls-key") ?: env("MONSTER_PROXY_TLS_KEY"),
    )

    /** Stores what the options set (before the listeners start). */
    fun apply(o: Options, dir: File) {
        var l = LanSettings.load(dir)
        if (o.lan) l = l.copy(enabled = true)
        if (o.plain) l = l.copy(plainHttp = true, plainLdap = true)
        o.httpsPort?.let { l = l.copy(httpsPort = it) }
        o.ldapsPort?.let { l = l.copy(ldapsPort = it) }
        o.address?.let { l = l.copy(address = it) }
        if (l != LanSettings.load(dir)) LanSettings.save(dir, l)
        if (o.chain != null && o.key != null) TlsSettings.save(dir, TlsSettings.load(dir).copy(mode = "files", chainFile = o.chain, keyFile = o.key))
    }

    /** The device commands; true if [rest] was one. */
    fun command(rest: List<String>, dir: File): Boolean {
        val devices by lazy { Devices(State(dir).dir) }
        when (rest.firstOrNull()) {
            "devices" -> for (d in devices.list()) println("${d.id}  ${d.label}${d.lastUsed?.let { "  (last used ${java.time.Instant.ofEpochMilli(it)})" } ?: ""}")
            "device-add" -> {
                val label = rest.drop(1).joinToString(" ")
                try {
                    val (d, pw) = devices.add(label)
                    println("Device ${d.label} (${d.id}): user ${State.USER}, password $pw  (shown once)")
                } catch (e: IllegalArgumentException) {
                    System.err.println("monster-proxy: ${e.message}")
                    kotlin.system.exitProcess(2)
                }
            }
            "device-revoke" -> {
                val ok = rest.size == 2 && devices.revoke(rest[1])
                println(if (ok) "Revoked." else "No such device.")
                if (!ok) kotlin.system.exitProcess(2)
            }
            else -> return false
        }
        return true
    }
}
