package io.github.johnnycube.taloskmp.client

import io.github.johnnycube.taloskmp.writes.ConnectionTrust
import io.github.johnnycube.taloskmp.writes.TrustKind
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okio.ByteString.Companion.toByteString
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.jcajce.util.DefaultJcaJceHelper
import org.bouncycastle.jcajce.util.JcaJceHelper
import org.bouncycastle.jcajce.util.ProviderJcaJceHelper
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider
import org.bouncycastle.openssl.PEMKeyPair
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.tls.AlertDescription
import org.bouncycastle.tls.TlsFatalAlert
import org.bouncycastle.tls.TlsFatalAlertReceived
import org.bouncycastle.tls.crypto.impl.jcajce.JcaTlsCryptoProvider
import org.bouncycastle.util.io.pem.PemObject
import java.io.Reader
import java.io.StringReader
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * TLS for the Talos API: TLS 1.3 through Bouncy Castle's JSSE, which offers Ed25519 (the servers of a cluster whose CA
 * was made for Talos 1.14 or older sign with it; Android's platform TLS does not offer it). Talos 1.15 makes new CAs,
 * and with them every certificate, with ECDSA on P-384; a cluster that is upgraded keeps its CA until `talosctl
 * rotate-ca`. The server must chain to the given Talos CA and nothing else.
 *
 * TLS 1.3 only, with its three cipher suites that Go offers ([restrict]): apid speaks TLS 1.3, and an SSLContext for
 * "TLSv1.3" still enables TLS 1.2 on its sockets, so a server that speaks only TLS 1.2 would get its handshake.
 *
 * Which provider does the crypto depends on the identity:
 * - [TalosIdentity.Pem] (and no identity): Bouncy Castle's provider does everything. The key is software anyway,
 *   and Bouncy Castle's TLS signs only with its own Ed25519 key class, not the JDK's.
 * - [TalosIdentity.KeyManager]: the platform providers, so a key held in the Android Keystore or on a token signs
 *   through the provider that owns it. Needs platform Ed25519 and X25519 for the server's signature and the key
 *   exchange (desktop JDKs, Android 13 and later); without them Bouncy Castle does everything, and only software
 *   keys work. Hardware keys are ECDSA or RSA: an Ed25519 key belongs in a [TalosIdentity.Pem].
 */
internal class TalosTls(caPem: String, identity: TalosIdentity?) {
    private val bouncyCastle: BouncyCastleProvider? =
        if (identity is TalosIdentity.KeyManager && platformHasEdwardsCurves()) null else BouncyCastleProvider()
    private val helper: JcaJceHelper = bouncyCastle?.let(::ProviderJcaJceHelper) ?: DefaultJcaJceHelper()
    private val jsse = BouncyCastleJsseProvider(
        false,
        JcaTlsCryptoProvider().let { crypto -> bouncyCastle?.let(crypto::setProvider) ?: crypto },
    )

    /**
     * Certificates always come from Bouncy Castle's parser. Its JSSE matches a certificate to a signature scheme by
     * the public key's algorithm name, and the JDK names Ed25519 keys "EdDSA": a JDK-parsed Talos client
     * certificate would silently not be offered. Certificates are public; private keys stay with their provider.
     */
    private val certificateFactory: CertificateFactory = CertificateFactory.getInstance("X.509", BouncyCastleProvider())

    val trustManager: X509TrustManager
    val socketFactory: SSLSocketFactory

    /**
     * What this TLS setup trusts, as `OutgoingWrite.trust` describes it: the SHA-256 of the DER of each certificate of
     * the CA PEM, in order, the certificates the trust manager is built from. The first is the one fingerprint
     * an app may have stored when it imported a talosconfig (SHA-256 of the first certificate's DER).
     */
    val trust: ConnectionTrust

