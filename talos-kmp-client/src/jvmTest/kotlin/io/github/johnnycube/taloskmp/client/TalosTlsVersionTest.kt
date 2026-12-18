package io.github.johnnycube.taloskmp.client

import dev.talos.api.machine.Version
import dev.talos.api.machine.VersionInfo
import dev.talos.api.machine.VersionResponse
import io.github.johnnycube.taloskmp.writes.SendCheck
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.TlsVersion
import org.bouncycastle.tls.AlertDescription
import org.bouncycastle.tls.TlsFatalAlertReceived
import java.io.DataInputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** TLS 1.3 is the only version the client speaks. */
class TalosTlsVersionTest {
    private val pki = TestPki()
    private val clientPair = pki.client()
    private val identity = TalosIdentity.Pem(TestPki.pem(clientPair.second), TestPki.goEd25519KeyPem(clientPair.first))
    private val version = VersionResponse(listOf(Version(version = VersionInfo(tag = "v1"))))
    private val servers = mutableListOf<AutoCloseable>()

    private fun client(vararg endpoints: TalosEndpoint) =
        TalosClients.create(endpoints.toList(), TestPki.pem(pki.ca), identity) { callTimeout = 5.seconds }

    private val admin = pki.client("os:admin").let { (keys, certificate) ->
        TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
    }

    /**
     * A client whose calls to the first of [endpoints] fail with a `protocol_version` alert after their request went out
     * and was answered: what a handshake failure never is, but a peer could send at any time. The tests need it for what
     * it must not become. Calls to the other endpoints go through.
     */
    private fun versionAlertAfterSending(vararg endpoints: TalosEndpoint) = TalosClients.create(
        endpoints.toList(),
        TestPki.pem(pki.ca),
        admin,
        5.seconds,
        5.seconds,
        GrpcTalosClient.DEFAULT_MAX_LOG_STREAMS,
        keepalive = null,
        afterReached = Interceptor { chain ->
            val response = chain.proceed(chain.request())
            if (chain.request().url.port != endpoints.first().port) return@Interceptor response
            response.close()
            throw TlsFatalAlertReceived(AlertDescription.protocol_version)
        },
    )

    private fun apid(protocols: List<String>? = null) = FakeApid(pki, protocols = protocols).also { servers += it }

    @AfterTest
    fun stop() = servers.forEach { it.close() }

    @Test
    fun `the client offers TLS 1_3 alone`() = runBlocking<Unit> {
        ServerSocket(0).use { server ->
            val hello = CompletableFuture<ByteArray>()
            thread(isDaemon = true) {
                server.accept().use { socket ->
                    val input = DataInputStream(socket.getInputStream())
                    val header = ByteArray(5).also(input::readFully)
                    val body = ByteArray(ByteBuffer.wrap(header, 3, 2).short.toInt() and 0xffff).also(input::readFully)
                    hello.complete(header + body)
                }
            }
            assertFailsWith<TalosException.Unavailable> { client(TalosEndpoint("127.0.0.1", server.localPort)).use { it.version() } }
            val offer = ClientHello.parse(hello.get(5, TimeUnit.SECONDS))
            assertEquals(listOf(0x0304), offer.versions, "supported_versions")
            // TLS_AES_128_GCM_SHA256, TLS_AES_256_GCM_SHA384, TLS_CHACHA20_POLY1305_SHA256 (RFC 8446, B.4): Go's.
            assertEquals(listOf(0x1301, 0x1302, 0x1303), offer.cipherSuites, "cipher suites")
        }
    }

    @Test
    fun `a TLS 1_3 server is spoken to in TLS 1_3`() = runBlocking<Unit> {
        val apid = apid()
        apid.answer("/machine.MachineService/Version", version)
        assertEquals("v1", client(apid.endpoint).use { it.version() }.tag)
        assertEquals(TlsVersion.TLS_1_3, apid.requests.single().handshake?.tlsVersion)
    }

