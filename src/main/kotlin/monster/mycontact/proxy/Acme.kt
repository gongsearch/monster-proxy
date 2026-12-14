package monster.mycontact.proxy

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.shredzone.acme4j.AccountBuilder
import org.shredzone.acme4j.Session
import org.shredzone.acme4j.Status
import org.shredzone.acme4j.challenge.Dns01Challenge
import org.shredzone.acme4j.challenge.Http01Challenge
import org.shredzone.acme4j.util.KeyPairUtils
import org.xbill.DNS.DClass
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Rcode
import org.xbill.DNS.SimpleResolver
import org.xbill.DNS.TSIG
import org.xbill.DNS.TXTRecord
import org.xbill.DNS.Type
import org.xbill.DNS.Update
import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.net.InetSocketAddress
import java.security.KeyPair
import java.time.Duration

/**
 * Where the LAN certificate comes from (`tls.json` in the state folder; the TSIG secret is kept apart, through the
 * [SecretStore], 0600):
 *
 * - [mode] `self` (default): the self-signed one ([Tls.make]);
 * - `files`: [chainFile] and [keyFile], PEM, kept by the user's own tools (certbot, acme.sh), reloaded when they
 *   change;
 * - `acme`: the built-in ACME client for [domain] (Let's Encrypt, its staging, or [directory] as a URL), proved by
 *   DNS-01 through an RFC 2136 update to [dnsServer] with a TSIG key ([tsigName], [tsigAlgorithm]), or by HTTP-01 on
 *   [httpPort] (only if that port is reachable from the internet, normally 80 forwarded by the router).
 */
data class TlsSettings(
    val mode: String = "self",
    val chainFile: String = "",
    val keyFile: String = "",
    val domain: String = "",
    val email: String = "",
    val directory: String = "letsencrypt",
    val challenge: String = "dns",
    val dnsServer: String = "",
    val zone: String = "",
    val tsigName: String = "",
    val tsigAlgorithm: String = "hmac-sha256",
    val httpPort: Int = 80,
) {
    fun toJson(): JSONObject = JSONObject().put("mode", mode).put("chainFile", chainFile).put("keyFile", keyFile).put("domain", domain)
        .put("email", email).put("directory", directory).put("challenge", challenge).put("dnsServer", dnsServer).put("zone", zone)
        .put("tsigName", tsigName).put("tsigAlgorithm", tsigAlgorithm).put("httpPort", httpPort)

    /** The ACME directory: Let's Encrypt, its staging, or the URL given (https://… or acme://…). */
    fun directoryUrl(): String = when (directory) {
        "letsencrypt", "" -> "acme://letsencrypt.org"
        "staging" -> "acme://letsencrypt.org/staging"
        else -> directory
    }

    /** The DNS zone the TXT record goes into: as given, else the domain without its first label. */
    fun zoneName(): String = zone.ifEmpty { domain.substringAfter('.', domain) }

    /** What is wrong for an ACME order, or null. */
    fun acmeProblem(hasSecret: Boolean): String? = when {
        !DOMAIN.matches(domain) -> "a domain name, e.g. contacts.example.com"
        email.isNotEmpty() && !EMAIL.matches(email) -> "the contact address is not a mail address"
        directory !in listOf("letsencrypt", "staging", "") && !directory.startsWith("https://") && !directory.startsWith("acme://") -> "the ACME directory must be https://… (or Let's Encrypt)"
        challenge == "dns" && dnsServer.isBlank() -> "the DNS server for the update (RFC 2136)"
        challenge == "dns" && !KEY_NAME.matches(tsigName.trimEnd('.')) -> "the TSIG key name"
        challenge == "dns" && Acme.algorithm(tsigAlgorithm) == null -> "a TSIG algorithm (hmac-sha256, hmac-sha512 …)"
        challenge == "dns" && !hasSecret -> "the TSIG secret"
        challenge == "http" && httpPort !in 1..65535 -> "the HTTP port"
        challenge !in listOf("dns", "http") -> "DNS-01 or HTTP-01"
        else -> null
    }

    companion object {
        const val FILE = "tls.json"
        const val TSIG_SECRET = "acme-tsig-secret"
        val DOMAIN = Regex("^(?=.{1,253}$)([A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z]{2,63}$")
        private val KEY_NAME = Regex("^[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*$")
        private val EMAIL = Regex("^[^@\\s<>]{1,64}@[A-Za-z0-9.-]{1,253}$")

        fun fromJson(o: JSONObject) = TlsSettings(
            o.optString("mode", "self"), o.optString("chainFile"), o.optString("keyFile"), o.optString("domain"), o.optString("email"),
            o.optString("directory", "letsencrypt"), o.optString("challenge", "dns"), o.optString("dnsServer"), o.optString("zone"),
            o.optString("tsigName"), o.optString("tsigAlgorithm", "hmac-sha256"), o.optInt("httpPort", 80),
        )

        fun load(dir: File): TlsSettings = State.readText(File(dir, FILE))?.let { runCatching { fromJson(JSONObject(it)) }.getOrNull() } ?: TlsSettings()

        fun save(dir: File, s: TlsSettings) = State.writePrivate(File(dir, FILE), s.toJson().toString(2).toByteArray(Charsets.UTF_8))
    }
}

