package monster.mycontact.proxy

import org.bouncycastle.asn1.ASN1EncodableVector
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.ExtensionsGenerator
import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x509.Time
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.DERNull
import org.bouncycastle.openssl.PEMKeyPair
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Date
import javax.net.ssl.SSLContext

/**
 * A TLS identity for HTTPS and LDAPS in LAN mode (local-proxy-draft.md §5): a private key and its certificate chain,
 * from one of three [source]s:
 *
 * - `self`: the proxy's own, self-signed, made at the first LAN start and kept in the state folder (`tls-key.pem`,
 *   the private key, 0600; `tls-cert.pem`, the certificate, to import into clients). RSA 2048 with SHA-256 (what desk
 *   phones and old clients still accept), valid for 10 years, for this machine's names and addresses when it was made.
 *   Clients check it by its SHA-256 fingerprint, shown on the status page.
 * - `files`: a PEM full chain and key the user's own tools keep (certbot, acme.sh …), reloaded when they change.
 * - `acme`: from Let's Encrypt (or another ACME server) through the built-in client ([Acme]).
 */
class Tls(val chain: List<X509Certificate>, val key: PrivateKey, val source: String = "self") {
    val certificate: X509Certificate get() = chain[0]

    /** SHA-256 of the certificate (DER), as browsers and `openssl x509 -fingerprint -sha256` show it: AB:CD:… */
    val fingerprint: String get() = fingerprint(certificate)

    val notAfter: Long get() = certificate.notAfter.time

    /** The subject's common name (or the first DNS name). */
    val name: String get() = certificate.subjectX500Principal.name.split(',').map { it.trim() }.firstOrNull { it.startsWith("CN=") }?.removePrefix("CN=")
        ?: dnsNames().firstOrNull() ?: certificate.subjectX500Principal.name

    val issuer: String get() = certificate.issuerX500Principal.name.split(',').map { it.trim() }.firstOrNull { it.startsWith("CN=") }?.removePrefix("CN=")
        ?: certificate.issuerX500Principal.name

    fun dnsNames(): List<String> = (certificate.subjectAlternativeNames ?: emptyList()).filter { it[0] == 2 }.map { it[1].toString() }

    /** An SSLContext that always serves this one (the tests); the proxy uses [Holder]. */
    fun context(): SSLContext = Holder(this).context

    /**
     * The identity the listeners serve now, swapped without a restart (a renewed or reloaded certificate takes effect
     * with the next connection): one SSLContext whose key manager asks here.
     */
    class Holder(initial: Tls) {
        /**
         * Each certificate gets an alias of its own: a handshake asks for the alias, then for its chain and key, so a
         * swap in between cannot hand it the new chain with the old key (or the other way round). The last few stay
         * known for handshakes still running.
         */
        private class Entry(val alias: String, val tls: Tls)

        @Volatile private var entry = Entry(ALIAS + "-0", initial)
        private val recent = java.util.concurrent.ConcurrentHashMap<String, Tls>().also { it[entry.alias] = initial }
        private val generation = java.util.concurrent.atomic.AtomicLong()

        var current: Tls
            get() = entry.tls
            set(value) {
                val e = Entry(ALIAS + "-" + generation.incrementAndGet(), value)
                recent[e.alias] = value
                entry = e
                // older ones: kept briefly for handshakes that chose them already
                if (recent.size > 4) recent.keys.filter { it != e.alias }.sortedBy { it.substringAfterLast('-').toLong() }.dropLast(3).forEach { recent.remove(it) }
            }

        val context: SSLContext = SSLContext.getInstance("TLS").apply { init(arrayOf(Manager()), null, SecureRandom()) }

