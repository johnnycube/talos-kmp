package io.github.johnnycube.taloskmp.client

import dev.talos.api.machine.Version
import dev.talos.api.machine.VersionInfo
import dev.talos.api.machine.VersionResponse
import kotlinx.coroutines.runBlocking
import java.lang.ref.WeakReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A key given as bytes: the caller overwrites the array after `create`, and the library keeps neither it nor a text. */
class KeyBytesTest {
    private val pki = TestPki()
    private val apids = List(2) { FakeApid(pki) }
    private val certificate = pki.client()
    private val certificatePem = TestPki.pem(certificate.second)
    private val keyPem = TestPki.goEd25519KeyPem(certificate.first)

    private fun create(identity: TalosIdentity, vararg endpoints: TalosEndpoint = arrayOf(apids[0].endpoint)) =
        TalosClients.create(endpoints.toList(), TestPki.pem(pki.ca), identity) { callTimeout = 5.seconds }

    private fun answer() = apids.forEach { apid ->
        apid.answer("/machine.MachineService/Version", VersionResponse(listOf(Version(version = VersionInfo(tag = "v1")))))
    }

    @AfterTest
    fun stop() = apids.forEach(FakeApid::close)

    @Test
    fun `a client works on after the array of its key was overwritten, on new connections too`() = runBlocking<Unit> {
        answer()
        val key = keyPem.toByteArray()
        create(TalosIdentity.Pem(certificatePem, key), apids[0].endpoint, apids[1].endpoint).use { talos ->
            key.fill(0)
            assertEquals("v1", talos.version().tag)
            // The first server goes away: the call needs a new connection, and its handshake the key.
            apids[0].close()
            assertEquals("v1", talos.version().tag)
        }
        val presented = apids[1].requests.single().handshake!!.peerCertificates.first() as java.security.cert.X509Certificate
        assertEquals("O=os:reader", presented.subjectX500Principal.name)
    }

    @Test
    fun `the array is left as the caller gave it`() {
        val key = keyPem.toByteArray()
        create(TalosIdentity.Pem(certificatePem, key)).close()
        assertEquals(keyPem, key.decodeToString())
    }

    @Test
    fun `an identity whose array was overwritten builds no further client and the failure quotes nothing`() {
        val key = keyPem.toByteArray()
        val identity = TalosIdentity.Pem(certificatePem, key)
        create(identity).close()
        key.fill(0)
        val error = assertFailsWith<IllegalArgumentException> { create(identity) }
        assertEquals("the client key is not a supported unencrypted PEM private key", error.message)
        assertNull(error.cause)
    }

    @Test
    fun `every form of key is read from bytes as from text`() = runBlocking<Unit> {
        answer()
        val newer = TestPki(p384 = true)
        // What talosctl up to 1.14 writes (its own label), the standard label for the same content, and an EC key.
        val relabelled = keyPem.replace("ED25519 PRIVATE KEY", "PRIVATE KEY")
        for (pem in listOf(keyPem, relabelled, "# a comment, ü\n$keyPem")) {
            assertEquals("v1", create(TalosIdentity.Pem(certificatePem, pem.toByteArray())).use { it.version() }.tag)
            assertEquals("v1", create(TalosIdentity.Pem(certificatePem, pem)).use { it.version() }.tag)
        }
        val (keys, ecCertificate) = newer.client()
        FakeApid(newer).use { apid ->
            apid.answer("/machine.MachineService/Version", VersionResponse(listOf(Version(version = VersionInfo(tag = "v1.15")))))
            val identity = TalosIdentity.Pem(TestPki.pem(ecCertificate), TestPki.pem(keys).toByteArray())
            val talos = TalosClients.create(listOf(apid.endpoint), TestPki.pem(newer.ca), identity) { callTimeout = 5.seconds }
            assertEquals("v1.15", talos.use { it.version() }.tag)
        }
    }

    @Test
    fun `neither the array nor the identity is reachable from the client`() = runBlocking<Unit> {
        answer()
        lateinit var key: WeakReference<ByteArray>
        lateinit var identity: WeakReference<TalosIdentity>

        fun build(): TalosClient {
            val bytes = keyPem.toByteArray()
            val pem = TalosIdentity.Pem(certificatePem, bytes)
            key = WeakReference(bytes)
            identity = WeakReference(pem)
            return create(pem)
        }
        build().use { talos ->
            val deadline = System.nanoTime() + 5_000_000_000
            while ((key.get() != null || identity.get() != null) && System.nanoTime() < deadline) {
                System.gc()
                Thread.sleep(20)
            }
            assertNull(key.get(), "the array")
            assertNull(identity.get(), "the identity")
            assertEquals("v1", talos.version().tag)
        }
    }

    @Test
    fun `an identity never shows its key`() {
        val text = TalosIdentity.Pem(certificatePem, keyPem.toByteArray()).toString()
        assertEquals("TalosIdentity.Pem(key=<redacted>)", text)
        assertTrue(TalosIdentity.Pem(certificatePem, keyPem).toString() == text)
    }
}
