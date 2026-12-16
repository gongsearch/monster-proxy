package monster.mycontact.proxy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.nio.file.Files
import java.util.Base64

/** LAN mode at the HTTP front: who reaches what with which password, the Host check in both modes, the limiter. */
class LanHttpTest {
    private val state = State(Files.createTempDirectory("monster-proxy-lan").toFile())
    private val proxy = Proxy(state, "http://127.0.0.1:1")
    private var lan = LanSettings()
    private val devices = Devices(state.dir)
    private val access = Access(state, devices, { lan })
    private val http = Http(proxy, { 3890 }, access)
    private val local = InetAddress.getByName("127.0.0.1")
    private val phone = InetAddress.getByName("192.168.1.50")
    private val other = InetAddress.getByName("192.168.1.51")
    // as in a Host header: an IPv6 address in brackets
    private val lanIp = (Access.lanAddresses().firstOrNull()?.hostAddress?.substringBefore('%') ?: "192.168.1.2").let { if (it.contains(':')) "[$it]" else it }

    private fun basic(pw: String, user: String = "monster") = "Basic " + Base64.getEncoder().encodeToString("$user:$pw".toByteArray())

    /** [secure]: over HTTPS (the LAN's port 8443); the plain port otherwise. */
    private fun req(path: String, from: InetAddress, auth: String?, host: String? = "127.0.0.1:8380", method: String = "PROPFIND", secure: Boolean = true) =
        http.route(CardDav.Request(method, path, listOfNotNull(host?.let { "Host" to it }, auth?.let { "Authorization" to it }, "Depth" to "0").toMap(), ""), null, from, secure)

    /** Security review M24: device passwords from the LAN need LAN mode, and on the plain port its plain switch; the Host header decides nothing. */
    @Test
    fun devicePasswordsFollowTheLanSwitch() {
        val (_, pw) = devices.add("Phone")
        val a = basic(pw)
        // LAN mode off (a listener may still be bound elsewhere: a non-loopback --listen, switched off later)
        assertEquals(401, req("/dav/", phone, a, "127.0.0.1:8380", secure = false).status)
        assertEquals(401, req("/dav/", phone, a, "localhost:8380", secure = false).status)
        assertEquals(401, req("/dav/", phone, a, "127.0.0.1:8443", secure = true).status)
        assertEquals(207, req("/dav/", local, a, secure = false).status)
        // LAN mode on, the plain port not switched on for the LAN: HTTPS only
        lan = LanSettings(enabled = true)
        assertEquals(207, req("/dav/", phone, a, "$lanIp:8443", secure = true).status)
        assertEquals(401, req("/dav/", phone, a, "$lanIp:8380", secure = false).status)
        assertEquals(401, req("/dav/", phone, a, "127.0.0.1:8380", secure = false).status)
        assertEquals(207, req("/dav/", local, a, secure = false).status)
        // plain HTTP switched on for the LAN
        lan = LanSettings(enabled = true, plainHttp = true)
        assertEquals(207, req("/dav/", phone, a, "$lanIp:8380", secure = false).status)
        // LDAP likewise
        assertFalse(access.deviceAllowed(phone, Access.Channel.PLAIN_LDAP))
        assertTrue(access.deviceAllowed(phone, Access.Channel.TLS))
        lan = LanSettings(enabled = true, plainLdap = true)
        assertTrue(access.deviceAllowed(phone, Access.Channel.PLAIN_LDAP))
        assertFalse(access.deviceAllowed(phone, Access.Channel.PLAIN_HTTP))
        lan = LanSettings()
        assertFalse(access.deviceAllowed(phone, Access.Channel.TLS))
        assertTrue(access.deviceAllowed(local, Access.Channel.PLAIN_LDAP))
        // failed that way, it counts for the limiter like any wrong password
        repeat(Limiter.MAX_FAILURES) { req("/dav/", other, a, "127.0.0.1:8380", secure = false) }
        assertEquals(429, req("/dav/", other, a, "127.0.0.1:8380", secure = false).status)
    }

