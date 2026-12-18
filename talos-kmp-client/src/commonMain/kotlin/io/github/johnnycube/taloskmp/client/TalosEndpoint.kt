package io.github.johnnycube.taloskmp.client

/**
 * An address of the Talos API: a host name or IP literal and a port (50000 unless given; 443 for a URL that names
 * none, see [parse]).
 *
 * A name has ASCII letters, digits, `.`, `-` and `_`; one of another script is given in its `xn--` form. An IPv6 literal has
 * hex digits, `:` and `.`, without brackets and without a zone (`fe80::1%eth0` is refused). Anything else could be dialled as
 * another host than this endpoint names, so it is an `IllegalArgumentException`.
 *
 * Two endpoints are equal when they dial the same address: [writtenAsUrl] is how the talosconfig wrote it, not part of
 * the address.
 */
public class TalosEndpoint private constructor(
    public val host: String,
    public val port: Int,
    /**
     * Whether [parse] read it from a URL, `https://host[:port]`. Such an endpoint is dialled at [port], which is 443
     * when the URL names none, as `talosctl` 1.12 to 1.14 and v1.15.0-rc.0 dial it (see "What `talosctl` does" in
     * `docs/COMPATIBILITY.md`); a plain `host` is dialled at 50000. Show the address dialled ([toString]), so that
     * neither port is a surprise. The connection is the same either way: mutual TLS with the context's CA alone.
     */
    public val writtenAsUrl: Boolean,
) {
    public constructor(host: String, port: Int = DEFAULT_PORT) : this(host, port, writtenAsUrl = false)

    init {
        val allowed = if (':' in host) ADDRESS_CHARACTERS else NAME_CHARACTERS
        require(host.isNotEmpty() && host.all { it in allowed }) { "invalid Talos endpoint host" }
        require(port in 1..65535) { "invalid Talos endpoint port" }
    }

    /** `https://host:port/`, with brackets around an IPv6 literal. */
    internal val baseUrl: String get() = "https://${if (':' in host) "[$host]" else host}:$port/"

    override fun equals(other: Any?): Boolean = other is TalosEndpoint && other.host == host && other.port == port

    override fun hashCode(): Int = host.hashCode() * 31 + port

    /** The address dialled, `host:port`, with brackets around an IPv6 literal. */
    override fun toString(): String = if (':' in host) "[$host]:$port" else "$host:$port"

    public companion object {
        public const val DEFAULT_PORT: Int = 50000

        /**
         * Parses `host`, `host:port`, `[v6]` or `[v6]:port`, the forms a talosconfig's endpoints use, each also as a
         * URL, `https://host[:port]` ([writtenAsUrl]). As in `talosctl`, a port that is not given is 443 in a URL and
         * [DEFAULT_PORT], 50000, otherwise. A port is ASCII digits alone, after a colon: `[::1]443` and `host:+443` are
         * refused.
         *
         * @throws IllegalArgumentException for anything else.
         */
        public fun parse(text: String): TalosEndpoint {
            val trimmed = text.trim()
            val url = trimmed.startsWith(HTTPS)
            val value = trimmed.removePrefix(HTTPS).trimEnd('/')
            val defaultPort = if (url) URL_DEFAULT_PORT else DEFAULT_PORT
            require(value.isNotEmpty()) { "empty Talos endpoint" }
            if (value.startsWith("[")) {
                val close = value.indexOf(']')
                require(close > 1) { "invalid Talos endpoint \"$text\"" }
                val rest = value.substring(close + 1)
                if (rest.isNotEmpty() && rest[0] != ':') invalid(text)
                val port = if (rest.isEmpty()) defaultPort else port(rest.drop(1), text)
                return TalosEndpoint(value.substring(1, close), port, url)
            }
            return when (value.count { it == ':' }) {
                0 -> TalosEndpoint(value, defaultPort, url)
                1 -> TalosEndpoint(value.substringBefore(':'), port(value.substringAfter(':'), text), url)
                else -> TalosEndpoint(value, defaultPort, url) // a bare IPv6 literal
            }
        }

        private const val HTTPS = "https://"
        private val NAME_CHARACTERS = (('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf('.', '-', '_')).toSet()
        private val ADDRESS_CHARACTERS = (('a'..'f') + ('A'..'F') + ('0'..'9') + listOf(':', '.')).toSet()

        /** The port of a URL endpoint that names none: https's, as `talosctl` dials it. */
        private const val URL_DEFAULT_PORT = 443

        /** [digits] as a number; [String.toIntOrNull] alone also takes a sign and the digits of other scripts. */
        private fun port(digits: String, text: String): Int =
            digits.takeIf { all -> all.all { it in '0'..'9' } }?.toIntOrNull() ?: invalid(text)

        private fun invalid(text: String): Nothing = throw IllegalArgumentException("invalid Talos endpoint \"$text\"")
    }
}
