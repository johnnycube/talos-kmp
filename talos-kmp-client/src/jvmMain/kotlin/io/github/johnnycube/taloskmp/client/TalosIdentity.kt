package io.github.johnnycube.taloskmp.client

import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.io.Reader
import java.io.StringReader
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509KeyManager

/**
 * The client certificate a [TalosClient] presents. Talos authorizes by the role in the certificate's organization
 * (`os:reader`, `os:operator`, `os:admin`), so the identity decides what the client may do.
 */
public sealed class TalosIdentity {
    /**
     * Key and certificate as PEM text, as a talosconfig carries them. Ed25519 (what `talosctl` generates up to 1.14), ECDSA
     * and RSA keys in PKCS#8 (`PRIVATE KEY`, `ED25519 PRIVATE KEY`), SEC1 (`EC PRIVATE KEY`) or PKCS#1
     * (`RSA PRIVATE KEY`) form.
     */
    public class Pem private constructor(
        public val certificatePem: String,
        private val keyText: String?,
        private val keyBytes: ByteArray?,
    ) : TalosIdentity() {
        /** Key and certificate as text. The identity holds the key as long as it is reachable itself. */
        public constructor(certificatePem: String, privateKeyPem: String) : this(certificatePem, privateKeyPem, null)

        /**
         * The key as the bytes of its PEM text (ASCII or UTF-8), for a caller that does not want it in a `String`, which
         * cannot be overwritten. The array is not copied: overwrite it once [TalosClients.create] has returned, not
         * before. The client goes on working; neither it nor the library keeps the array or a text of it. An identity
         * whose array was overwritten builds no further client ([IllegalArgumentException]).
         *
         * No more than that is promised. Reading the key leaves pieces of it in memory until they are collected, and the
         * key itself, parsed, is in the client's TLS setup for as long as the client is reachable, closed or not.
         */
        public constructor(certificatePem: String, privateKeyPem: ByteArray) : this(certificatePem, null, privateKeyPem)

        /** The key's PEM text, read from where the caller has it; no copy is made of the whole. */
        internal fun keyReader(): Reader =
            keyText?.let(::StringReader) ?: InputStreamReader(ByteArrayInputStream(keyBytes!!), Charsets.UTF_8)

        override fun toString(): String = "TalosIdentity.Pem(key=<redacted>)"
    }

    /**
     * A key the platform holds, for example in the Android Keystore or on a PKCS#11 token, signed by the Talos OS
     * CA. The key never leaves its provider: the TLS handshake asks [keyManager] for it and signs through the
     * provider that owns it. The key manager is asked for a client alias; any alias it chooses is used.
     */
    public class KeyManager(public val keyManager: X509KeyManager) : TalosIdentity()

    public companion object {
        /** An identity that always offers [privateKey] with [chain], the client certificate first. */
        public fun of(privateKey: PrivateKey, chain: List<X509Certificate>): KeyManager {
            require(chain.isNotEmpty()) { "the certificate chain is empty" }
            return KeyManager(SingleKeyManager(privateKey, chain.toTypedArray()))
        }
    }
}

/** Offers one key for every client handshake. Never used as a server key manager. */
internal class SingleKeyManager(
    private val key: PrivateKey,
    private val chain: Array<X509Certificate>,
) : X509ExtendedKeyManager() {
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String = ALIAS

    override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?): String = ALIAS

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> = arrayOf(ALIAS)

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? = if (alias == ALIAS) chain.clone() else null

    override fun getPrivateKey(alias: String?): PrivateKey? = if (alias == ALIAS) key else null

    private companion object {
        const val ALIAS = "talos-client"
    }
}

/** Hands out [delegate]'s key unchanged and its certificate chain re-parsed by [reparse]. */
internal class BouncyCastleChainKeyManager(
    private val delegate: X509KeyManager,
    private val reparse: (X509Certificate) -> X509Certificate,
) : X509ExtendedKeyManager() {
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? =
        delegate.chooseClientAlias(keyType, issuers, socket)

    override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
        (delegate as? X509ExtendedKeyManager)?.chooseEngineClientAlias(keyType, issuers, engine)
            ?: delegate.chooseClientAlias(keyType, issuers, null)

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = delegate.getClientAliases(
        keyType,
        issuers,
    )

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? = delegate.getCertificateChain(
        alias,
    )?.map(reparse)?.toTypedArray()

    override fun getPrivateKey(alias: String?): PrivateKey? = delegate.getPrivateKey(alias)
}