    /** Security review M11: an oversized PUT tells nothing about the password that the limiter does not count. */
    @Test
    fun oversizedPutCountsAsLogin() {
        lan = LanSettings(enabled = true)
        val (_, pw) = devices.add("Phone")
        val path = CardDav.HOME + "own/x.vcf"
        // a wrong password: the small cap, 401 and a counted failure (not 413)
        assertTrue(http.bodyCap("PUT", path, basic("wrong"), other, true) < http.bodyCap("PUT", path, basic(pw), other, true))
        repeat(Limiter.MAX_FAILURES) { assertEquals(401, http.oversized("PUT", path, basic("guess$it"), other, true).status) }
        // blocked now: the right password is not even looked at, the cap and the answer are the same for both
        assertEquals(http.bodyCap("PUT", path, basic("wrong"), other, true), http.bodyCap("PUT", path, basic(pw), other, true))
        assertEquals(429, http.oversized("PUT", path, basic(pw), other, true).status)
        assertEquals(429, http.oversized("PUT", path, basic("wrong"), other, true).status)
        // another address: the right password and a body over the large cap is just too large; no credentials do not count
        assertEquals(413, http.oversized("PUT", path, basic(pw), phone, true).status)
        repeat(50) { assertEquals(401, http.oversized("PUT", path, null, phone, true).status) }
        assertEquals(413, http.oversized("PUT", path, basic(pw), phone, true).status)
        // other requests: too large, whoever asks
        assertEquals(413, http.oversized("PROPFIND", "/dav/", basic("wrong"), phone, true).status)
    }

    @Test
    fun hostCheckWithoutLan() {
        val a = basic(state.localPassword())
        assertEquals(207, req("/dav/", local, a).status)
        assertEquals(207, req("/dav/", local, a, "localhost:8380").status)
        assertEquals(421, req("/dav/", local, a, "$lanIp:8443").status)
        assertEquals(421, req("/dav/", local, a, "evil.example").status)
        assertEquals(421, req("/dav/", local, a, null).status)
        assertFalse(access.hostAllowed(lanIp))
    }

    @Test
    fun hostCheckWithLan() {
        lan = LanSettings(enabled = true, names = listOf("contacts.example.com"))
        val (_, pw) = devices.add("Phone")
        val a = basic(pw)
        assertEquals(207, req("/dav/", phone, a, "$lanIp:8443").status)
        assertEquals(207, req("/dav/", phone, a, "contacts.example.com:8443").status)
        assertEquals(207, req("/dav/", phone, a, "CONTACTS.example.com.").status)
        assertEquals(207, req("/dav/", phone, a, "127.0.0.1:8443").status)
        // every address of this machine, IPv6 ones in brackets as clients send them
        for (addr in Access.lanAddresses()) {
            val ip = addr.hostAddress.substringBefore('%')
            assertEquals(ip, 207, req("/dav/", phone, a, (if (ip.contains(':')) "[$ip]" else ip) + ":8443").status)
        }
        // a desk phone without Host (HTTP/1.0): only CardDAV and the directories
        assertEquals(207, req("/dav/", phone, a, null).status)
        assertEquals(200, req("/dav/phonebook/yealink.xml", phone, a, null, "GET").status)
        // still not any name: DNS rebinding stays refused
        assertEquals(421, req("/dav/", phone, a, "evil.example:8443").status)
        assertEquals(421, req("/dav/", phone, a, "contacts.example.com.evil.example").status)
        val host = runCatching { InetAddress.getLocalHost().hostName }.getOrNull()
        if (host != null && host != "localhost") assertTrue(access.hostAllowed(host.substringBefore('.') + ".local:8443"))
    }

    @Test
    fun whoGetsWhat() {
        lan = LanSettings(enabled = true)
        val (dev, pw) = devices.add("Phone")
        val localPw = basic(state.localPassword())
        val admin = basic(state.adminPassword(), State.ADMIN_USER)
        // the status page: this computer only, the admin password only, named as this computer
        assertEquals(200, req("/", local, admin, method = "GET").status)
        assertEquals(401, req("/", local, localPw, method = "GET").status)
        assertEquals(403, req("/", phone, admin, "$lanIp:8443", "GET").status)
        assertEquals(401, req("/", local, basic(pw), method = "GET").status)
        assertEquals(403, req("/", local, admin, "$lanIp:8380", "GET").status)
        assertEquals(403, req("/password", phone, admin, "$lanIp:8443", "POST").status)
        // CardDAV: the local password from this computer only; device passwords from anywhere
        assertEquals(401, req("/dav/", phone, localPw, "$lanIp:8443").status)
        assertEquals(207, req("/dav/", phone, basic(pw), "$lanIp:8443").status)
        assertEquals(207, req("/dav/", local, basic(pw)).status)
        assertEquals(401, req("/dav/", phone, basic(pw, "admin"), "$lanIp:8443").status)
        // revoked: refused
        devices.revoke(dev.id)
        assertEquals(401, req("/dav/", phone, basic(pw), "$lanIp:8443").status)
        // LAN off again: the local password from this computer as before
        lan = LanSettings()
        assertEquals(207, req("/dav/", local, localPw).status)
    }