        private inner class Manager : X509ExtendedKeyManager() {
            private fun fits(tls: Tls, keyType: String?): Boolean {
                val alg = tls.key.algorithm
                return keyType == null || keyType.equals(alg, ignoreCase = true) || (alg == "RSA" && keyType.equals("RSASSA-PSS", ignoreCase = true)) ||
                    (alg == "EC" && keyType.startsWith("EC", ignoreCase = true))
            }

            private fun choose(keyType: String?): String? = entry.let { e -> if (fits(e.tls, keyType)) e.alias else null }

            override fun chooseServerAlias(keyType: String?, issuers: Array<out java.security.Principal>?, socket: Socket?) = choose(keyType)
            override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out java.security.Principal>?, engine: SSLEngine?) = choose(keyType)
            override fun getServerAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = choose(keyType)?.let { arrayOf(it) }
            override fun getCertificateChain(alias: String?) = alias?.let { recent[it] }?.chain?.toTypedArray()
            override fun getPrivateKey(alias: String?) = alias?.let { recent[it] }?.key
            override fun getClientAliases(keyType: String?, issuers: Array<out java.security.Principal>?): Array<String>? = null
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: Socket?): String? = null
            override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, engine: SSLEngine?): String? = null
        }
    }

    companion object {
        const val KEY = "tls-key.pem"
        const val CERT = "tls-cert.pem"
        private const val ALIAS = "monster-proxy"

        fun fingerprint(c: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(c.encoded).joinToString(":") { "%02X".format(it) }

        /** The stored certificate, or null if there is none (or it does not load). */
        fun load(dir: File): Tls? {
            val keyPem = State.readText(File(dir, KEY)) ?: return null
            val certPem = State.readText(File(dir, CERT)) ?: return null
            return try {
                parse(certPem, keyPem, "self")
            } catch (e: Exception) {
                monster.mycontact.android.e2e.Log.w("proxy.Tls", "The stored certificate does not load; a new one is made", e)
                null
            }
        }

        /** The stored certificate, or a new one (stored). */
        fun loadOrMake(dir: File, names: Collection<String> = Access.machineNames()): Tls = load(dir) ?: make(dir, names)

        /** A new self-signed certificate for [names] (host names and IP addresses) plus localhost, stored. */
        fun make(dir: File, names: Collection<String> = Access.machineNames()): Tls {
            val gen = KeyPairGenerator.getInstance("RSA")
            gen.initialize(2048)
            val pair = gen.generateKeyPair()
            val now = System.currentTimeMillis()
            // only names a certificate can carry: an odd machine name (other characters, too long) must not stop the
            // proxy from making its certificate
            val usable = names.filter { isIp(it) || HOST_NAME.matches(it) }
            val host = usable.firstOrNull { !isIp(it) } ?: "monster-proxy"
            val subject = X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.CN, "monster-proxy $host".take(64))
                .addRDN(BCStyle.O, "mycontact.monster local proxy").build()
            val sha256Rsa = AlgorithmIdentifier(PKCSObjectIdentifiers.sha256WithRSAEncryption, DERNull.INSTANCE)
            val tbs = V3TBSCertificateGenerator()
            tbs.setSerialNumber(ASN1Integer(BigInteger(127, SecureRandom()).add(BigInteger.ONE)))
            tbs.setIssuer(subject)
            tbs.setSubject(subject)
            tbs.setStartDate(Time(Date(now - 86_400_000L)))
            tbs.setEndDate(Time(Date(now + 10L * 365 * 86_400_000L)))
            tbs.setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(pair.public.encoded))
            tbs.setSignature(sha256Rsa)
            val sans = (listOf("localhost", "127.0.0.1", "::1") + usable).distinct().mapNotNull {
                // an address form the encoder does not take is left out, never an error
                runCatching { if (isIp(it)) GeneralName(GeneralName.iPAddress, it) else GeneralName(GeneralName.dNSName, it) }.getOrNull()
            }
            val ext = ExtensionsGenerator()
            ext.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
            ext.addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment))
            ext.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))
            ext.addExtension(Extension.subjectAlternativeName, false, GeneralNames(sans.toTypedArray()))
            tbs.setExtensions(ext.generate())
            val body = tbs.generateTBSCertificate()
            val sig = Signature.getInstance("SHA256withRSA")
            sig.initSign(pair.private)
            sig.update(body.encoded)
            val v = ASN1EncodableVector()
            v.add(body)
            v.add(sha256Rsa)
            v.add(DERBitString(sig.sign()))
            val der = DERSequence(v).encoded
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
            cert.verify(pair.public)
            State.writePrivate(File(dir, KEY), pem("PRIVATE KEY", pair.private.encoded).toByteArray())
            State.writePrivate(File(dir, CERT), pem("CERTIFICATE", der).toByteArray())
            return Tls(listOf(cert), pair.private)
        }

        /**
         * A PEM chain (the server's certificate first, as certbot's fullchain.pem) and a PEM key (PKCS#8 "PRIVATE KEY",
         * PKCS#1 "RSA PRIVATE KEY" or SEC1 "EC PRIVATE KEY"); the key must belong to the first certificate.
         */
        fun parse(chainPem: String, keyPem: String, source: String): Tls {
            val chain = CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(chainPem.toByteArray())).map { it as X509Certificate }
            require(chain.isNotEmpty()) { "no certificate in the chain file" }
            val key = PEMParser(StringReader(keyPem)).use { p ->
                val conv = JcaPEMKeyConverter()
                when (val o = p.readObject()) {
                    is PEMKeyPair -> conv.getKeyPair(o).private
                    is PrivateKeyInfo -> conv.getPrivateKey(o)
                    null -> throw IllegalArgumentException("no key in the key file")
                    else -> throw IllegalArgumentException("the key file holds a ${o.javaClass.simpleName}, not an unencrypted private key")
                }
            }
            // the key must fit the certificate: sign and check
            val alg = if (key.algorithm == "RSA") "SHA256withRSA" else "SHA256withECDSA"
            val probe = "monster-proxy".toByteArray()
            val sig = Signature.getInstance(alg).apply { initSign(key); update(probe) }.sign()
            require(Signature.getInstance(alg).apply { initVerify(chain[0].publicKey); update(probe) }.verify(sig)) { "the key does not belong to the certificate" }
            return Tls(chain, key, source)
        }

        /** Loads own files (`files`); errors say which file. */
        fun loadFiles(chainFile: File, keyFile: File, source: String = "files"): Tls {
            val chain = try { Files.readString(chainFile.toPath()) } catch (e: Exception) { throw IllegalArgumentException("cannot read ${chainFile}: ${e.message}") }
            val key = try { Files.readString(keyFile.toPath()) } catch (e: Exception) { throw IllegalArgumentException("cannot read ${keyFile}: ${e.message}") }
            return parse(chain, key, source)
        }

        /** True if others than the owner (group or world) may read [file] (POSIX only; elsewhere false). */
        fun readableByOthers(file: File): Boolean = try {
            val p = Files.getPosixFilePermissions(file.toPath())
            PosixFilePermission.GROUP_READ in p || PosixFilePermission.OTHERS_READ in p
        } catch (_: Exception) {
            false
        }

        /** A host name as a certificate takes it: letters, digits, hyphens and dots, at most 253 characters. */
        private val HOST_NAME = Regex("^(?=.{1,253}$)[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$")

        private fun isIp(s: String) = s.contains(':') || Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(s)

        fun pem(type: String, der: ByteArray) =
            "-----BEGIN $type-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END $type-----\n"

    }
}
