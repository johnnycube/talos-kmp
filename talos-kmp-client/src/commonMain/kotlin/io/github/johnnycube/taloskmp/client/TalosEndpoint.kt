package io.github.johnnycube.taloskmp.client

/** An address of the Talos API: a host name or IP literal and a port (50000 unless given). */
public class TalosEndpoint(public val host: String, public val port: Int = DEFAULT_PORT) {
    init {
        require(host.isNotEmpty() && host.none { it.isWhitespace() || it in "/?#@" }) { "invalid Talos endpoint host" }
        require(port in 1..65535) { "invalid Talos endpoint port" }
    }

    /** `https://host:port/`, with brackets around an IPv6 literal. */
    public val baseUrl: String get() = "https://${if (':' in host) "[$host]" else host}:$port/"

    override fun equals(other: Any?): Boolean = other is TalosEndpoint && other.host == host && other.port == port

    override fun hashCode(): Int = host.hashCode() * 31 + port

    override fun toString(): String = if (':' in host) "[$host]:$port" else "$host:$port"

    public companion object {
        public const val DEFAULT_PORT: Int = 50000

        /** Parses `host`, `host:port`, `[v6]` or `[v6]:port`, the forms a talosconfig's endpoints use. */
        public fun parse(text: String): TalosEndpoint {
            val value = text.trim().removePrefix("https://").trimEnd('/')
            require(value.isNotEmpty()) { "empty Talos endpoint" }
            if (value.startsWith("[")) {
                val close = value.indexOf(']')
                require(close > 1) { "invalid Talos endpoint \"$text\"" }
                val rest = value.substring(close + 1)
                val port = if (rest.isEmpty()) DEFAULT_PORT else rest.removePrefix(":").toIntOrNull() ?: invalid(text)
                return TalosEndpoint(value.substring(1, close), port)
            }
            return when (value.count { it == ':' }) {
                0 -> TalosEndpoint(value)
                1 -> TalosEndpoint(value.substringBefore(':'), value.substringAfter(':').toIntOrNull() ?: invalid(text))
                else -> TalosEndpoint(value) // a bare IPv6 literal
            }
        }

        private fun invalid(text: String): Nothing = throw IllegalArgumentException("invalid Talos endpoint \"$text\"")
    }
}