    @Test
    fun `a server that speaks only TLS 1_2 is refused`() = runBlocking<Unit> {
        // Bouncy Castle's server, as FakeApid is otherwise: it would complete the handshake with a client that also
        // offers TLS 1.2.
        val apid = apid(protocols = listOf("TLSv1.2"))
        apid.answer("/machine.MachineService/Version", version)
        val error = assertFailsWith<TalosException.TlsVersionUnsupported> { client(apid.endpoint).use { it.version() } }
        assertEquals(apid.endpoint, error.endpoint)
        assertEquals("${apid.endpoint} does not speak TLS 1.3, the only version this client accepts", error.message)
        assertTrue(apid.requests.isEmpty())
    }

    @Test
    fun `a log stream from a server that speaks only TLS 1_2 is refused`() = runBlocking<Unit> {
        val apid = apid(protocols = listOf("TLSv1.2"))
        apid.stream("/machine.MachineService/Logs")
        assertFailsWith<TalosException.TlsVersionUnsupported> { client(apid.endpoint).use { it.logs("kubelet").toList() } }
        assertTrue(apid.requests.isEmpty())
    }

    @Test
    fun `a server of the JDK that speaks only TLS 1_2 is refused`() = runBlocking<Unit> {
        Tls12Server().use { server ->
            assertFailsWith<TalosException.TlsVersionUnsupported> { client(server.endpoint).use { it.version() } }
            assertTrue(server.failure.get(5, TimeUnit.SECONDS).isNotEmpty(), "the server saw no handshake")
        }
    }

    @Test
    fun `a call moves on from a TLS 1_2 endpoint to one that speaks TLS 1_3`() = runBlocking<Unit> {
        val old = apid(protocols = listOf("TLSv1.2"))
        val current = apid()
        current.answer("/machine.MachineService/Version", version)
        assertEquals("v1", client(old.endpoint, current.endpoint).use { it.version() }.tag)
    }

    @Test
    fun `the TLS version is the failure when no endpoint answers`() = runBlocking<Unit> {
        val old = apid(protocols = listOf("TLSv1.2"))
        val closed = ServerSocket(0).use { TalosEndpoint("127.0.0.1", it.localPort) }
        // In both orders: an endpoint that is out of reach says less than one that speaks the wrong TLS.
        assertFailsWith<TalosException.TlsVersionUnsupported> { client(old.endpoint, closed).use { it.version() } }
        val second = assertFailsWith<TalosException.TlsVersionUnsupported> { client(closed, old.endpoint).use { it.version() } }
        assertEquals(old.endpoint, second.endpoint, "the one to fix, not the first or the last tried")
    }

    @Test
    fun `the failures of the other endpoints come with the TLS version`() = runBlocking<Unit> {
        val old = apid(protocols = listOf("TLSv1.2"))
        // An endpoint whose certificate the client does not trust: that must not hide behind the TLS version.
        val foreign = FakeApid(TestPki()).also { servers += it }
        foreign.stream("/machine.MachineService/Logs")
        for (order in listOf(listOf(foreign.endpoint, old.endpoint), listOf(old.endpoint, foreign.endpoint))) {
            val unary = assertFailsWith<TalosException.TlsVersionUnsupported> { client(*order.toTypedArray()).use { it.version() } }
            val stream = assertFailsWith<TalosException.TlsVersionUnsupported> {
                client(*order.toTypedArray()).use { it.logs("kubelet").toList() }
            }
            for (error in listOf(unary, stream)) {
                // With assertions on, kotlinx.coroutines copies an exception that leaves a flow (stack trace
                // recovery), with the one thrown as its cause; the suppressed ones are on that.
                val thrown = error.cause as? TalosException.TlsVersionUnsupported ?: error
                val other = thrown.suppressedExceptions.single()
                assertTrue(other is TalosException.Unavailable && other !is TalosException.TlsVersionUnsupported, "$other")
                assertTrue(other.message!!.startsWith("cannot reach ${foreign.endpoint}"), other.message)
            }
        }
    }

    @Test
    fun `a write moves on from a TLS 1_2 endpoint, which got nothing, to one that speaks TLS 1_3`() = runBlocking<Unit> {
        val old = apid(protocols = listOf("TLSv1.2"))
        old.writes(FakeWrites())
        val current = apid()
        val writes = FakeWrites().also(current::writes)
        val accepted = TalosClients.create(listOf(old.endpoint, current.endpoint), TestPki.pem(pki.ca), admin) { callTimeout = 5.seconds }
            .use { it.writer(SendCheck.Always).reboot("n1") }
        assertEquals(writes.received.single().actorId, accepted.actorId)
        assertTrue(old.requests.isEmpty())
        assertEquals(1, current.requests.size)
    }

