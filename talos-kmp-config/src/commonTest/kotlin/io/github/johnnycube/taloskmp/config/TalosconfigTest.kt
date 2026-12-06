package io.github.johnnycube.taloskmp.config

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class TalosconfigTest {
    private val keyPem = "-----BEGIN ED25519 PRIVATE KEY-----\nSECRETKEYMATERIAL\n-----END ED25519 PRIVATE KEY-----\n"
    private val certPem = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n"

    private fun b64(text: String) = Base64.encode(text.encodeToByteArray())

    private val yaml = """
        context: homelab
        contexts:
          homelab:
            endpoints:
              - 192.0.2.101
              - 192.0.2.102:50000
            nodes:
              - 192.0.2.111
            ca: ${b64(certPem)}
            crt: ${b64(certPem)}
            key: ${b64(keyPem)}
          other:
            endpoints: [10.0.0.1]
    """.trimIndent()

    @Test
    fun readsContextsAndDecodesTheCredentials() {
        val config = Talosconfig.parse(yaml)
        assertEquals("homelab", config.currentContext)
        val context = config.context()
        assertEquals(listOf("192.0.2.101", "192.0.2.102:50000"), context.endpoints)
        assertEquals(listOf("192.0.2.111"), context.nodes)
        assertEquals(certPem, context.caPem)
        assertEquals(keyPem, context.privateKeyPem)
        assertEquals(null, config.context("other").caPem)
    }

    @Test
    fun neverPrintsTheKey() {
        val config = Talosconfig.parse(yaml)
        assertFalse("SECRETKEYMATERIAL" in config.context().toString())
        assertTrue("<redacted>" in config.context().toString())
        assertFalse("SECRETKEYMATERIAL" in config.toString())
    }

    @Test
    fun choosesTheOnlyContextWhenNoneIsCurrent() {
        val config = Talosconfig.parse("context: \"\"\ncontexts:\n  solo:\n    endpoints: [h]\n")
        assertEquals("solo", config.context().name)
    }

    @Test
    fun reportsMissingContexts() {
        val config = Talosconfig.parse(yaml)
        assertFailsWith<TalosconfigException> { config.context("nope") }
        assertFailsWith<TalosconfigException> { Talosconfig.parse("context: \"\"\ncontexts: {}\n").context() }
    }

    @Test
    fun parserErrorsDoNotQuoteTheInput() {
        val broken = "contexts:\n  x:\n    key: SECRETKEYMATERIAL: [\n"
        val error = assertFailsWith<TalosconfigException> { Talosconfig.parse(broken) }
        assertFalse("SECRETKEYMATERIAL" in error.message.orEmpty())
    }

    @Test
    fun refusesWrongTypesAndBadBase64() {
        assertFailsWith<TalosconfigException> { Talosconfig.parse("- a list") }
        assertFailsWith<TalosconfigException> { Talosconfig.parse("contexts:\n  x:\n    endpoints: 5\n") }
        assertFailsWith<TalosconfigException> { Talosconfig.parse("contexts:\n  x:\n    ca: '%%%'\n") }
        assertFailsWith<TalosconfigException> { Talosconfig.parse("contexts:\n  x:\n    ca: ${b64("not pem")}\n") }
        assertFailsWith<TalosconfigException> { Talosconfig.parse("a: 1\na: 2\n") }
    }

    @Test
    fun refusesAliasesAndHugeInput() {
        assertFailsWith<TalosconfigException> { Talosconfig.parse("a: &x [1]\nb: *x\n") }
        assertFailsWith<TalosconfigException> { Talosconfig.parse("x".repeat(Talosconfig.MAX_SIZE + 1)) }
    }
}
