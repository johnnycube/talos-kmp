package io.github.johnnycube.taloskmp.client

import dev.talos.api.common.Metadata
import dev.talos.api.machine.Reboot
import dev.talos.api.machine.RebootRequest
import dev.talos.api.machine.RebootResponse
import dev.talos.api.machine.ShutdownRequest
import dev.talos.api.machine.UpgradeRequest
import dev.talos.api.machine.UpgradeResponse
import io.github.johnnycube.taloskmp.writes.RebootMode
import io.github.johnnycube.taloskmp.writes.SendCheck
import io.github.johnnycube.taloskmp.writes.WriteAccepted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class TalosWriteTest {
    private val pki = TestPki()
    private val apid = FakeApid(pki)
    private val other = FakeApid(pki)

    private fun identity(role: String): TalosIdentity {
        val (keys, certificate) = pki.client(role)
        return TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
    }

    private fun client(
        vararg endpoints: TalosEndpoint = arrayOf(apid.endpoint),
        role: String = "os:admin",
        callTimeout: Duration = 5.seconds,
    ) = TalosClients.create(endpoints.toList(), TestPki.pem(pki.ca), identity(role)) { this.callTimeout = callTimeout }

    @AfterTest
    fun stop() {
        apid.close()
        other.close()
    }

    @Test
    fun `reboot goes to the named node with its mode and returns the actor id`() = runBlocking<Unit> {
        val writes = FakeWrites().also(apid::writes)
        val (default, powercycle) = client().use { talos ->
            talos.writer(SendCheck.Always).reboot("192.0.2.111") to
                talos.writer(SendCheck.Always).reboot("192.0.2.111", RebootMode.POWERCYCLE)
        }

        val (first, second) = writes.received.toList()
        assertEquals(FakeWrites.REBOOT, first.method)
        assertEquals("192.0.2.111", first.node)
        assertEquals(RebootRequest(mode = RebootRequest.Mode.DEFAULT), first.request)
        assertEquals(RebootRequest(mode = RebootRequest.Mode.POWERCYCLE), second.request)
        assertEquals(WriteAccepted(first.actorId!!, ""), default)
        assertEquals(WriteAccepted(second.actorId!!, ""), powercycle)
        assertEquals(2, apid.requests.size)
    }

    @Test
    fun `shutdown sends force as given`() = runBlocking<Unit> {
        val writes = FakeWrites().also(apid::writes)
        val accepted = client().use { talos ->
            talos.writer(SendCheck.Always).shutdown("n1")
            talos.writer(SendCheck.Always).shutdown("n1", force = true)
        }

        assertEquals(listOf(ShutdownRequest(force = false), ShutdownRequest(force = true)), writes.received.map { it.request })
        assertEquals(writes.received.last().actorId, accepted.actorId)
    }

    @Test
    fun `upgrade sends image stage force and reboot mode and returns the ack`() = runBlocking<Unit> {
        val writes = FakeWrites().also(apid::writes)
        val image = "ghcr.io/siderolabs/installer:v1.14.7"
        val accepted = client().use { talos ->
            talos.writer(SendCheck.Always).upgrade("n1", image)
            talos.writer(SendCheck.Always).upgrade("n1", image, stage = true, force = true, rebootMode = RebootMode.POWERCYCLE)
        }

        assertEquals(
            listOf(
                UpgradeRequest(image = image),
                UpgradeRequest(image = image, stage = true, force = true, reboot_mode = UpgradeRequest.RebootMode.POWERCYCLE),
            ),
            writes.received.map { it.request },
        )
        assertTrue(
            writes.received.none {
                (it.request as UpgradeRequest).preserve
            },
            "preserve, which skips the etcd checks too, is never set",
        )
        assertEquals(WriteAccepted(writes.received.last().actorId!!, "Upgrade request received"), accepted)
    }

    @Test
    fun `each role may make the writes Talos allows it`() = runBlocking<Unit> {
        apid.writes(FakeWrites())
        val image = "ghcr.io/siderolabs/installer:v1.14.7"
        suspend fun outcomes(role: String) = client(role = role).use { talos ->
            listOf(
                runCatching { talos.writer(SendCheck.Always).reboot("n1") },
                runCatching { talos.writer(SendCheck.Always).shutdown("n1") },
                runCatching { talos.writer(SendCheck.Always).upgrade("n1", image) },
            ).map { result -> result.exceptionOrNull()?.let { it::class.simpleName } ?: "accepted" }
        }

        assertEquals(List(3) { "PermissionDenied" }, outcomes("os:reader"))
        assertEquals(listOf("accepted", "accepted", "PermissionDenied"), outcomes("os:operator"))
        assertEquals(List(3) { "accepted" }, outcomes("os:admin"))
    }

    @Test
    fun `a node in docker refuses each write with FAILED_PRECONDITION`() = runBlocking<Unit> {
        apid.writes(FakeWrites(containerMode = true))
        client().use { talos ->
            for (write in listOf<suspend () -> Unit>({
                talos.writer(SendCheck.Always).reboot("n1")
            }, { talos.writer(SendCheck.Always).shutdown("n1") }, { talos.writer(SendCheck.Always).upgrade("n1", "x") })) {
                val refused = assertFailsWith<TalosException.Failed> { write() }
                assertEquals("FAILED_PRECONDITION", refused.status)
                assertEquals("method is not supported in container mode", refused.message)
            }
        }
    }

    @Test
    fun `a write without exactly one node is refused before any call`() = runBlocking<Unit> {
        apid.writes(FakeWrites())
        client().use { talos ->
            for (node in listOf("", " ", "a,b", "a b", "n1\n", "nöde", "n1\u0000", "n1\u007f", "\u202en1")) {
                assertFailsWith<IllegalArgumentException> { talos.writer(SendCheck.Always).reboot(node) }
                assertFailsWith<IllegalArgumentException> { talos.writer(SendCheck.Always).shutdown(node) }
                assertFailsWith<IllegalArgumentException> { talos.writer(SendCheck.Always).upgrade(node, "img") }
            }
            assertFailsWith<IllegalArgumentException> { talos.writer(SendCheck.Always).upgrade("n1", " ") }
            assertFailsWith<IllegalArgumentException> { talos.writer(SendCheck.Always).upgrade("n1", "img", timeout = Duration.ZERO) }
            // The same rule for a read, which names its node the same way.
            assertFailsWith<IllegalArgumentException> { talos.version("nöde") }
        }
        assertTrue(apid.requests.isEmpty())
    }

    @Test
    fun `a write that times out is an unknown outcome and is sent once`() = runBlocking<Unit> {
        apid.on(FakeWrites.REBOOT) {
            FakeApid.ok(RebootResponse(listOf(Reboot(actor_id = "a")))).newBuilder().headersDelay(3, TimeUnit.SECONDS).build()
        }
        val unknown = assertFailsWith<TalosException.UnknownOutcome> {
            client(apid.endpoint, other.endpoint, callTimeout = 500.milliseconds).use { it.writer(SendCheck.Always).reboot("n1") }
        }

        assertNull(unknown.status)
        assertTrue("may have reached n1" in unknown.message!!, unknown.message)
        assertEquals(1, apid.requests.size)
        assertTrue(other.requests.isEmpty(), "no other endpoint was asked")
    }

    @Test
    fun `a call that breaks after the request is an unknown outcome and is not repeated elsewhere`() = runBlocking<Unit> {
        val streams = apid.stream(FakeWrites.REBOOT)
        other.writes(FakeWrites())
        client(apid.endpoint, other.endpoint).use { talos ->
            val reboot = async(Dispatchers.Default) { runCatching { talos.writer(SendCheck.Always).reboot("n1") } }
            streams.next().breakOff()
            val unknown = assertIs<TalosException.UnknownOutcome>(reboot.await().exceptionOrNull())
            assertNull(unknown.status)
            assertIs<TalosException.Unavailable>(unknown.cause)
        }
        assertEquals(1, apid.requests.size)
        assertTrue(other.requests.isEmpty(), "no other endpoint was asked")
    }

    @Test
    fun `a write the close cuts short after its request left is an unknown outcome`() = runBlocking<Unit> {
        // The third of the three ways a write ends unsent or unknown (the fence and a client closed before an attempt
        // are in PathGuardTest and TalosWriteCheckTest): the client is closed while the node holds the request.
        val streams = apid.stream(FakeWrites.REBOOT)
        other.writes(FakeWrites())
        val talos = client(apid.endpoint, other.endpoint)
        try {
            val reboot = async(Dispatchers.Default) { runCatching { talos.writer(SendCheck.Always).reboot("n1") } }
            streams.next()
            talos.close()
            val failure = reboot.await().exceptionOrNull()
            assertIs<TalosException.UnknownOutcome>(failure, "a close during the write: $failure")
        } finally {
            talos.close()
        }
        assertEquals(1, apid.requests.size)
        assertTrue(other.requests.isEmpty(), "no other endpoint was asked")
    }

    @Test
    fun `an unreachable endpoint got nothing so the write goes to the next one once`() = runBlocking<Unit> {
        val closed = ServerSocket(0).use { TalosEndpoint("127.0.0.1", it.localPort) }
        val writes = FakeWrites().also(apid::writes)
        val accepted = client(closed, apid.endpoint).use { it.writer(SendCheck.Always).reboot("n1") }

        assertEquals(writes.received.single().actorId, accepted.actorId)
        assertEquals(1, apid.requests.size)
    }

    @Test
    fun `when no endpoint can be reached nothing was sent and the write is Unavailable`() = runBlocking<Unit> {
        val closed = ServerSocket(0).use { TalosEndpoint("127.0.0.1", it.localPort) }
        val unavailable = assertFailsWith<TalosException.Unavailable> { client(closed).use { it.writer(SendCheck.Always).reboot("n1") } }
        assertTrue("cannot reach" in unavailable.message!!, unavailable.message)
    }

    @Test
    fun `only a status Talos gives before it acts is a refusal`() = runBlocking<Unit> {
        val refusals = listOf(
            7 to "PERMISSION_DENIED",
            16 to "UNAUTHENTICATED",
            9 to "FAILED_PRECONDITION",
            3 to "INVALID_ARGUMENT",
            12 to "UNIMPLEMENTED",
            5 to "NOT_FOUND",
        )
        val unknown = listOf(
            4 to "DEADLINE_EXCEEDED", 14 to "UNAVAILABLE", 1 to "CANCELLED", 13 to "INTERNAL", 15 to "DATA_LOSS",
            8 to "RESOURCE_EXHAUSTED", 10 to "ABORTED", 6 to "ALREADY_EXISTS", 11 to "OUT_OF_RANGE",
        )
        client().use { talos ->
            for ((code, name) in refusals + unknown) {
                for (method in listOf(FakeWrites.REBOOT, FakeWrites.SHUTDOWN, FakeWrites.UPGRADE)) {
                    apid.on(method) { FakeApid.status(code, "$name from the node") }
                }
                for (write in listOf<suspend () -> Unit>({
                    talos.writer(SendCheck.Always).reboot("n1")
                }, { talos.writer(SendCheck.Always).shutdown("n1") }, { talos.writer(SendCheck.Always).upgrade("n1", "img") })) {
                    val failure = assertIs<TalosException>(runCatching { write() }.exceptionOrNull())
                    if ((code to name) in refusals) {
                        assertTrue(failure !is TalosException.UnknownOutcome, "$name is a refusal: $failure")
                    } else {
                        assertEquals(name, assertIs<TalosException.UnknownOutcome>(failure, name).status)
                        assertIs<TalosException>(failure.cause)
                    }
                }
            }
        }
    }

    @Test
    fun `UNKNOWN is a refusal except for a staged upgrade`() = runBlocking<Unit> {
        // The status of a plain Go error of a Talos handler. A staged upgrade writes its image to META before it can
        // fail, and the next reboot would install it.
        for (method in listOf(FakeWrites.REBOOT, FakeWrites.SHUTDOWN, FakeWrites.UPGRADE)) {
            apid.on(method) { FakeApid.status(2, "error adding staged upgrade install options tag") }
        }
        client().use { talos ->
            assertEquals("UNKNOWN", assertFailsWith<TalosException.Failed> { talos.writer(SendCheck.Always).reboot("n1") }.status)
            assertEquals("UNKNOWN", assertFailsWith<TalosException.Failed> { talos.writer(SendCheck.Always).shutdown("n1") }.status)
            assertEquals("UNKNOWN", assertFailsWith<TalosException.Failed> { talos.writer(SendCheck.Always).upgrade("n1", "img") }.status)
            assertEquals(
                "UNKNOWN",
                assertFailsWith<TalosException.UnknownOutcome> {
                    talos.writer(SendCheck.Always).upgrade("n1", "img", stage = true)
                }.status,
            )
        }
    }

    @Test
    fun `any other status is the node's refusal`() = runBlocking<Unit> {
        // Talos answers a failed check of an upgrade with UNKNOWN, the status of a plain Go error.
        apid.on(FakeWrites.UPGRADE) { FakeApid.status(2, "error validating installer image \"x\": not found") }
        apid.on(FakeWrites.REBOOT) { FakeApid.status(16, "unauthenticated") }
        client().use { talos ->
            val failed = assertFailsWith<TalosException.Failed> { talos.writer(SendCheck.Always).upgrade("n1", "x") }
            assertEquals("UNKNOWN", failed.status)
            assertFailsWith<TalosException.Unauthenticated> { talos.writer(SendCheck.Always).reboot("n1") }
        }
    }

    @Test
    fun `an answer that cannot be trusted is an unknown outcome`() = runBlocking<Unit> {
        // A proxy that reports the node's failure in the metadata, and an OK without a message.
        apid.answer(FakeWrites.REBOOT, RebootResponse(listOf(Reboot(metadata = Metadata(hostname = "n1", error = "rpc error: EOF")))))
        apid.answer(FakeWrites.UPGRADE, UpgradeResponse())
        client().use { talos ->
            assertIs<TalosException.Failed>(
                assertFailsWith<TalosException.UnknownOutcome> {
                    talos.writer(SendCheck.Always).reboot("n1")
                }.cause,
            )
            assertIs<TalosException.Protocol>(
                assertFailsWith<TalosException.UnknownOutcome> {
                    talos.writer(SendCheck.Always).upgrade("n1", "x")
                }.cause,
            )
        }
    }

    @Test
    fun `an upgrade may take longer than the call timeout until its own`() = runBlocking<Unit> {
        apid.on(FakeWrites.UPGRADE) {
            FakeApid.ok(UpgradeResponse(listOf(dev.talos.api.machine.Upgrade(ack = "Upgrade request received", actor_id = "a"))))
                .newBuilder().headersDelay(1500, TimeUnit.MILLISECONDS).build()
        }
        client(callTimeout = 500.milliseconds).use { talos ->
            assertEquals(
                WriteAccepted("a", "Upgrade request received"),
                talos.writer(SendCheck.Always).upgrade("n1", "x", timeout = 10.seconds),
            )
            assertFailsWith<TalosException.UnknownOutcome> { talos.writer(SendCheck.Always).upgrade("n1", "x", timeout = 300.milliseconds) }
        }
        assertEquals(2, apid.requests.size)
    }

    @Test
    fun `a write the caller cancels after it was sent stays the caller's cancellation`() = runBlocking<Unit> {
        val arrived = CompletableDeferred<Unit>()
        apid.on(FakeWrites.REBOOT) {
            arrived.complete(Unit)
            FakeApid.ok(RebootResponse(listOf(Reboot(actor_id = "a")))).newBuilder().headersDelay(3, TimeUnit.SECONDS).build()
        }
        client(callTimeout = 20.seconds).use { talos ->
            var thrown: Throwable? = null
            val reboot = launch(Dispatchers.Default) {
                try {
                    talos.writer(SendCheck.Always).reboot("n1")
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
            // Cancelled only once the request is at the server, so the write is under way.
            withTimeout(10.seconds) { arrived.await() }
            reboot.cancelAndJoin()
            assertIs<CancellationException>(thrown, "$thrown")
        }
        assertEquals(1, apid.requests.size)
    }

    @Test
    fun `a write over a transport that cannot tell whether it sent is an unknown outcome on any transport failure`() = runBlocking<Unit> {
        // A GrpcClient without the interceptors of TalosClients: as far as the client can tell, even an endpoint that
        // refused the connection may have got the request.
        val closed = ServerSocket(0).use { TalosEndpoint("127.0.0.1", it.localPort) }
        val grpc = com.squareup.wire.GrpcClient.Builder().client(okhttp3.OkHttpClient()).baseUrl(closed.baseUrl).build()
        GrpcTalosClient(listOf(TalosTransport(closed, grpc))).use { talos ->
            assertFailsWith<TalosException.UnknownOutcome> { talos.writer(SendCheck.Always).reboot("n1") }
            // A read moves on as before: it is not one.
            assertFailsWith<TalosException.Unavailable> { talos.version("n1") }
        }
    }

    @Test
    fun `an HTTP 503 with Retry-After 0 is not followed by a second request`() = runBlocking<Unit> {
        // OkHttp sends a request again on its own for such an answer.
        val calls = AtomicInteger()
        apid.on(FakeWrites.REBOOT) {
            if (calls.getAndIncrement() == 0) {
                MockResponse.Builder().code(503).addHeader("Retry-After", "0").build()
            } else {
                FakeApid.ok(RebootResponse(listOf(Reboot(actor_id = "second"))))
            }
        }
        assertFailsWith<TalosException.UnknownOutcome> { client().use { it.writer(SendCheck.Always).reboot("n1") } }
        assertEquals(1, apid.requests.size)
    }

    @Test
    fun `a redirect is not followed`() = runBlocking<Unit> {
        val calls = AtomicInteger()
        apid.on(FakeWrites.REBOOT) {
            if (calls.getAndIncrement() == 0) {
                MockResponse.Builder().code(307).addHeader("Location", FakeWrites.REBOOT).build()
            } else {
                FakeApid.ok(RebootResponse(listOf(Reboot(actor_id = "second"))))
            }
        }
        assertFailsWith<TalosException.UnknownOutcome> { client().use { it.writer(SendCheck.Always).reboot("n1") } }
        assertEquals(1, apid.requests.size)
    }

    @Test
    fun `a stream reset after the request and before any answer is an unknown outcome and is not repeated elsewhere`() =
        runBlocking<Unit> {
            // The server read the request, then resets the stream before any response header (PROTOCOL_ERROR): the
            // transport failed after the request left, and nothing in the answer says otherwise.
            apid.on(FakeWrites.REBOOT) { throw java.io.IOException("dropped before the headers") }
            val writes = FakeWrites().also(other::writes)
            val unknown = assertFailsWith<TalosException.UnknownOutcome> {
                client(apid.endpoint, other.endpoint).use { it.writer(SendCheck.Always).reboot("n1") }
            }
            assertNull(unknown.status)
            assertEquals(1, apid.requests.size)
            assertTrue(other.requests.isEmpty() && writes.received.isEmpty(), "no other endpoint was asked")
        }

    @Test
    fun `the transport neither retries nor follows redirects by itself`() {
        // OkHttp's own retries and redirects would send a write again; the interceptor stops them too, but these
        // settings come first.
        var http: okhttp3.OkHttpClient? = null
        TalosClients.create(
            listOf(apid.endpoint),
            TestPki.pem(pki.ca),
            identity("os:admin"),
            5.seconds,
            5.seconds,
            GrpcTalosClient.DEFAULT_MAX_LOG_STREAMS,
            keepalive = null,
        ) { h, _ -> http = h }.close()
        assertEquals(false, http!!.retryOnConnectionFailure)
        assertEquals(false, http!!.followRedirects)
        assertEquals(false, http!!.followSslRedirects)
    }

    @Test
    fun `an answer with more than one message is an unknown outcome`() = runBlocking<Unit> {
        apid.answer(FakeWrites.REBOOT, RebootResponse(listOf(Reboot(actor_id = "a"), Reboot(actor_id = "b"))))
        val unknown = assertFailsWith<TalosException.UnknownOutcome> { client().use { it.writer(SendCheck.Always).reboot("n1") } }
        assertIs<TalosException.Protocol>(unknown.cause)
    }
}