    @Test
    fun `a version alert after the request went out is not TlsVersionUnsupported`() = runBlocking<Unit> {
        val apid = apid()
        apid.answer("/machine.MachineService/Version", version)
        val error = assertFailsWith<TalosException.Unavailable> { versionAlertAfterSending(apid.endpoint).use { it.version() } }
        assertFalse(error is TalosException.TlsVersionUnsupported, "$error")
        assertEquals(1, apid.requests.size)
    }

    @Test
    fun `a write with a version alert after its request went out is an unknown outcome and goes nowhere else`() = runBlocking<Unit> {
        val apid = apid()
        val reached = FakeWrites().also(apid::writes)
        val next = apid()
        val elsewhere = FakeWrites().also(next::writes)
        val unknown = assertFailsWith<TalosException.UnknownOutcome> {
            versionAlertAfterSending(apid.endpoint, next.endpoint).use { it.writer(SendCheck.Always).reboot("n1") }
        }
        assertNull(unknown.status)
        assertFalse(unknown.cause is TalosException.TlsVersionUnsupported, "${unknown.cause}")
        assertEquals(1, reached.received.size)
        assertTrue(next.requests.isEmpty() && elsewhere.received.isEmpty(), "no other endpoint was asked")
    }

    /** A TLS 1.2 server of the JDK's own provider (SunJSSE), with an ECDSA key. */
    private inner class Tls12Server : AutoCloseable {
        private val server: SSLServerSocket
        val failure = CompletableFuture<String>()

        init {
            val (keys, certificate) = pki.client(keys = TestPki.p256())
            val store = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry("server", keys.private, CharArray(0), arrayOf(certificate))
            }
            val keyManagers = KeyManagerFactory.getInstance("SunX509").apply { init(store, CharArray(0)) }.keyManagers
            val context = SSLContext.getInstance("TLS", "SunJSSE").apply { init(keyManagers, null, SecureRandom()) }
            server = context.serverSocketFactory.createServerSocket(0) as SSLServerSocket
            server.enabledProtocols = arrayOf("TLSv1.2")
            thread(isDaemon = true) {
                try {
                    (server.accept() as SSLSocket).use { socket ->
                        socket.startHandshake()
                        failure.complete("")
                    }
                } catch (e: Exception) {
                    failure.complete(e.toString())
                }
            }
        }

        val endpoint: TalosEndpoint get() = TalosEndpoint("127.0.0.1", server.localPort)

        override fun close() = server.close()
    }

    /** What a TLS ClientHello offers: the versions of its supported_versions extension, and the cipher suites. */
    private class ClientHello(val versions: List<Int>, val cipherSuites: List<Int>) {
        companion object {
            fun parse(record: ByteArray): ClientHello {
                val buffer = ByteBuffer.wrap(record)
                assertEquals(22, buffer.get().toInt(), "a handshake record")
                buffer.position(5)
                assertEquals(1, buffer.get().toInt(), "a ClientHello")
                buffer.position(buffer.position() + 3 + 2 + 32)
                buffer.skip(buffer.get().toInt() and 0xff)
                val suites = List((buffer.short.toInt() and 0xffff) / 2) { buffer.short.toInt() and 0xffff }
                buffer.skip(buffer.get().toInt() and 0xff)
                val extensionsLength = buffer.short.toInt() and 0xffff
                val end = buffer.position() + extensionsLength
                var versions = emptyList<Int>()
                while (buffer.position() < end) {
                    val type = buffer.short.toInt() and 0xffff
                    val length = buffer.short.toInt() and 0xffff
                    val next = buffer.position() + length
                    if (type == SUPPORTED_VERSIONS) {
                        versions = List((buffer.get().toInt() and 0xff) / 2) { buffer.short.toInt() and 0xffff }
                    }
                    buffer.position(next)
                }
                return ClientHello(versions, suites)
            }

            private fun ByteBuffer.skip(bytes: Int) {
                position(position() + bytes)
            }
        }
    }

    private companion object {
        const val SUPPORTED_VERSIONS = 43
    }
}
