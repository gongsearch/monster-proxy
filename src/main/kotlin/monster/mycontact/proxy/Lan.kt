package monster.mycontact.proxy

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

/**
 * The LAN settings (local-proxy-draft.md §5), kept in `lan.json` in the state folder:
 *
 * - [enabled]: HTTPS ([httpsPort], default 8443) and LDAPS ([ldapsPort], default 6360) on [address] (default all
 *   addresses), with a self-signed certificate ([Tls]); LAN clients log in with a device password ([Devices]);
 * - [plainHttp] / [plainLdap]: the plain ports (8380 / 3890) listen on the LAN too, for desk phones that cannot do
 *   TLS (passwords and contacts then cross the network readable by anyone on it);
 * - [names]: more host names the LAN clients use for this machine (the Host header check), besides its own name and
 *   addresses.
 */
data class LanSettings(
    val enabled: Boolean = false,
    val plainHttp: Boolean = false,
    val plainLdap: Boolean = false,
    val httpsPort: Int = HTTPS_PORT,
    val ldapsPort: Int = LDAPS_PORT,
    val address: String = "0.0.0.0",
    val names: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().put("enabled", enabled).put("plainHttp", plainHttp).put("plainLdap", plainLdap)
        .put("httpsPort", httpsPort).put("ldapsPort", ldapsPort).put("address", address).put("names", JSONArray(names))

    companion object {
        const val FILE = "lan.json"
        const val HTTPS_PORT = 8443
        const val LDAPS_PORT = 6360
        private val NAME = Regex("^[A-Za-z0-9.-]{1,253}$")

        fun fromJson(o: JSONObject) = LanSettings(
            o.optBoolean("enabled"), o.optBoolean("plainHttp"), o.optBoolean("plainLdap"),
            o.optInt("httpsPort", HTTPS_PORT), o.optInt("ldapsPort", LDAPS_PORT), o.optString("address", "0.0.0.0").ifEmpty { "0.0.0.0" },
            o.optJSONArray("names")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { NAME.matches(it) } } ?: emptyList(),
        )

        fun load(dir: File): LanSettings = State.readText(File(dir, FILE))?.let { runCatching { fromJson(JSONObject(it)) }.getOrNull() } ?: LanSettings()

        fun save(dir: File, s: LanSettings) = State.writePrivate(File(dir, FILE), s.toJson().toString(2).toByteArray(Charsets.UTF_8))

        /** Host names as typed on the status page (comma or space separated), checked. */
        fun parseNames(text: String): List<String> = text.split(',', ' ', '\n').map { it.trim().lowercase().trimEnd('.') }.filter { it.isNotEmpty() && NAME.matches(it) }.distinct().take(20)
    }
}

/**
 * Failed logins per client address and minute (HTTP and LDAP together): a client that keeps guessing is refused for
 * the rest of the minute, the others are not. IPv6 clients count per /64 (one machine has many addresses there).
 */
class Limiter(private val max: Int = MAX_FAILURES, private val clock: () -> Long = System::currentTimeMillis) {
    private val counts = ConcurrentHashMap<String, Int>()
    @Volatile private var window = 0L

    private fun roll() {
        val minute = clock() / 60_000
        if (minute != window) {
            synchronized(this) {
                if (minute != window) {
                    window = minute
                    counts.clear()
                }
            }
        }
    }

    fun blocked(address: InetAddress?): Boolean {
        roll()
        return (counts[key(address)] ?: 0) >= max
    }

    fun failed(address: InetAddress?) {
        roll()
        counts.merge(key(address), 1, Int::plus)
    }

    companion object {
        const val MAX_FAILURES = 20

        fun key(a: InetAddress?): String = when {
            a == null -> "?"
            a is Inet6Address && !a.isLoopbackAddress -> a.address.copyOf(8).joinToString(":") { "%02x".format(it) } + "::/64"
            else -> a.hostAddress
        }
    }
}

/**
 * Who may do what, per request (local-proxy-draft.md §5):
 *
 * - The status page and the local password: only from this computer (a loopback address), never from the LAN.
 * - Device passwords: from anywhere the proxy listens (in LAN mode also the LAN).
 * - The Host header (against DNS rebinding): 127.0.0.1, localhost, [::1]; in LAN mode also this machine's addresses
 *   and names and the names set in the LAN settings. Without LAN mode it stays that strict.
 *
 * [containerTrust]: in a container without host networking (MONSTER_PROXY_LISTEN=0.0.0.0, published on 127.0.0.1)
 * every client comes from the container's gateway; then all of them count as this computer, but only while LAN mode
 * is off (LAN mode needs host networking or a native install).
 */
class Access(
    val state: State,
    val devices: Devices,
    val lan: () -> LanSettings,
    private val containerTrust: Boolean = false,
    val limiter: Limiter = Limiter(),
) {
    sealed class Who {
        object Local : Who()
        class Device(val device: Devices.Device) : Who()
    }

    fun lanOn() = lan().enabled

    /** A client of this computer (the status page, the local password). */
    fun trusted(remote: InetAddress?): Boolean = remote != null && (remote.isLoopbackAddress || (containerTrust && !lanOn()))

    /** The password of the local user or of a device (as the client's address allows), or null. */
    fun check(user: String?, password: String, remote: InetAddress?): Who? {
        if (user != null && !Http.same(user, State.USER)) return null
        if (trusted(remote) && Http.same(password, state.localPassword())) return Who.Local
        return devices.check(password)?.let { Who.Device(it) }
    }

    /** The Host header names this proxy: always 127.0.0.1/localhost/[::1]; in LAN mode also its LAN names. */
    fun hostAllowed(host: String?): Boolean {
        if (Http.localHost(host)) return true
        if (!lanOn() || host.isNullOrEmpty()) return false
        val name = hostName(host).lowercase().trimEnd('.')
        return name in lanNames()
    }

    @Volatile private var namesAt = 0L
    @Volatile private var namesCache: Set<String> = emptySet()

    /** This machine's addresses and names (refreshed every 30 s: DHCP) and the configured names. */
    fun lanNames(): Set<String> {
        val now = System.currentTimeMillis()
        if (now - namesAt > 30_000L) {
            namesCache = machineNames()
            namesAt = now
        }
        return namesCache + lan().names
    }

    companion object {
        /** The host of a Host header: without the port, IPv6 without brackets. */
        fun hostName(host: String): String = if (host.startsWith("[")) host.substring(1).substringBefore(']') else host.substringBefore(':')

        fun lanAddresses(): List<InetAddress> = try {
            NetworkInterface.networkInterfaces().filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
                .flatMap { it.inetAddresses() }.toList().filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isMulticastAddress }
                .sortedBy { if (it is java.net.Inet4Address) 0 else 1 } // IPv4 first: what desk phones and most LANs use
        } catch (_: Exception) {
            emptyList()
        }

        fun machineNames(): Set<String> {
            val out = LinkedHashSet<String>()
            for (a in lanAddresses()) out.add(a.hostAddress.substringBefore('%').lowercase())
            val host = runCatching { InetAddress.getLocalHost().hostName }.getOrNull()?.lowercase()
            if (!host.isNullOrEmpty() && host != "localhost") {
                out.add(host)
                val short = host.substringBefore('.')
                out.add(short)
                out.add("$short.local")
                out.add("$short.lan")
                out.add("$short.fritz.box")
                out.add("$short.home.arpa")
            }
            return out
        }
    }
}