/**
 * DNS-01 through RFC 2136: the TXT record `_acme-challenge.<domain>` added and removed again by a dynamic update to
 * the zone's primary server, signed with TSIG (RFC 8945). Works with BIND, Knot, PowerDNS, many routers' DNS and
 * hosted DNS that speaks RFC 2136.
 */
object Rfc2136 {
    /**
     * The update that adds the TXT record [value] at [name], signed with [tsig]. Other TXT values there stay (another
     * ACME client, e.g. for a wildcard certificate of the same name, may have its own there right now).
     */
    fun addTxt(zone: String, name: String, value: String, tsig: TSIG, ttl: Long = 60): Update {
        val z = Name.fromString(zone.trimEnd('.') + ".")
        val n = Name.fromString(name.trimEnd('.') + ".")
        val u = Update(z)
        u.add(TXTRecord(n, DClass.IN, ttl, value))
        u.setTSIG(tsig)
        return u
    }

    /** The update that removes only the TXT record [value] at [name] (RFC 2136 §2.5.4, class NONE). */
    fun deleteTxt(zone: String, name: String, value: String, tsig: TSIG): Update {
        val u = Update(Name.fromString(zone.trimEnd('.') + "."))
        u.delete(TXTRecord(Name.fromString(name.trimEnd('.') + "."), DClass.IN, 0, value))
        u.setTSIG(tsig)
        return u
    }

    /** hmac-md5 and hmac-sha1 still work with many servers, but are weak; the status page says so. */
    fun weak(algorithm: String): Boolean = Acme.algorithm(algorithm).let { it == TSIG.HMAC_MD5 || it == TSIG.HMAC_SHA1 }

    fun tsig(algorithm: String, keyName: String, secretBase64: String): TSIG =
        TSIG(Acme.algorithm(algorithm) ?: throw IllegalArgumentException("unknown TSIG algorithm $algorithm"), Name.fromString(keyName.trimEnd('.') + "."), secretBase64)

    /** Sends [update] to [server] (host or host:port, default 53); throws unless the server says NOERROR. */
    fun send(server: String, update: Update, tsig: TSIG) {
        val host = if (server.startsWith("[")) server.substring(1).substringBefore(']') else if (server.count { it == ':' } == 1) server.substringBefore(':') else server
        val port = if (server.startsWith("[")) server.substringAfter("]:", "53").toIntOrNull() ?: 53
            else if (server.count { it == ':' } == 1) server.substringAfter(':').toIntOrNull() ?: 53 else 53
        val r = SimpleResolver(host)
        r.setPort(port)
        r.setTSIGKey(tsig)
        r.setTimeout(Duration.ofSeconds(15))
        val answer: Message = r.send(update)
        if (answer.rcode != Rcode.NOERROR) throw IllegalStateException("the DNS server refused the update: ${Rcode.string(answer.rcode)}")
        if (!answer.isVerified) throw IllegalStateException("the DNS server's answer is not signed with the TSIG key")
    }
}

/**
 * The built-in ACME client (acme4j): orders a certificate for one domain, proves it by DNS-01 (RFC 2136) or HTTP-01,
 * and stores it with its key in the state folder (`acme-cert.pem`, `acme-key.pem`, 0600). The ACME account key is
 * `acme-account.pem` (0600). [Network] renews about 30 days before expiry (checked daily) and swaps it in.
 */
class Acme(private val dir: File, private val secrets: SecretStore) {
    init {
        // acme4j asks for Bouncy Castle by name; added last, so nothing else changes its provider
        if (java.security.Security.getProvider("BC") == null) java.security.Security.addProvider(org.bouncycastle.jce.provider.BouncyCastleProvider())
    }

