package io.github.johnnycube.taloskmp.config

import it.krzeminski.snakeyaml.engine.kmp.api.Load
import it.krzeminski.snakeyaml.engine.kmp.api.LoadSettings
import it.krzeminski.snakeyaml.engine.kmp.api.lowlevel.Parse
import it.krzeminski.snakeyaml.engine.kmp.events.CollectionEndEvent
import it.krzeminski.snakeyaml.engine.kmp.events.CollectionStartEvent
import it.krzeminski.snakeyaml.engine.kmp.events.Event
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * A talosconfig file, the client configuration of `talosctl`: named contexts, each with the API endpoints, the
 * default nodes and the client credentials.
 *
 * [toString] never includes key material.
 */
public class Talosconfig(
    /** The context `talosctl` uses when none is named; null or empty when the file sets none. */
    public val currentContext: String?,
    public val contexts: Map<String, TalosContext>,
) {
    /**
     * The context named [name]; when it is null the current context, or the only one when the file names no current one.
     * [currentContext] says whether it does.
     *
     * @throws TalosconfigException when there is no such context, or no name, no current context and not exactly one to
     *   choose.
     */
    public fun context(name: String? = null): TalosContext {
        val wanted = name ?: currentContext?.takeIf { it.isNotEmpty() }
            ?: contexts.keys.singleOrNull()
            ?: throw TalosconfigException("the talosconfig names no current context; choose one of ${contexts.keys.sorted()}")
        return contexts[wanted] ?: throw TalosconfigException("the talosconfig has no context named \"$wanted\"")
    }

    override fun toString(): String = "Talosconfig(currentContext=$currentContext, contexts=${contexts.keys.sorted()})"

    public companion object {
        /** The most characters [parse] takes. Talosconfig files are small: anything larger is refused before parsing. */
        public val MAX_SIZE: Int = 1 shl 20

        /**
         * Parses a talosconfig. The certificates and the key are decoded from base64 to PEM text. Of a context's
         * `auth`, only which methods it names is kept ([TalosContext.signIn]); its `cluster` is kept as it is.
         *
         * @throws TalosconfigException on malformed or deeply nested YAML, a wrong type or bad base64. Messages never quote the input.
         */
        public fun parse(yaml: String): Talosconfig {
            if (yaml.length > MAX_SIZE) throw TalosconfigException("the talosconfig is larger than $MAX_SIZE characters")
            val settings = LoadSettings(
                label = "talosconfig",
                codePointLimit = MAX_SIZE,
                allowDuplicateKeys = false,
                maxAliasesForCollections = 0,
                parseComments = false,
                envConfig = null,
            )
            val root = try {
                checkDepth(Parse(settings).parse(yaml))
                Load(settings).loadOne(yaml)
            } catch (e: Exception) {
                // Parser messages quote the input, which holds a private key: none of it is kept.
                throw TalosconfigException("the talosconfig is not valid YAML")
            }
            val top = root as? Map<*, *> ?: throw TalosconfigException("the talosconfig is not a YAML mapping")
            val contexts = when (val raw = top["contexts"]) {
                null -> emptyMap()
                is Map<*, *> -> raw.entries.associate { (key, value) ->
                    val contextName = key as? String ?: throw TalosconfigException("a context name is not a string")
                    contextName to readContext(contextName, value)
                }
                else -> throw TalosconfigException("contexts is not a mapping")
            }
            return Talosconfig(stringOrNull(top["context"], "context"), contexts)
        }

        /**
         * Refuses a text nested deeper than [MAX_DEPTH]. The parser hands out its [events] one after the other, but loading calls
         * itself for each level, and a few kilobytes of brackets would end in a stack overflow, which no caller expects.
         */
        private fun checkDepth(events: Iterable<Event>) {
            var depth = 0
            for (event in events) {
                if (event is CollectionEndEvent) depth--
                if (event is CollectionStartEvent && ++depth > MAX_DEPTH) throw TalosconfigException("nested too deeply")
            }
        }

        /** A talosconfig has five levels. */
        private const val MAX_DEPTH = 32

        private fun readContext(name: String, value: Any?): TalosContext {
            val map = value as? Map<*, *> ?: throw TalosconfigException("context \"$name\" is not a mapping")
            return TalosContext(
                name = name,
                endpoints = stringList(map["endpoints"], "$name.endpoints"),
                nodes = stringList(map["nodes"], "$name.nodes"),
                caPem = pem(map["ca"], "$name.ca"),
                certificatePem = pem(map["crt"], "$name.crt"),
                privateKeyPem = pem(map["key"], "$name.key"),
                signIn = signIn(map["auth"], "$name.auth"),
                cluster = stringOrNull(map["cluster"], "$name.cluster")?.takeIf { it.isNotEmpty() },
            )
        }

        /**
         * How a context signs in, from the keys of its `auth` mapping alone. The YAML parser loads what is below them,
         * but nothing of it is looked at, kept or shown: the identity of SideroV1 is an e-mail address and basic has a
         * password.
         */
        private fun signIn(value: Any?, field: String): TalosSignIn {
            val auth = when (value) {
                null -> return TalosSignIn.NONE
                is Map<*, *> -> value
                else -> throw TalosconfigException("$field is not a mapping")
            }
            val methods = auth.keys.map { it as? String ?: throw TalosconfigException("$field has a key that is not a string") }
            return when {
                methods.isEmpty() -> TalosSignIn.NONE
                SIDERO_V1 in methods -> TalosSignIn.SIDERO_V1
                BASIC in methods -> TalosSignIn.BASIC
                else -> TalosSignIn.OTHER
            }
        }

        private const val SIDERO_V1 = "siderov1"
        private const val BASIC = "basic"

        private fun stringOrNull(value: Any?, field: String): String? = when (value) {
            null -> null
            is String -> value
            else -> throw TalosconfigException("$field is not a string")
        }

        private fun stringList(value: Any?, field: String): List<String> = when (value) {
            null -> emptyList()
            is List<*> -> value.map { it as? String ?: throw TalosconfigException("$field has an entry that is not a string") }
            else -> throw TalosconfigException("$field is not a list")
        }

        @OptIn(ExperimentalEncodingApi::class)
        private fun pem(value: Any?, field: String): String? {
            val encoded = stringOrNull(value, field)?.filterNot { it.isWhitespace() }?.takeIf { it.isNotEmpty() } ?: return null
            val text = try {
                Base64.decode(encoded).decodeToString(throwOnInvalidSequence = true)
            } catch (e: IllegalArgumentException) {
                throw TalosconfigException("$field is not base64")
            } catch (e: CharacterCodingException) {
                throw TalosconfigException("$field is not base64 of PEM text")
            }
            if ("-----BEGIN " !in text) throw TalosconfigException("$field is not base64 of PEM text")
            return text
        }
    }
}

