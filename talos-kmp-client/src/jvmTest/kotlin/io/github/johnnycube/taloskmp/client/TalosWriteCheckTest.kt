package io.github.johnnycube.taloskmp.client

import dev.talos.api.machine.Reboot
import dev.talos.api.machine.RebootResponse
import dev.talos.api.machine.Version
import dev.talos.api.machine.VersionInfo
import dev.talos.api.machine.VersionResponse
import io.github.johnnycube.taloskmp.writes.OutgoingWrite
import io.github.johnnycube.taloskmp.writes.RebootMode
import io.github.johnnycube.taloskmp.writes.SendCheck
import io.github.johnnycube.taloskmp.writes.TalosWriter
import io.github.johnnycube.taloskmp.writes.TalosWriterImplementation
import io.github.johnnycube.taloskmp.writes.WriteAccepted
import io.github.johnnycube.taloskmp.writes.WriteAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The writer asks the caller's check before every endpoint attempt, and a refusal sends nothing anywhere. */
class TalosWriteCheckTest {
    private val pki = TestPki()
    private val apid = FakeApid(pki)
    private val other = FakeApid(pki)

    private fun client(vararg endpoints: TalosEndpoint = arrayOf(apid.endpoint), callTimeout: Duration = 5.seconds): TalosClient {
        val (keys, certificate) = pki.client("os:admin")
        val identity = TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
        return TalosClients.create(endpoints.toList(), TestPki.pem(pki.ca), identity) { this.callTimeout = callTimeout }
    }

    private fun unreachable() = ServerSocket(0).use { TalosEndpoint("127.0.0.1", it.localPort) }

    /** A check that records what it is asked and answers with [answer]. */
    private class Recording(private val answer: (OutgoingWrite) -> Boolean = { true }) : SendCheck {
        val asked = CopyOnWriteArrayList<OutgoingWrite>()

        override fun allows(write: OutgoingWrite): Boolean {
            asked += write
            return answer(write)
        }
    }

    @AfterTest
    fun stop() {
        apid.close()
        other.close()
    }

    @Test
    fun `the check sees each write as it leaves, once per attempt`() = runBlocking<Unit> {
        val writes = FakeWrites().also(apid::writes)
        val check = Recording()
        client().use { talos ->
            val writer = talos.writer(check)
            writer.reboot("N1", RebootMode.POWERCYCLE)
            writer.shutdown("n2", force = true)
        }

        assertEquals(2, writes.received.size)
        val (reboot, shutdown) = check.asked.toList()
        val at = apid.endpoint.toString()
        assertEquals(
            listOf(WriteAction.REBOOT, "N1", at, RebootMode.POWERCYCLE, false, 1),
            reboot.fields(),
        )
        assertEquals(listOf(WriteAction.SHUTDOWN, "n2", at, null, true, 1), shutdown.fields())
    }

    @Test
    fun `a refusal at the first endpoint sends nothing and tries no other`() = runBlocking<Unit> {
        apid.writes(FakeWrites())
        other.writes(FakeWrites())
        val check = Recording { false }
        val notSent = assertFailsWith<TalosException.NotSent> {
            client(apid.endpoint, other.endpoint).use { it.writer(check).reboot("n1") }
        }

        assertEquals(NotSentReason.REFUSED, notSent.reason)
        assertEquals(1, notSent.attempt)
        assertEquals("Not sent (refused, attempt 1)", notSent.message)
        assertTrue(notSent.suppressed.isEmpty())
        assertEquals(1, check.asked.size)
        assertTrue(apid.requests.isEmpty() && other.requests.isEmpty(), "nothing reached any endpoint")
    }

    @Test
    fun `a refusal at the second endpoint after the first could not be reached sends nothing`() = runBlocking<Unit> {
        apid.writes(FakeWrites())
        val closed = unreachable()
        // True for the first attempt, false by the second: what allowed the write lapsed in between.
        val check = Recording { it.attempt == 1 }
        val notSent = assertFailsWith<TalosException.NotSent> {
            client(closed, apid.endpoint).use { it.writer(check).shutdown("n1") }
        }

        assertEquals(NotSentReason.REFUSED, notSent.reason)
        assertEquals(2, notSent.attempt)
        assertEquals(listOf(closed.toString() to 1, apid.endpoint.toString() to 2), check.asked.map { it.endpoint to it.attempt })
        val first = assertIs<TalosException.Unavailable>(notSent.suppressed.single())
        assertTrue("cannot reach $closed" in first.message!!, first.message)
        assertTrue(apid.requests.isEmpty(), "the second endpoint got nothing")
    }

    @Test
    fun `a write allowed at the second endpoint goes there once`() = runBlocking<Unit> {
        val writes = FakeWrites().also(apid::writes)
        val check = Recording()
        val accepted = client(unreachable(), apid.endpoint).use { it.writer(check).reboot("n1") }

        assertEquals(writes.received.single().actorId, accepted.actorId)
        assertEquals(listOf(1, 2), check.asked.map { it.attempt })
    }

    @Test
    fun `a check that throws is CHECK_FAILED with what it threw, and nothing is sent`() = runBlocking<Unit> {
        apid.writes(FakeWrites())
        val thrown = IllegalStateException("the ticket was spent")
        val notSent = assertFailsWith<TalosException.NotSent> {
            client().use { it.writer { throw thrown }.shutdown("n1") }
        }

        assertEquals(NotSentReason.CHECK_FAILED, notSent.reason)
        assertEquals(1, notSent.attempt)
        assertSame(thrown, notSent.cause)
        assertTrue(apid.requests.isEmpty())
    }