    /** Issues a certificate now (blocking, up to a few minutes). [progress] gets short lines for the status page. */
    fun issue(s: TlsSettings, progress: (String) -> Unit = {}): Tls {
        val secret = secrets.load(TlsSettings.TSIG_SECRET)
        s.acmeProblem(secret != null)?.let { throw IllegalArgumentException("Missing: $it") }
        val session = Session(s.directoryUrl())
        progress("Account at ${s.directoryUrl()}")
        val ab = AccountBuilder().agreeToTermsOfService().useKeyPair(accountKey())
        if (s.email.isNotEmpty()) ab.addEmail(s.email)
        val account = ab.create(session)
        val order = account.newOrder().domain(s.domain).create()
        for (auth in order.authorizations) {
            if (auth.status == Status.VALID) continue
            if (s.challenge == "dns") {
                val ch = auth.findChallenge(Dns01Challenge::class.java).orElseThrow { IllegalStateException("the ACME server offers no DNS-01 challenge") }
                val rr = ch.getRRName(auth.identifier)
                val tsig = Rfc2136.tsig(s.tsigAlgorithm, s.tsigName, secret!!)
                progress("DNS update: TXT $rr")
                Rfc2136.send(s.dnsServer, Rfc2136.addTxt(s.zoneName(), rr, ch.digest, tsig), tsig)
                try {
                    Thread.sleep(PROPAGATION)
                    ch.trigger()
                    check(ch, "DNS-01")
                } finally {
                    runCatching { Rfc2136.send(s.dnsServer, Rfc2136.deleteTxt(s.zoneName(), rr, ch.digest, tsig), tsig) }
                }
            } else {
                val ch = auth.findChallenge(Http01Challenge::class.java).orElseThrow { IllegalStateException("the ACME server offers no HTTP-01 challenge") }
                val server = try {
                    HttpServer.create(InetSocketAddress(s.httpPort), 0)
                } catch (e: Exception) {
                    throw IllegalStateException("port ${s.httpPort} cannot be opened (${e.message}); ports below 1024 need rights, use a higher one forwarded from 80")
                }
                // only this one answer; anything else 404
                server.createContext("/.well-known/acme-challenge/") { ex ->
                    val ok = ex.requestURI.path == "/.well-known/acme-challenge/" + ch.token
                    val body = if (ok) ch.authorization.toByteArray() else ByteArray(0)
                    ex.responseHeaders.set("Content-Type", "text/plain")
                    ex.sendResponseHeaders(if (ok) 200 else 404, if (body.isEmpty()) -1 else body.size.toLong())
                    if (body.isNotEmpty()) ex.responseBody.use { it.write(body) }
                    ex.close()
                }
                server.start()
                try {
                    progress("HTTP-01 on port ${s.httpPort}")
                    ch.trigger()
                    check(ch, "HTTP-01")
                } finally {
                    server.stop(0)
                }
            }
        }
        progress("Finalizing")
        order.waitUntilReady(TIMEOUT)
        val domainKey = KeyPairUtils.createKeyPair(2048)
        order.execute(domainKey)
        if (order.waitForCompletion(TIMEOUT) != Status.VALID) throw IllegalStateException("the order failed: ${order.error.map { it.toString() }.orElse("unknown")}")
        val certificate = order.certificate
        val chainPem = StringWriter().also { certificate.writeCertificate(it) }.toString()
        val keyPem = Tls.pem("PRIVATE KEY", domainKey.private.encoded)
        val tls = Tls.parse(chainPem, keyPem, "acme")
        State.writePrivate(File(dir, KEY), keyPem.toByteArray())
        State.writePrivate(File(dir, CERT), chainPem.toByteArray())
        return tls
    }

    private fun check(ch: org.shredzone.acme4j.challenge.Challenge, what: String) {
        val st = ch.waitForCompletion(TIMEOUT)
        if (st != Status.VALID) throw IllegalStateException("$what failed: ${ch.error.map { it.detail.orElse(it.toString()) }.orElse(st.toString())}")
    }

    /** The ACME account key (EC P-256), made once. */
    private fun accountKey(): KeyPair {
        val f = File(dir, ACCOUNT)
        State.readText(f)?.let { return KeyPairUtils.readKeyPair(StringReader(it)) }
        val k = KeyPairUtils.createECKeyPair("secp256r1")
        State.writePrivate(f, StringWriter().also { KeyPairUtils.writeKeyPair(k, it) }.toString().toByteArray())
        return k
    }

    companion object {
        const val ACCOUNT = "acme-account.pem"
        const val KEY = "acme-key.pem"
        const val CERT = "acme-cert.pem"
        const val RENEW_BEFORE = 30L * 86_400_000L
        private val TIMEOUT = Duration.ofMinutes(3)
        /** Time for the record to reach the zone's other servers before the CA looks (tests set it to 0). */
        @Volatile var PROPAGATION = 20_000L

        /** The certificate the ACME client stored, or null. */
        fun stored(dir: File): Tls? = if (File(dir, CERT).exists()) runCatching { Tls.loadFiles(File(dir, CERT), File(dir, KEY), "acme") }.getOrNull() else null

        /** Renew when less than 30 days are left (Let's Encrypt certificates last 90, soon fewer: then at a third). */
        fun dueForRenewal(tls: Tls?, now: Long = System.currentTimeMillis()): Boolean {
            if (tls == null) return true
            val life = tls.notAfter - tls.certificate.notBefore.time
            val before = minOf(RENEW_BEFORE, life / 3)
            return now >= tls.notAfter - before
        }

        fun algorithm(name: String): Name? = when (name.lowercase().trimEnd('.')) {
            "hmac-sha256" -> TSIG.HMAC_SHA256
            "hmac-sha384" -> TSIG.HMAC_SHA384
            "hmac-sha512" -> TSIG.HMAC_SHA512
            "hmac-sha224" -> TSIG.HMAC_SHA224
            "hmac-sha1" -> TSIG.HMAC_SHA1
            "hmac-md5", "hmac-md5.sig-alg.reg.int" -> TSIG.HMAC_MD5
            else -> null
        }
    }
}