/**
 * One context of a [Talosconfig].
 *
 * [privateKeyPem] is secret; [toString] leaves it out. Of the context's `auth`, only the kind is kept ([signIn]): no
 * identity, user name or password is ever kept or shown.
 */
public class TalosContext(
    public val name: String,
    /**
     * Addresses `talosctl` connects to, as written: `host`, `host:port` (port 50000 when absent) or a URL,
     * `https://host[:port]` (port 443 when absent).
     */
    public val endpoints: List<String>,
    /** Default target nodes; empty means the endpoint itself answers. */
    public val nodes: List<String>,
    /** The Talos OS CA, PEM. */
    public val caPem: String?,
    /** The client certificate, PEM. */
    public val certificatePem: String?,
    /** The client key, PEM. */
    public val privateKeyPem: String?,
    /**
     * How the context signs in besides a client certificate, from its `auth` key: [TalosSignIn.NONE] for a context
     * without one, which is every context `talosctl gen config` or `talosctl config new` writes.
     */
    public val signIn: TalosSignIn = TalosSignIn.NONE,
    /**
     * The cluster the context names (`cluster`), for a proxy that serves several clusters behind one endpoint, which
     * is what Omni does; null when it names none or an empty one. Not secret.
     */
    public val cluster: String? = null,
) {
    override fun toString(): String =
        "TalosContext(name=$name, endpoints=$endpoints, nodes=$nodes, ca=${caPem != null}, crt=${certificatePem != null}, " +
            "key=${if (privateKeyPem != null) "<redacted>" else "none"}, signIn=$signIn, cluster=$cluster)"
}

/**
 * How a talosconfig context signs in besides, or instead of, a client certificate: the keys of its `auth` mapping.
 * Only the kind; the identity and any user name or password are never kept or shown. A new kind goes last: a minor
 * release may add a constant, so give a `when` an `else`.
 */
public enum class TalosSignIn {
    /** No `auth`, or an empty one: the client certificate alone, the way of a talosconfig `talosctl` makes. */
    NONE,

    /**
     * `auth.siderov1`: requests signed with a key registered through a browser login, the way of Omni. Talos's own
     * apid does not take it. Also when `auth` has other keys besides.
     */
    SIDERO_V1,

    /** `auth.basic`: a user name and password, without `siderov1`. */
    BASIC,

    /**
     * `auth` with keys that are neither `siderov1` nor `basic`, which `talosctl` 1.12 to 1.14 and v1.15.0-rc.0 do not
     * know.
     */
    OTHER,
}

/** A talosconfig that cannot be used. The message never contains input text. */
public class TalosconfigException(message: String) : Exception(message)
