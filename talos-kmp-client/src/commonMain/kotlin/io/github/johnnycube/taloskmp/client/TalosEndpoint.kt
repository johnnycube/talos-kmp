package io.github.johnnycube.taloskmp.client

/**
 * An address of the Talos API: a host name or IP literal and a port (50000 unless given).
 *
 * Two endpoints are equal when they dial the same address: [writtenAsUrl] is how the talosconfig wrote it, not part of
 * the address.
 */
public class TalosEndpoint private constructor(
    public val host: String,
    public val port: Int,
    /**
     * Whether [parse] read it from a URL, `https://host[:port]`. Such an endpoint is dialled like any other, at
     * [port], which is 50000 when the URL names none, not the 443 of https: show the address dialled ([toString]) so
     * that the change is not silent. `talosctl` 1.12 to 1.14 dial such a URL at 443 (it is the form of Omni's
     * endpoints), see "What `talosctl` does that the library does not" in `docs/COMPATIBILITY.md`.
     */
    public val writtenAsUrl: Boolean,
) {
    public constructor(host: String, port: Int = DEFAULT_PORT) : this(host, port, writtenAsUrl = false)

    init {
        require(host.isNotEmpty() && host.none { it.isWhitespace() || it in "/?#@" }) { "invalid Talos endpoint host" }
        require(port in 1..65535) { "invalid Talos endpoint port" }
    }

    /** `https://host:port/`, with brackets around an IPv6 literal. */
    public val baseUrl: String get() = "https://${if (':' in host) "[$host]" else host}:$port/"

    override fun equals(other: Any?): Boolean = other is TalosEndpoint && other.host == host && other.port == port

    override fun hashCode(): Int = host.hashCode() * 31 + port

    /** The address dialled, `host:port`, with brackets around an IPv6 literal. */
    override fun toString(): String = if (':' in host) "[$host]:$port" else "$host:$port"

    public companion object {
        public const val DEFAULT_PORT: Int = 50000

        /**
         * Parses `host`, `host:port`, `[v6]` or `[v6]:port`, the forms a talosconfig's endpoints use, each also as a
         * URL, `https://host[:port]` ([writtenAsUrl]), whose port is 50000 when it names none.
         */
        public fun parse(text: String): TalosEndpoint {
            val trimmed = text.trim()
            val url = trimmed.startsWith(HTTPS)
            val value = trimmed.removePrefix(HTTPS).trimEnd('/')
            require(value.isNotEmpty()) { "empty Talos endpoint" }
            if (value.startsWith("[")) {
                val close = value.indexOf(']')
                require(close > 1) { "invalid Talos endpoint \"$text\"" }
                val rest = value.substring(close + 1)
                val port = if (rest.isEmpty()) DEFAULT_PORT else rest.removePrefix(":").toIntOrNull() ?: invalid(text)
                return TalosEndpoint(value.substring(1, close), port, url)
            }
            return when (value.count { it == ':' }) {
                0 -> TalosEndpoint(value, DEFAULT_PORT, url)
                1 -> TalosEndpoint(value.substringBefore(':'), value.substringAfter(':').toIntOrNull() ?: invalid(text), url)
                else -> TalosEndpoint(value, DEFAULT_PORT, url) // a bare IPv6 literal
            }
        }

        private const val HTTPS = "https://"

        private fun invalid(text: String): Nothing = throw IllegalArgumentException("invalid Talos endpoint \"$text\"")
    }
}
