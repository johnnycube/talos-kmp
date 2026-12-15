package io.github.johnnycube.taloskmp.client

import dev.talos.api.machine.Version
import dev.talos.api.machine.VersionInfo
import dev.talos.api.machine.VersionResponse
import io.github.johnnycube.taloskmp.writes.SendCheck
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * apid's certificate names the node's addresses and `machine.certSANs`. An endpoint it does not name, a load balancer
 * or a port forward at another name for example, fails the hostname check: [TalosException.ServerNameMismatch].
 */
class ServerNameTest {
    private val pki = TestPki()
    private val version = VersionResponse(listOf(Version(version = VersionInfo(tag = "v1"))))
    private val servers = mutableListOf<AutoCloseable>()

    private fun identity(role: String = "os:reader"): TalosIdentity {
        val (keys, certificate) = pki.client(role)
        return TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
    }

    private fun client(vararg endpoints: TalosEndpoint, role: String = "os:reader") =
        TalosClients.create(endpoints.toList(), TestPki.pem(pki.ca), identity(role)) { callTimeout = 5.seconds }

    /** An apid whose certificate names only `apid.example`, dialled at 127.0.0.1. */
    private fun unnamed() = FakeApid(pki, serverIp = null, serverDns = listOf("apid.example")).also { servers += it }

    private fun named() = FakeApid(pki).also { servers += it }

    @AfterTest
    fun stop() = servers.forEach { it.close() }

    @Test
    fun `a certificate that does not name the endpoint is a mismatch with the endpoint`() = runBlocking<Unit> {
        val apid = unnamed()
        apid.answer("/machine.MachineService/Version", version)
        val error = assertFailsWith<TalosException.ServerNameMismatch> { client(apid.endpoint).use { it.version() } }
        assertEquals(apid.endpoint, error.endpoint)
        assertEquals("127.0.0.1", error.endpoint.host)
        assertEquals(listOf("apid.example"), error.certificateNames)
        assertEquals("the certificate of ${apid.endpoint} does not name 127.0.0.1; it names apid.example", error.message)
        assertIs<TalosException.Unavailable>(error)
        assertTrue(apid.requests.isEmpty())
    }

    @Test
    fun `a DNS name the certificate does not have is a mismatch`() = runBlocking<Unit> {
        // localhost may resolve to ::1 before 127.0.0.1, where nothing listens: the mismatch of 127.0.0.1 is then
        // suppressed under that failure, and still the one reported.
        val apid = unnamed()
        apid.answer("/machine.MachineService/Version", version)
        val endpoint = TalosEndpoint("localhost", apid.endpoint.port)
        val error = assertFailsWith<TalosException.ServerNameMismatch> { client(endpoint).use { it.version() } }
        assertEquals(endpoint, error.endpoint)
        assertEquals(listOf("apid.example"), error.certificateNames)
        assertEquals("the certificate of $endpoint does not name localhost; it names apid.example", error.message)
        assertTrue(apid.requests.isEmpty())
    }

    @Test
    fun `a certificate without names says so`() = runBlocking<Unit> {
        val apid = FakeApid(pki, serverIp = null).also { servers += it }
        val error = assertFailsWith<TalosException.ServerNameMismatch> { client(apid.endpoint).use { it.version() } }
        assertEquals(emptyList(), error.certificateNames)
        assertEquals("the certificate of ${apid.endpoint} does not name 127.0.0.1; it names no host", error.message)
    }

    @Test
    fun `an address the certificate names besides is no mismatch`() = runBlocking<Unit> {
        val apid = FakeApid(pki, serverIp = "127.0.0.1", serverDns = listOf("apid.example")).also { servers += it }
        apid.answer("/machine.MachineService/Version", version)
        assertEquals("v1", client(apid.endpoint).use { it.version() }.tag)
    }

    @Test
    fun `a server outside the CA is no mismatch`() = runBlocking<Unit> {
        // The chain is checked first: a certificate of another CA fails as an untrusted server, whatever it names.
        val foreign = FakeApid(TestPki(), clientCa = pki, serverIp = null, serverDns = listOf("apid.example")).also { servers += it }
        val error = assertFailsWith<TalosException.Unavailable> { client(foreign.endpoint).use { it.version() } }
        assertFalse(error is TalosException.ServerNameMismatch, "$error")
    }

    @Test
    fun `a call moves on from a mismatch to the next endpoint`() = runBlocking<Unit> {
        val wrong = unnamed()
        val right = named()
        right.answer("/machine.MachineService/Version", version)
        assertEquals("v1", client(wrong.endpoint, right.endpoint).use { it.version() }.tag)
        assertTrue(wrong.requests.isEmpty())
    }

    @Test
    fun `the mismatch is the failure when no endpoint answers, with the others suppressed`() = runBlocking<Unit> {
        val wrong = unnamed()
        val closed = ServerSocket(0).use { TalosEndpoint("127.0.0.1", it.localPort) }
        for (order in listOf(listOf(wrong.endpoint, closed), listOf(closed, wrong.endpoint))) {
            val error = assertFailsWith<TalosException.ServerNameMismatch> { client(*order.toTypedArray()).use { it.version() } }
            assertEquals(wrong.endpoint, error.endpoint)
            val other = error.suppressedExceptions.single()
            assertTrue(other.message!!.startsWith("cannot reach $closed"), other.message)
        }
    }

    @Test
    fun `a TLS version refused says more than a mismatch`() = runBlocking<Unit> {
        val wrong = unnamed()
        val old = FakeApid(pki, protocols = listOf("TLSv1.2")).also { servers += it }
        for (order in listOf(listOf(wrong.endpoint, old.endpoint), listOf(old.endpoint, wrong.endpoint))) {
            val error = assertFailsWith<TalosException.TlsVersionUnsupported> { client(*order.toTypedArray()).use { it.version() } }
            assertIs<TalosException.ServerNameMismatch>(error.suppressedExceptions.single())
        }
    }

    @Test
    fun `a log stream from an endpoint the certificate does not name is a mismatch`() = runBlocking<Unit> {
        val wrong = unnamed()
        wrong.stream("/machine.MachineService/Logs")
        val error = assertFailsWith<TalosException.Unavailable> { client(wrong.endpoint).use { it.logs("kubelet").toList() } }
        // With assertions on, kotlinx.coroutines copies an exception that leaves a flow, with the one thrown as its cause.
        val thrown = error as? TalosException.ServerNameMismatch ?: error.cause
        assertIs<TalosException.ServerNameMismatch>(thrown)
        assertEquals(wrong.endpoint, thrown.endpoint)
        assertTrue(wrong.requests.isEmpty())
    }

    @Test
    fun `a write moves on from a mismatch, for nothing was sent`() = runBlocking<Unit> {
        val wrong = unnamed()
        val right = named()
        val writes = FakeWrites().also(right::writes)
        client(wrong.endpoint, right.endpoint, role = "os:admin").use { it.writer(SendCheck.Always).reboot("n1") }
        assertEquals(1, writes.received.size)
        assertTrue(wrong.requests.isEmpty())
        // Alone, it is the mismatch: certainly not sent, never an unknown outcome.
        val error = assertFailsWith<TalosException.ServerNameMismatch> {
            client(wrong.endpoint, role = "os:admin").use { it.writer(SendCheck.Always).reboot("n1") }
        }
        assertEquals(wrong.endpoint, error.endpoint)
    }
}