    init {
        val anchors = parseCertificates(caPem, "the Talos CA")
        if (anchors.isEmpty()) throw IllegalArgumentException("the Talos CA has no certificate")
        trust = ConnectionTrust(TrustKind.CUSTOM_CA, anchors.map { sha256Hex(it.encoded) })
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        anchors.forEachIndexed { index, certificate -> store.setCertificateEntry("talos-ca-$index", certificate) }
        val trustFactory = TrustManagerFactory.getInstance("PKIX", jsse).apply { init(store) }
        trustManager = trustFactory.trustManagers.filterIsInstance<X509TrustManager>().single()
        val keyManagers: Array<KeyManager>? = when (identity) {
            null -> null
            is TalosIdentity.KeyManager -> arrayOf(BouncyCastleChainKeyManager(identity.keyManager, ::reparse))
            is TalosIdentity.Pem -> {
                val chain = parseCertificates(identity.certificatePem, "the client certificate")
                if (chain.isEmpty()) throw IllegalArgumentException("the client certificate PEM has no certificate")
                arrayOf(SingleKeyManager(parsePrivateKey(identity.keyReader()), chain.toTypedArray()))
            }
        }
        val context = SSLContext.getInstance("TLSv1.3", jsse)
        context.init(keyManagers, arrayOf(trustManager), SecureRandom())
        socketFactory = context.socketFactory
    }

