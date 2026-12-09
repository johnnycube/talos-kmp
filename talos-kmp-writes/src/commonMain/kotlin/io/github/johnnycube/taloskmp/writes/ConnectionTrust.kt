package io.github.johnnycube.taloskmp.writes

/** How the connection of a write verifies the node it goes to, see [ConnectionTrust]. */
public enum class TrustKind {
    /**
     * Only the certificates of the client's Talos CA, [ConnectionTrust.caCertificatesSha256], verify the server: what
     * every client of `TalosClients` does.
     */
    CUSTOM_CA,

    /**
     * talos-kmp does not know: the write goes over a `TalosTransport` whose `GrpcClient` a consumer built, and that
     * client's TLS setup is the consumer's.
     */
    UNKNOWN,
}

/**
 * The TLS trust a write's attempt goes out with: which certificates the client's connection accepts from the server,
 * described in neutral terms. The client fills it in from the TLS setup its transports were built with, never from
 * the caller of the write; a check can bind a write to the CA the user confirmed for the cluster. kube-kmp has the
 * same type with the same property names ([kind], [caCertificatesSha256]), but the kinds only partly overlap: both
 * have [TrustKind.CUSTOM_CA]; [TrustKind.UNKNOWN] is talos-kmp's only up to kube-kmp 0.3.0 (kube-kmp 0.3.1 adds it,
 * for an engine it did not build); kube-kmp's system roots, no verification, plain http and CA pins are not here,
 * since talos-kmp never uses them.
 *
 * What is hashed. [caCertificatesSha256] has the SHA-256 of the DER encoding of each certificate of the client's CA
 * PEM, one per `CERTIFICATE` block, in the PEM's order, as lowercase hex without separators: per certificate the
 * value `openssl x509 -noout -fingerprint -sha256` prints, without its colons. Its first entry is the CA fingerprint
 * poctos computes when it imports a talosconfig (the SHA-256 of the first certificate's DER). The PEM text itself is
 * not hashed. Every certificate of the PEM is a trust anchor of the client, so for a PEM with several certificates
 * the first one alone does not say what is trusted: a check that binds to a confirmed CA compares the whole list.
 *
 * The constructor is public so that a check can be tested with values of its own. It lowercases the digests and
 * refuses a combination the client never reports: [TrustKind.CUSTOM_CA] without certificates, [TrustKind.UNKNOWN]
 * with some, a digest that is not 32 bytes of hex. Equal when kind and certificates (in order) are equal.
 */
public class ConnectionTrust(
    /** Which certificates the connection accepts. */
    public val kind: TrustKind,
    caCertificatesSha256: List<String> = emptyList(),
) {
    /**
     * For [TrustKind.CUSTOM_CA], the SHA-256 of the DER of each certificate of the CA, in order, lowercase hex; empty
     * for [TrustKind.UNKNOWN]. Read-only, also through a cast to a mutable list.
     */
    public val caCertificatesSha256: List<String> = ReadOnlyList(caCertificatesSha256.map(::digest))

    init {
        require((kind == TrustKind.CUSTOM_CA) == this.caCertificatesSha256.isNotEmpty()) {
            "the certificates of a CA come with CUSTOM_CA, and only with it"
        }
    }

    override fun equals(other: Any?): Boolean =
        other is ConnectionTrust && other.kind == kind && other.caCertificatesSha256 == caCertificatesSha256

    override fun hashCode(): Int = kind.hashCode() * 31 + caCertificatesSha256.hashCode()

    override fun toString(): String = buildString {
        append("ConnectionTrust(").append(kind)
        if (caCertificatesSha256.isNotEmpty()) append(", ca=").append(caCertificatesSha256.joinToString(prefix = "[", postfix = "]"))
        append(')')
    }

    // Read-only on every platform: kotlin.collections.AbstractList has no mutators, and the array behind it is private.
    private class ReadOnlyList(items: List<String>) : AbstractList<String>() {
        private val items: Array<String> = items.toTypedArray()

        override val size: Int get() = items.size

        override fun get(index: Int): String = items[index]
    }

    private companion object {
        const val SHA256_HEX = 64

        fun digest(text: String): String {
            val hex = text.lowercase()
            require(hex.length == SHA256_HEX && hex.all { it in '0'..'9' || it in 'a'..'f' }) {
                "a SHA-256 digest is 64 hex digits"
            }
            return hex
        }
    }
}