    @Test
    fun `a cancellation thrown by the check stays a cancellation, and nothing is sent`() = runBlocking<Unit> {
        apid.writes(FakeWrites())
        val cancelled = CancellationException("the screen went away")
        val thrown = assertFailsWith<CancellationException> {
            client().use { it.writer { throw cancelled }.reboot("n1") }
        }

        assertSame(cancelled, thrown)
        assertTrue(apid.requests.isEmpty())
    }

    @Test
    fun `the writer of a closed client fails before it asks the check`() = runBlocking<Unit> {
        apid.writes(FakeWrites())
        val check = Recording()
        val talos = client()
        val before = talos.writer(check)
        talos.close()

        assertFailsWith<TalosException.Unavailable> { before.reboot("n1") }
        assertFailsWith<TalosException.Unavailable> { talos.writer(check).shutdown("n1") }
        assertTrue(check.asked.isEmpty(), "the check was not asked")
        assertTrue(apid.requests.isEmpty())
    }

    @Test
    fun `the node is refused before the check is asked`() = runBlocking<Unit> {
        apid.writes(FakeWrites())
        val check = Recording()
        client().use { talos ->
            val writer = talos.writer(check)
            assertFailsWith<IllegalArgumentException> { writer.reboot("a,b") }
            assertFailsWith<IllegalArgumentException> { writer.shutdown("") }
        }
        assertTrue(check.asked.isEmpty(), "the check was not asked")
        assertTrue(apid.requests.isEmpty())
    }

    @OptIn(TalosClientImplementation::class, TalosWriterImplementation::class)
    @Test
    fun `a client of its own writes only as a TalosWriterProvider`() = runBlocking<Unit> {
        client().use { real ->
            val delegating = object : TalosClient by real {}
            assertFailsWith<IllegalArgumentException> { delegating.writer(SendCheck.Always) }

            val fake = object : TalosWriter {
                override suspend fun reboot(node: String, mode: RebootMode) = WriteAccepted("fake")

                override suspend fun shutdown(node: String, force: Boolean) = WriteAccepted("fake")
            }
            val provider = object : TalosClient by real, TalosWriterProvider {
                override fun writer(check: SendCheck): TalosWriter = fake
            }
            assertSame(fake, provider.writer(SendCheck.Always))
        }
    }

    @Test
    fun `a write never leaves after its check lapsed while reads held the endpoint`() = runBlocking<Unit> {
        // Reads that the node answers only after four seconds take every place the reads of one endpoint have. A call that
        // queued behind them would leave about four seconds later. The write's check says yes once, and what allowed it
        // lapses one second after that.
        val readArrivals = CopyOnWriteArrayList<Long>()
        apid.on(VERSION) {
            readArrivals += System.nanoTime()
            FakeApid.ok(VersionResponse(listOf(Version(version = VersionInfo(tag = "v1")))))
                .newBuilder().headersDelay(4, TimeUnit.SECONDS).build()
        }
        val writeArrived = CompletableDeferred<Long>()
        apid.on(FakeWrites.REBOOT) {
            writeArrived.complete(System.nanoTime())
            FakeApid.ok(RebootResponse(listOf(Reboot(actor_id = "a"))))
        }
        var allowedAt = 0L
        val check = SendCheck {
            (allowedAt == 0L).also { first -> if (first) allowedAt = System.nanoTime() }
        }
        client(callTimeout = 20.seconds).use { talos ->
            val reads = List(READ_PLACES) { async(Dispatchers.IO) { talos.version("n1") } }
            withTimeout(15.seconds) { while (readArrivals.size < READ_PLACES) delay(10) }
            // One more read, the control: it waits for one of the others to end.
            val control = async(Dispatchers.IO) { talos.version("n1") }

            val accepted = talos.writer(check).reboot("n1")
            val lapsedAt = allowedAt + 1.seconds.inWholeNanoseconds

            assertEquals("a", accepted.actorId)
            assertTrue(writeArrived.await() < lapsedAt, "the write reached the node before what allowed it lapsed")
            assertTrue(reads.none { it.isCompleted }, "no read had ended when the write was answered")
            control.await()
            reads.awaitAll()
            assertTrue(readArrivals.last() > lapsedAt, "a call that queued reached the node only after the lapse")
        }
        assertEquals(1, apid.requests.count { it.url.encodedPath == FakeWrites.REBOOT })
    }

    @Test
    fun `nodes that do not answer keep no call for another node waiting`() = runBlocking<Unit> {
        val held = CopyOnWriteArrayList<String>()
        apid.on(VERSION) { request ->
            val node = request.headers["node"]!!
            val answer = FakeApid.ok(VersionResponse(listOf(Version(version = VersionInfo(tag = node)))))
            if (node == "healthy") return@on answer
            held += node
            answer.newBuilder().headersDelay(30, TimeUnit.SECONDS).build()
        }
        client(callTimeout = 3.seconds).use { talos ->
            // What an app has under way that shows three machines without power, seven calls for each.
            val hanging = List(21) { async(Dispatchers.IO) { runCatching { talos.version("off-${it % 3}") }.exceptionOrNull() } }
            withTimeout(2.seconds) { while (held.size < hanging.size) delay(10) }
            assertEquals("healthy", talos.version("healthy").tag)
            assertTrue(hanging.awaitAll().all { it is TalosException.DeadlineExceeded })
        }
    }

    private fun OutgoingWrite.fields() = listOf(action, node, endpoint, rebootMode, force, attempt)

    private companion object {
        const val VERSION = "/machine.MachineService/Version"

        /** How many reads of one endpoint run at a time, `TalosClients`'s number. */
        const val READ_PLACES = 64
    }
}
