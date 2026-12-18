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
    fun deepNestingIsRefusedBeforeItOverflowsTheStack() {
        val depth = 5000
        val blocks = (0 until 1000).joinToString("\n") { " ".repeat(it) + "a:" }
        val nested = listOf(
            "[".repeat(depth) + "]".repeat(depth),
            "{a: ".repeat(depth) + "}".repeat(depth),
            "- ".repeat(depth) + "a",
            blocks,
            // Below `auth` nothing is looked at, but the parser reads it.
            "contexts:\n  c:\n    auth: " + "[".repeat(depth) + "]".repeat(depth),
            // Without an end, too.
            "[".repeat(depth),
        )
        for ((index, text) in nested.withIndex()) {
            val error = assertFailsWith<TalosconfigException>("case $index") { Talosconfig.parse(text) }
            assertEquals("the talosconfig is not valid YAML", error.message, "case $index")
        }
        // What a later Talos may nest is well within it, and many contexts are not depth.
        val deep = "[".repeat(20) + "]".repeat(20)
        val many = (1..500).joinToString("") { "  c$it:\n    endpoints: [h]\n" }
        assertEquals(501, Talosconfig.parse("contexts:\n$many  last:\n    later: $deep\n").contexts.size)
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

    // The shape of an Omni talosconfig: no CA, certificate or key; a SideroV1 identity and the cluster Omni routes to.
    private val omni = """
        context: omni
        contexts:
          omni:
            endpoints:
              - https://omni.example
            auth:
              siderov1:
                identity: someone.secret@example.com
            cluster: prod-1
          direct:
            endpoints: [10.0.0.1]
            ca: ${b64(certPem)}
            crt: ${b64(certPem)}
            key: ${b64(keyPem)}
    """.trimIndent()

    @Test
    fun readsHowAContextSignsInAndItsCluster() {
        val config = Talosconfig.parse(omni)
        val context = config.context("omni")
        assertEquals(TalosSignIn.SIDERO_V1, context.signIn)
        assertEquals("prod-1", context.cluster)
        assertEquals(listOf("https://omni.example"), context.endpoints)
        assertEquals(null, context.caPem)
        val direct = config.context("direct")
        assertEquals(TalosSignIn.NONE, direct.signIn)
        assertEquals(null, direct.cluster)
    }

    @Test
    fun tellsBasicAndOtherSignInsApart() {
        fun signIn(auth: String) = Talosconfig.parse("contexts:\n  x:\n    auth:\n$auth").context("x").signIn
        assertEquals(TalosSignIn.BASIC, signIn("      basic:\n        username: u\n        password: p\n"))
        assertEquals(TalosSignIn.OTHER, signIn("      oidc:\n        token: t\n"))
        // A method written without a value is still that method.
        assertEquals(TalosSignIn.SIDERO_V1, signIn("      siderov1:\n"))
        // Both: SideroV1 decides, the way of Omni.
        assertEquals(TalosSignIn.SIDERO_V1, signIn("      basic:\n        username: u\n      siderov1:\n        identity: i\n"))
        assertEquals(TalosSignIn.SIDERO_V1, signIn("      siderov1:\n        identity: i\n      other: 1\n"))
        assertEquals(TalosSignIn.NONE, Talosconfig.parse("contexts:\n  x:\n    auth: {}\n").context("x").signIn)
        assertEquals(TalosSignIn.NONE, Talosconfig.parse("contexts:\n  x:\n    auth:\n").context("x").signIn)
        assertEquals(null, Talosconfig.parse("contexts:\n  x:\n    cluster: ''\n").context("x").cluster)
    }

    @Test
    fun neverShowsTheIdentityOrAPassword() {
        val context = Talosconfig.parse(omni).context("omni")
        val text = context.toString()
        assertTrue("SIDERO_V1" in text, text)
        assertTrue("prod-1" in text, text)
        assertFalse("someone.secret" in text, text)
        val basic = Talosconfig.parse(
            "contexts:\n  x:\n    auth:\n      basic:\n        username: admin-user\n        password: hunter2-secret\n",
        )
        assertFalse("hunter2-secret" in basic.toString() + basic.context("x").toString())
        assertFalse("admin-user" in basic.context("x").toString())
    }

    @Test
    fun errorsAboutSignInNameTheFieldOnly() {
        val secret = "someone.secret@example.com"
        val cases = listOf(
            // Not a mapping.
            "contexts:\n  x:\n    auth: $secret\n",
            "contexts:\n  x:\n    auth: [$secret]\n",
            // A cluster that is not a string.
            "contexts:\n  x:\n    auth:\n      siderov1:\n        identity: $secret\n    cluster: [a]\n",
            // Broken YAML right after the identity.
            "contexts:\n  x:\n    auth:\n      siderov1:\n        identity: $secret: [\n",
            // A key that is not a string, which the parser takes: a number (a sequence as a key it refuses as YAML).
            "contexts:\n  x:\n    auth:\n      987654321: $secret\n",
            // A cluster that is a mapping with the secret in it.
            "contexts:\n  x:\n    cluster: {name: $secret}\n",
        )
        for (yaml in cases) {
            val error = assertFailsWith<TalosconfigException>(yaml) { Talosconfig.parse(yaml) }
            assertFalse(secret in error.message.orEmpty(), error.message)
            assertFalse("987654321" in error.message.orEmpty(), error.message)
            assertFalse("someone" in error.toString(), error.toString())
        }
        assertEquals("x.auth is not a mapping", assertFailsWith<TalosconfigException> { Talosconfig.parse(cases[0]) }.message)
        assertEquals("x.cluster is not a string", assertFailsWith<TalosconfigException> { Talosconfig.parse(cases[2]) }.message)
        assertEquals("the talosconfig is not valid YAML", assertFailsWith<TalosconfigException> { Talosconfig.parse(cases[3]) }.message)
        assertEquals(
            "x.auth has a key that is not a string",
            assertFailsWith<TalosconfigException> { Talosconfig.parse(cases[4]) }.message,
        )
        assertEquals("x.cluster is not a string", assertFailsWith<TalosconfigException> { Talosconfig.parse(cases[5]) }.message)
    }

    @Test
    fun aContextBuiltWithoutSignInHasNone() {
        val context = TalosContext("c", listOf("h"), emptyList(), certPem, certPem, keyPem)
        assertEquals(TalosSignIn.NONE, context.signIn)
        assertEquals(null, context.cluster)
    }

    @Test
    fun refusesAliasesAndHugeInput() {
        assertFailsWith<TalosconfigException> { Talosconfig.parse("a: &x [1]\nb: *x\n") }
        assertFailsWith<TalosconfigException> { Talosconfig.parse("x".repeat(Talosconfig.MAX_SIZE + 1)) }
    }
}
