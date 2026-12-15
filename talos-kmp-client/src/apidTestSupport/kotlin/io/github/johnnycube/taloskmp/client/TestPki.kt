package io.github.johnnycube.taloskmp.client

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.openssl.jcajce.JcaPEMWriter
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.StringWriter
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.concurrent.atomic.AtomicLong

/**
 * A throwaway PKI shaped like a Talos cluster's: an Ed25519 CA with O=talos, Ed25519 leaf certificates. With [p384] every
 * key is ECDSA on P-384 and signed with SHA-384, as `talosctl` makes a cluster since Talos 1.15.
 */
internal class TestPki(organization: String = "talos", private val p384: Boolean = false) {
    val caKeys: KeyPair = if (p384) p384() else ed25519()
    val ca: X509Certificate = issue(X500Name("O=$organization"), caKeys, X500Name("O=$organization"), caKeys, ca = true)

    /** A server certificate naming [ip] and the DNS names [dns]: apid's names its node's addresses and `certSANs`. */
    fun server(ip: String? = "127.0.0.1", dns: List<String> = emptyList()): Pair<KeyPair, X509Certificate> {
        // Bouncy Castle's key: its JSSE server picks a credential by the key's algorithm name, and the JDK names
        // Ed25519 keys "EdDSA". Only the test server needs this; clients use whatever the platform gives them.
        val keys = if (p384) {
            p384()
        } else {
            KeyPairGenerator.getInstance("Ed25519", org.bouncycastle.jce.provider.BouncyCastleProvider()).generateKeyPair()
        }
        val names = listOfNotNull(ip?.let { GeneralName(GeneralName.iPAddress, it) }) + dns.map { GeneralName(GeneralName.dNSName, it) }
        return keys to issue(X500Name("CN=controlplane-01"), keys, X500Name("O=talos"), caKeys, serverNames = names)
    }

    fun client(role: String = "os:reader", keys: KeyPair = if (p384) p384() else ed25519()): Pair<KeyPair, X509Certificate> =
        keys to issue(X500Name("O=$role"), keys, X500Name("O=talos"), caKeys, client = true)

    private fun issue(
        subject: X500Name,
        subjectKeys: KeyPair,
        issuer: X500Name,
        issuerKeys: KeyPair,
        ca: Boolean = false,
        serverNames: List<GeneralName>? = null,
        client: Boolean = false,
    ): X509Certificate {
        val now = Instant.now()
        val builder = JcaX509v3CertificateBuilder(
            issuer,
            BigInteger.valueOf(serial.incrementAndGet()),
            Date.from(now.minus(1, ChronoUnit.HOURS)),
            Date.from(now.plus(1, ChronoUnit.DAYS)),
            subject,
            subjectKeys.public,
        )
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(ca))
        if (serverNames != null) {
            if (serverNames.isNotEmpty()) {
                builder.addExtension(Extension.subjectAlternativeName, false, GeneralNames(serverNames.toTypedArray()))
            }
            builder.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))
        }
        if (client) builder.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_clientAuth))
        val signer = JcaContentSignerBuilder(if (p384) "SHA384withECDSA" else "Ed25519").build(issuerKeys.private)
        return JcaX509CertificateConverter().setProvider(
            org.bouncycastle.jce.provider.BouncyCastleProvider(),
        ).getCertificate(builder.build(signer))
    }

    companion object {
        private val serial = AtomicLong(1)

        fun ed25519(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

        fun p256(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

        /** Bouncy Castle's key: its SEC1 form names the curve inside the key, as Go's x509.MarshalECPrivateKey does. */
        fun p384(): KeyPair = KeyPairGenerator.getInstance("EC", org.bouncycastle.jce.provider.BouncyCastleProvider())
            .apply { initialize(ECGenParameterSpec("secp384r1")) }
            .generateKeyPair()

        fun pem(vararg items: Any): String = StringWriter().also { out ->
            JcaPEMWriter(out).use { writer -> items.forEach(writer::writeObject) }
        }.toString()

        /** The key as Go's crypto/x509 writes an Ed25519 key: PKCS#8 under "ED25519 PRIVATE KEY". */
        fun goEd25519KeyPem(keys: KeyPair): String {
            val body = java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(keys.private.encoded)
            return "-----BEGIN ED25519 PRIVATE KEY-----\n$body\n-----END ED25519 PRIVATE KEY-----\n"
        }
    }
}
