package io.github.johnnycube.taloskmp.config

import it.krzeminski.snakeyaml.engine.kmp.api.Load
import it.krzeminski.snakeyaml.engine.kmp.api.LoadSettings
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
     * The context named [name], or the current context when [name] is null.
     *
     * @throws TalosconfigException when there is no such context, or no name and no current context.
     */
    public fun context(name: String? = null): TalosContext {
        val wanted = name ?: currentContext?.takeIf { it.isNotEmpty() }
            ?: contexts.keys.singleOrNull()
            ?: throw TalosconfigException("the talosconfig names no current context; choose one of ${contexts.keys.sorted()}")
        return contexts[wanted] ?: throw TalosconfigException("the talosconfig has no context named \"$wanted\"")
    }

    override fun toString(): String = "Talosconfig(currentContext=$currentContext, contexts=${contexts.keys.sorted()})"

    public companion object {
        /** Talosconfig files are small: anything larger is refused before parsing. */
        public const val MAX_SIZE: Int = 1 shl 20

        /**
         * Parses a talosconfig. The certificates and the key are decoded from base64 to PEM text.
         *
         * @throws TalosconfigException on malformed YAML, a wrong type or bad base64. Messages never quote the input.
         */
        public fun parse(yaml: String): Talosconfig {
            if (yaml.length > MAX_SIZE) throw TalosconfigException("the talosconfig is larger than $MAX_SIZE characters")
            val root = try {
                Load(
                    LoadSettings(
                        label = "talosconfig",
                        codePointLimit = MAX_SIZE,
                        allowDuplicateKeys = false,
                        maxAliasesForCollections = 0,
                        parseComments = false,
                        envConfig = null,
                    ),
                ).loadOne(yaml)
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

        private fun readContext(name: String, value: Any?): TalosContext {
            val map = value as? Map<*, *> ?: throw TalosconfigException("context \"$name\" is not a mapping")
            return TalosContext(
                name = name,
                endpoints = stringList(map["endpoints"], "$name.endpoints"),
                nodes = stringList(map["nodes"], "$name.nodes"),
                caPem = pem(map["ca"], "$name.ca"),
                certificatePem = pem(map["crt"], "$name.crt"),
                privateKeyPem = pem(map["key"], "$name.key"),
            )
        }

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
 * [privateKeyPem] is secret; [toString] leaves it out.
 */
public class TalosContext(
    public val name: String,
    /** Addresses `talosctl` connects to, as `host` or `host:port` (port 50000 when absent). */
    public val endpoints: List<String>,
    /** Default target nodes; empty means the endpoint itself answers. */
    public val nodes: List<String>,
    /** The Talos OS CA, PEM. */
    public val caPem: String?,
    /** The client certificate, PEM. */
    public val certificatePem: String?,
    /** The client key, PEM. */
    public val privateKeyPem: String?,
) {
    override fun toString(): String =
        "TalosContext(name=$name, endpoints=$endpoints, nodes=$nodes, ca=${caPem != null}, crt=${certificatePem != null}, " +
            "key=${if (privateKeyPem != null) "<redacted>" else "none"})"
}

/** A talosconfig that cannot be used. The message never contains input text. */
public class TalosconfigException(message: String) : Exception(message)
