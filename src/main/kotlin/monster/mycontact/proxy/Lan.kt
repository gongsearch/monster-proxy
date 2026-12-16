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
 * - Device passwords from elsewhere than this computer: only while LAN mode is on, and on the plain ports only while
 *   those are switched on for the LAN ([deviceAllowed]).
 * - The Host header (against DNS rebinding): 127.0.0.1, localhost, [::1]; in LAN mode also this machine's addresses
 *   and names and the names set in the LAN settings. Without LAN mode it stays that strict.
 *
 * [containerGateways]: in a container without host networking (MONSTER_PROXY_CONTAINER=1, MONSTER_PROXY_LISTEN=0.0.0.0,
 * the ports published on 127.0.0.1 only) the host's clients come from the container's default gateway; then that
 * address (only that one, read from the routing table at start) counts as this computer, and only while LAN mode is
 * off (LAN mode needs host networking or a native install).
 *
 * Who signs in with what: programs (CardDAV, LDAP, desk phones) with the user [State.USER] and the local password from
 * this computer, or a device password; the status page with the user [State.ADMIN_USER] and the admin password, from
 * this computer only. The local password never opens the status page, the admin password never reads contacts.
 */
class Access(
    val state: State,
    val devices: Devices,
    val lan: () -> LanSettings,
    val containerGateways: Set<InetAddress> = emptySet(),
    val limiter: Limiter = Limiter(),
) {
    sealed class Who {
        object Local : Who()
        object Admin : Who()
        class Device(val device: Devices.Device) : Who()
    }

    fun lanOn() = lan().enabled

    /** This computer: a loopback address, or in a container its gateway (the host). */
    fun local(remote: InetAddress?): Boolean = remote != null && (remote.isLoopbackAddress || remote in containerGateways)

    /** A client of this computer (the status page, the local password): [local], the gateway only while LAN mode is off. */
    fun trusted(remote: InetAddress?): Boolean = remote != null && (remote.isLoopbackAddress || (remote in containerGateways && !lanOn()))

    /**
     * Failed logins count per address, except from this computer: other users there must not lock the user out (the
     * passwords are random, about 115 bits: nothing to gain by guessing faster).
     */
    fun limited(remote: InetAddress?): Boolean = !local(remote)

    /** How a login arrived: over TLS (HTTPS, LDAPS) or on a plain port (HTTP, LDAP). */
    enum class Channel { TLS, PLAIN_HTTP, PLAIN_LDAP }

    /**
     * Whether a device password counts for a client at [remote] on [channel] (security review M24): from this computer
     * always; from elsewhere only while LAN mode is on, and on a plain port only while that plain port is switched on
     * for the LAN. Decided by the client's address and the settings in force, never by the Host header: a listener
     * still bound elsewhere (a non-loopback --listen) after LAN mode was switched off takes no device password.
     */
    fun deviceAllowed(remote: InetAddress?, channel: Channel): Boolean {
        if (local(remote)) return true
        val l = lan()
        if (!l.enabled) return false
        return when (channel) {
            Channel.TLS -> true
            Channel.PLAIN_HTTP -> l.plainHttp
            Channel.PLAIN_LDAP -> l.plainLdap
        }
    }

    /** The password of the local user or of a device (as the client's address and the channel allow), or null. */
    fun check(user: String?, password: String, remote: InetAddress?, channel: Channel = Channel.TLS): Who? {
        if (user != null && !Http.same(user, State.USER)) return null
        if (trusted(remote) && Http.same(password, state.localPassword())) return Who.Local
        // looked up in any case (the same work whether allowed or not), then dropped if not allowed here
        val device = devices.check(password)
        return if (device != null && deviceAllowed(remote, channel)) Who.Device(device) else null
    }

    /** The status page's login: the admin user and password, from this computer only. */
    fun checkAdmin(user: String?, password: String, remote: InetAddress?): Who? {
        if (!trusted(remote) || user == null || !Http.same(user, State.ADMIN_USER)) return null
        return if (Http.same(password, state.adminPassword())) Who.Admin else null
    }

    /** The Host header names this proxy: always 127.0.0.1/localhost/[::1]; in LAN mode also its LAN names. */
    fun hostAllowed(host: String?): Boolean {
        if (Http.localHost(host)) return true
        if (!lanOn() || host.isNullOrEmpty()) return false
        val name = hostName(host).lowercase().trimEnd('.')
        if (name in lanNames()) return true
        // an address: compared as an address (an IPv6 one may be written in many ways)
        val ip = literal(name) ?: return false
        return ip in lanIps() || lan().names.any { literal(it) == ip }
    }

    @Volatile private var namesAt = 0L
    @Volatile private var namesCache: Set<String> = emptySet()
    @Volatile private var ipsCache: Set<InetAddress> = emptySet()

    /** This machine's addresses and names (refreshed every 30 s: DHCP) and the configured names. */
    fun lanNames(): Set<String> {
        refresh()
        return namesCache + lan().names
    }

    private fun lanIps(): Set<InetAddress> {
        refresh()
        return ipsCache
    }

    private fun refresh() {
        val now = System.currentTimeMillis()
        if (now - namesAt > 30_000L) {
            namesCache = machineNames()
            ipsCache = lanAddresses().mapNotNull { literal(it.hostAddress.substringBefore('%')) }.toSet()
            namesAt = now
        }
    }

    companion object {
        /** The host of a Host header: without the port, IPv6 without brackets. */
        fun hostName(host: String): String = if (host.startsWith("[")) host.substring(1).substringBefore(']') else host.substringBefore(':')

        private val IPV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        private val IPV6 = Regex("^[0-9a-fA-F:.]+$")

        /** [name] as an IP address if it is an address literal (never a DNS lookup), else null. */
        fun literal(name: String): InetAddress? {
            val n = name.removePrefix("[").removeSuffix("]").substringBefore('%')
            if (!IPV4.matches(n) && !(n.contains(':') && IPV6.matches(n))) return null
            return runCatching { InetAddress.getByName(n) }.getOrNull()
        }

        /**
         * The container's default gateways (the host, as the container sees it), from the routing tables
         * (/proc/net/route, /proc/net/ipv6_route); empty if there are none or they cannot be read.
         */
        fun defaultGateways(route: File = File("/proc/net/route"), route6: File = File("/proc/net/ipv6_route")): Set<InetAddress> {
            val out = LinkedHashSet<InetAddress>()
            runCatching {
                for (line in route.readLines().drop(1)) {
                    val f = line.trim().split(Regex("\\s+"))
                    if (f.size < 3 || f[1] != "00000000" || f[2] == "00000000") continue
                    val v = f[2].toLong(16)
                    // little-endian, as the kernel prints it
                    out.add(InetAddress.getByAddress(byteArrayOf((v and 0xff).toByte(), (v shr 8 and 0xff).toByte(), (v shr 16 and 0xff).toByte(), (v shr 24 and 0xff).toByte())))
                }
            }
            runCatching {
                for (line in route6.readLines()) {
                    val f = line.trim().split(Regex("\\s+"))
                    if (f.size < 5 || f[0] != "0".repeat(32) || f[1] != "00" || f[4] == "0".repeat(32)) continue
                    out.add(InetAddress.getByAddress(ByteArray(16) { i -> f[4].substring(i * 2, i * 2 + 2).toInt(16).toByte() }))
                }
            }
            return out
        }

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