    @Test
    fun failedLoginsPerAddress() {
        lan = LanSettings(enabled = true)
        val (_, pw) = devices.add("Phone")
        for (i in 0 until Limiter.MAX_FAILURES) assertEquals(401, req("/dav/", other, basic("guess$i"), "$lanIp:8443").status)
        // the guessing client is refused, even with the right password, for the rest of the minute
        assertEquals(429, req("/dav/", other, basic(pw), "$lanIp:8443").status)
        // the others are not
        assertEquals(207, req("/dav/", phone, basic(pw), "$lanIp:8443").status)
        assertEquals(207, req("/dav/", local, basic(state.localPassword())).status)
        // this computer is never locked out by others on it (another user guessing): no limit from loopback
        repeat(Limiter.MAX_FAILURES + 5) { assertEquals(401, req("/dav/", local, basic("guess$it")).status) }
        assertEquals(207, req("/dav/", local, basic(state.localPassword())).status)
        // requests without credentials (clients ask once without) do not count
        repeat(50) { assertEquals(401, req("/dav/", phone, null, "$lanIp:8443").status) }
        assertEquals(207, req("/dav/", phone, basic(pw), "$lanIp:8443").status)
    }

    @Test
    fun containerGatewayOnly() {
        val gw = InetAddress.getByName("172.17.0.1")
        val a = Access(state, devices, { lan }, setOf(gw))
        assertTrue(a.trusted(gw))
        assertFalse(a.trusted(InetAddress.getByName("172.17.0.5")))
        assertFalse(a.trusted(phone))
        assertFalse(a.limited(gw))
        lan = LanSettings(enabled = true)
        assertFalse("LAN mode: the gateway is the LAN's router", a.trusted(gw))
        lan = LanSettings()
        // the routing table: the default route's gateway, little-endian hex
        val dir = Files.createTempDirectory("route").toFile()
        val route = java.io.File(dir, "route").apply {
            writeText("Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask\t\tMTU\tWindow\tIRTT\n" +
                "eth0\t00000000\t010011AC\t0003\t0\t0\t0\t00000000\t0\t0\t0\n" +
                "eth0\t000011AC\t00000000\t0001\t0\t0\t0\t0000FFFF\t0\t0\t0\n")
        }
        assertEquals(setOf(gw), Access.defaultGateways(route, java.io.File(dir, "none")))
        assertFalse(Main.loopback("0.0.0.0"))
        assertTrue(Main.loopback("127.0.0.1") && Main.loopback("::1") && Main.loopback("localhost"))
    }

    @Test
    fun ipv6HostAsAddress() {
        val v6 = Access.lanAddresses().firstOrNull { it is java.net.Inet6Address } ?: return
        lan = LanSettings(enabled = true)
        // the same address written in full: compared as an address
        val full = (v6 as java.net.Inet6Address).address.toList().chunked(2).joinToString(":") { "%02x%02x".format(it[0], it[1]) }
        assertTrue(access.hostAllowed("[$full]:8443"))
        assertFalse(access.hostAllowed("[2001:db8::dead]:8443"))
    }

    @Test
    fun limiter() {
        var now = 0L
        val l = Limiter(3) { now }
        val a = InetAddress.getByName("10.0.0.1")
        val v6a = InetAddress.getByName("2001:db8::1")
        val v6b = InetAddress.getByName("2001:db8::2")
        val v6c = InetAddress.getByName("2001:db8:0:1::1")
        repeat(3) { l.failed(a) }
        assertTrue(l.blocked(a))
        assertFalse(l.blocked(InetAddress.getByName("10.0.0.2")))
        repeat(3) { l.failed(v6a) }
        assertTrue(l.blocked(v6b)) // the same /64
        assertFalse(l.blocked(v6c))
        now = 60_000L
        assertFalse(l.blocked(a))
    }

    @Test
    fun devicesOnThePage() {
        val localPw = basic(state.adminPassword(), State.ADMIN_USER)
        fun post(path: String, body: String) = http.route(CardDav.Request("POST", path, mapOf("Host" to "127.0.0.1:8380", "Authorization" to localPw), "csrf=${http.csrf}&$body"), null, local)
        // without a Network the page has no LAN part; Http still refuses forms without the token
        assertEquals(403, http.route(CardDav.Request("POST", "/device", mapOf("Host" to "127.0.0.1:8380", "Authorization" to localPw), "label=x"), null, local).status)
        assertEquals(303, post("/device", "label=Phone").status)
    }
}