    private fun sha256Hex(der: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun reparse(certificate: X509Certificate): X509Certificate =
        certificateFactory.generateCertificate(certificate.encoded.inputStream()) as X509Certificate

    /** The certificates of [pem]. What the parsers throw for a text they cannot read may quote it, so [what] alone names it. */
    private fun parseCertificates(pem: String, what: String): List<X509Certificate> {
        val factory = certificateFactory
        val result = mutableListOf<X509Certificate>()
        try {
            PEMParser(StringReader(pem)).use { parser ->
                while (true) {
                    val item = parser.readObject() ?: break
                    if (item is X509CertificateHolder) {
                        result += factory.generateCertificate(item.encoded.inputStream()) as X509Certificate
                    }
                }
            }
        } catch (_: Exception) {
            throw IllegalArgumentException("$what cannot be read: it is not PEM with X.509 certificates")
        }
        return result
    }

    /**
     * The first object of a PEM as a private key. Go's crypto/x509 writes Ed25519 keys as PKCS#8 under the label "ED25519
     * PRIVATE KEY", which PEMParser does not know; the content is plain PKCS#8, so the object gets the label it does.
     */
    private class KeyParser(pem: Reader) : PEMParser(pem) {
        override fun readPemObject(): PemObject? = super.readPemObject()?.let {
            content = it.content
            if (it.type == "ED25519 PRIVATE KEY") PemObject("PRIVATE KEY", it.headers, it.content) else it
        }

        /** The bytes of the object read last. */
        var content: ByteArray? = null
            private set
    }

    private fun parsePrivateKey(pem: Reader): PrivateKey {
        val parser = KeyParser(pem)
        val info: PrivateKeyInfo = try {
            parser.use {
                when (val item = parser.readObject()) {
                    is PrivateKeyInfo -> item
                    is PEMKeyPair -> item.privateKeyInfo
                    else -> null
                }
            }
        } catch (_: Exception) {
            null
        } ?: throw IllegalArgumentException("the client key is not a supported unencrypted PEM private key")
        val algorithm = when (val oid = info.privateKeyAlgorithm.algorithm.id) {
            "1.3.101.112" -> "Ed25519"
            "1.2.840.10045.2.1" -> "EC"
            "1.2.840.113549.1.1.1" -> "RSA"
            else -> throw IllegalArgumentException("unsupported client key algorithm $oid")
        }
        val encoded = info.encoded
        try {
            return helper.createKeyFactory(algorithm).generatePrivate(PKCS8EncodedKeySpec(encoded))
        } catch (_: Exception) {
            throw IllegalArgumentException("the client key cannot be read as an $algorithm key")
        } finally {
            // The copies made here that can be reached. Bouncy Castle's reader and the key specification have their own.
            listOfNotNull(encoded, info.privateKey.octets, parser.content).forEach { it.fill(0) }
        }
    }

    companion object {
        /** The one TLS version the client speaks. */
        const val PROTOCOL = "TLSv1.3"

        /**
         * The TLS 1.3 cipher suites Go's crypto/tls offers, which apid uses: Go has no others for TLS 1.3 and lets no
         * one configure them. Bouncy Castle has two more (AES-CCM), which it does not enable by default either.
         */
        val CIPHER_SUITES: List<String> = listOf("TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256")

        /** Leaves [socket] TLS 1.3 and its cipher suites, nothing older. */
        fun restrict(socket: SSLSocket) {
            socket.enabledProtocols = arrayOf(PROTOCOL)
            val supported = socket.supportedCipherSuites.toSet()
            socket.enabledCipherSuites = CIPHER_SUITES.filter { it in supported }.toTypedArray()
        }

        /**
         * Whether [failure] is a handshake that failed for the TLS version: the server sent a `protocol_version` alert
         * (it does not speak TLS 1.3), or Bouncy Castle raised one (the server answered with an older version).
         */
        fun isVersionRefused(failure: Throwable): Boolean {
            val seen = mutableSetOf<Throwable>()
            fun visit(e: Throwable?): Boolean {
                if (e == null || !seen.add(e)) return false
                val alert = when (e) {
                    is TlsFatalAlertReceived -> e.alertDescription
                    is TlsFatalAlert -> e.alertDescription
                    else -> null
                }
                return alert == AlertDescription.protocol_version || visit(e.cause) || e.suppressed.any(::visit)
            }
            return visit(failure)
        }

        /**
         * The verifier OkHttp has unless told otherwise, taken from a client through its public API: the class itself is
         * internal to OkHttp, and an app may bring a version that has it elsewhere. The client is for clear text only, so
         * that it sets up no TLS of its own; it is never used.
         */
        private val OKHTTP_VERIFIER: HostnameVerifier =
            OkHttpClient.Builder().connectionSpecs(listOf(ConnectionSpec.CLEARTEXT)).build().hostnameVerifier

        /**
         * OkHttp's own hostname check, unchanged, except that a server whose certificate does not name the host
         * throws [HostNotNamedException] where OkHttp's answers false: the client can then tell this failure from
         * the others by its type instead of OkHttp's message. OkHttp treats the exception as its own refusal, an
         * `SSLPeerUnverifiedException`: the connection is closed and not retried. OkHttp checks the name only after
         * the handshake, in which the trust manager has checked the chain. (A verifier other than OkHttp's own also
         * keeps OkHttp from sharing one HTTP/2 connection between two endpoints at the same address, which the client
         * never wanted.)
         */
        val HOSTNAME_VERIFIER: HostnameVerifier = HostnameVerifier { host, session: SSLSession ->
            if (!OKHTTP_VERIFIER.verify(host, session)) throw HostNotNamedException(host, certificateNames(session))
            true
        }

        /** At most this many names of a certificate go into a [HostNotNamedException]. */
        private const val MAX_CERTIFICATE_NAMES = 16

        /**
         * The DNS names and IP addresses of the peer certificate's subject alternative names, in its order, at most
         * [MAX_CERTIFICATE_NAMES]; IP addresses as RFC 5952 text. Empty when there are none or they cannot be read.
         */
        private fun certificateNames(session: SSLSession): List<String> {
            val certificate = try {
                session.peerCertificates.firstOrNull() as? X509Certificate
            } catch (_: SSLPeerUnverifiedException) {
                null
            } ?: return emptyList()
            val names = try {
                certificate.subjectAlternativeNames
            } catch (_: java.security.cert.CertificateParsingException) {
                null
            } ?: return emptyList()
            return names.asSequence().mapNotNull { name ->
                val value = name.getOrNull(1) as? String ?: return@mapNotNull null
                when (name.getOrNull(0)) {
                    DNS_NAME -> value
                    IP_ADDRESS -> ipSanText(value)
                    else -> null
                }
            }.filter { it.length <= MAX_NAME_LENGTH }.take(MAX_CERTIFICATE_NAMES).toList()
        }

        /**
         * An IP address of a certificate as RFC 5952 text, read as a literal only: dotted IPv4, or IPv6 as eight groups
         * with at most one `::`, which is how the JDK ("0:0:0:0:0:0:0:1") and Bouncy Castle write them. Anything else,
         * such as the "address/mask" the JDK gives for an 8-byte entry or an IPv6 address with an IPv4 tail, is
         * returned as it is. Never through `InetAddress.getByName`, which would look up a text that is no literal:
         * the name check must not reach DNS.
         */
        fun ipSanText(value: String): String = ipLiteral(value)?.let { ipText(it.toByteString()) } ?: value

        private fun ipLiteral(text: String): ByteArray? {
            if (IPV4.matches(text)) {
                val parts = text.split('.').map(String::toInt)
                return if (parts.all { it <= 255 }) ByteArray(4) { parts[it].toByte() } else null
            }
            if (':' !in text || text.any { it !in "0123456789abcdefABCDEF:" }) return null
            val halves = text.split("::")
            if (halves.size > 2) return null
            fun groups(part: String): List<Int>? {
                if (part.isEmpty()) return emptyList()
                return part.split(':').map { group -> if (group.length in 1..4) group.toInt(16) else return null }
            }
            val head = groups(halves[0]) ?: return null
            val tail = if (halves.size == 2) groups(halves[1]) ?: return null else emptyList()
            val all = when {
                halves.size == 1 && head.size == 8 -> head
                halves.size == 2 && head.size + tail.size <= 7 -> head + List(8 - head.size - tail.size) { 0 } + tail
                else -> return null
            }
            return ByteArray(16) { (all[it / 2] shr (if (it % 2 == 0) 8 else 0)).toByte() }
        }

        private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

        private const val DNS_NAME = 2
        private const val IP_ADDRESS = 7
        private const val MAX_NAME_LENGTH = 253

        /**
         * The [HostNotNamedException] in [failure], when that is the failure to report: one whose certificate does
         * not name the host, and no other TLS failure besides. A host with several addresses fails at each, and
         * OkHttp throws the first failure with the others suppressed, so the tree is searched. When another address
         * failed in TLS, a certificate of another CA above all, that failure must not hide behind the mismatch: null
         * then, and the call reports a plain `Unavailable`. Null too when there is no mismatch.
         */
        fun hostNotNamed(failure: Throwable): HostNotNamedException? {
            val seen = mutableSetOf<Throwable>()
            var found: HostNotNamedException? = null
            var otherTls = false
            fun visit(e: Throwable?) {
                if (e == null || !seen.add(e)) return
                when (e) {
                    is HostNotNamedException -> if (found == null) found = e
                    is SSLException, is CertificateException, is CertPathValidatorException -> otherTls = true
                }
                visit(e.cause)
                e.suppressed.forEach(::visit)
            }
            visit(failure)
            return found.takeUnless { otherTls }
        }

        /** Whether the platform providers offer what a TLS 1.3 handshake with Talos needs besides the cipher. */
        fun platformHasEdwardsCurves(): Boolean = try {
            java.security.Signature.getInstance("Ed25519")
            javax.crypto.KeyAgreement.getInstance("X25519")
            java.security.KeyFactory.getInstance("Ed25519")
            true
        } catch (_: java.security.NoSuchAlgorithmException) {
            false
        }
    }
}

/**
 * The certificate of the server does not name [host], the host the client dialled; [certificateNames] are the names
 * it has (see `TalosTls.HOSTNAME_VERIFIER`).
 */
internal class HostNotNamedException(val host: String, val certificateNames: List<String>) :
    SSLPeerUnverifiedException("the certificate does not name $host")
