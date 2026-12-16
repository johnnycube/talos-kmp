package io.github.johnnycube.taloskmp.testing

import io.github.johnnycube.taloskmp.client.NotSentReason
import io.github.johnnycube.taloskmp.client.TalosClient
import io.github.johnnycube.taloskmp.client.TalosException
import io.github.johnnycube.taloskmp.client.writer
import io.github.johnnycube.taloskmp.writes.ConnectionTrust
import io.github.johnnycube.taloskmp.writes.OutgoingWrite
import io.github.johnnycube.taloskmp.writes.RebootMode
import io.github.johnnycube.taloskmp.writes.SendCheck
import io.github.johnnycube.taloskmp.writes.WriteAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * How a writer honours its check, held equally for the client's writer over FakeApid and for [FakeTalosClient]'s: a
 * test that writes through the fake sees what the client would do.
 */
abstract class TalosWriterContract {
    /** A client under test and what reached its nodes. */
    internal interface Subject : AutoCloseable {
        val client: TalosClient

        /** The endpoints as an [OutgoingWrite] names them, in the order they are tried. */
        val endpoints: List<String>

        /** `OutgoingWrite.trust` of the subject's writes: the TLS trust of its transports, worked out apart. */
        val trust: ConnectionTrust

        /** Every request that reached a node, as `ACTION node` for a write and the method path for anything else. */
        fun reached(): List<String>
    }

    /**
     * A client with [endpoints] endpoints, of which the first [unreachable] cannot be reached. With
     * [closeAfterFirstFails], the client is closed once its first endpoint attempt has failed and before the second.
     */
    internal abstract fun subject(endpoints: Int = 1, unreachable: Int = 0, closeAfterFirstFails: Boolean = false): Subject

    /**
     * A check that records what it is asked and answers with [answer]. A writer may ask more than once per attempt
     * ([SendCheck] allows it), so the contract looks at the attempts asked, each once: [attempts], [endpoints], [seen].
     */
    private class Recording(private val answer: (OutgoingWrite) -> Boolean = { true }) : SendCheck {
        val asked = CopyOnWriteArrayList<OutgoingWrite>()

        override fun allows(write: OutgoingWrite): Boolean {
            asked += write
            return answer(write)
        }

        /** The attempts asked about, in order, each once; none after a refusal means none beyond the last here. */
        val attempts get() = asked.map { it.attempt }.distinct()
        val endpoints get() = asked.map { it.attempt to it.endpoint }.distinct().map { it.second }
        val seen get() = asked.map {
            listOf(it.action, it.node, it.endpoint, it.rebootMode, it.force, it.attempt)
        }.distinct()
    }

    @Test
    fun `an allowed write is sent once, as the check saw it`() = runBlocking<Unit> {
        subject().use { s ->
            val check = Recording()
            val writer = s.client.writer(check)
            writer.reboot("n1", RebootMode.POWERCYCLE)
            writer.shutdown("n2", force = true)

            assertEquals(listOf("REBOOT n1", "SHUTDOWN n2"), s.reached())
            assertEquals(listOf(s.trust), check.asked.map { it.trust }.distinct(), "every attempt names the client's trust")
            val at = s.endpoints.single()
            assertEquals(
                listOf(
                    listOf(WriteAction.REBOOT, "n1", at, RebootMode.POWERCYCLE, false, 1),
                    listOf(WriteAction.SHUTDOWN, "n2", at, null, true, 1),
                ),
                check.seen,
            )
        }
    }

    @Test
    fun `a refusal at the first attempt sends nothing and tries no other endpoint`() = runBlocking<Unit> {
        subject(endpoints = 2).use { s ->
            val check = Recording { false }
            val e = assertFailsWith<TalosException.NotSent> { s.client.writer(check).reboot("n1") }
            assertEquals(NotSentReason.REFUSED, e.reason)
            assertEquals(1, e.attempt)
            assertEquals(0, e.suppressed.size)
            assertEquals(listOf(1), check.attempts, "nothing is asked for an attempt after the refusal")
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `a refusal after an unreachable endpoint sends nothing and keeps that failure`() = runBlocking<Unit> {
        subject(endpoints = 2, unreachable = 1).use { s ->
            val check = Recording { it.attempt == 1 }
            val e = assertFailsWith<TalosException.NotSent> { s.client.writer(check).shutdown("n1") }
            assertEquals(NotSentReason.REFUSED, e.reason)
            assertEquals(2, e.attempt)
            assertIs<TalosException.Unavailable>(e.suppressed.single())
            assertEquals(s.endpoints, check.endpoints)
            assertEquals(listOf(1, 2), check.attempts)
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `an endpoint that cannot be reached is followed by the next, asked again`() = runBlocking<Unit> {
        subject(endpoints = 2, unreachable = 1).use { s ->
            val check = Recording()
            s.client.writer(check).shutdown("n1")
            assertEquals(listOf(1, 2), check.attempts)
            assertEquals(s.endpoints, check.endpoints)
            assertEquals(listOf("SHUTDOWN n1"), s.reached())
        }
    }

    @Test
    fun `a check that throws an exception sends nothing`() = runBlocking<Unit> {
        subject(endpoints = 2).use { s ->
            val thrown = IllegalStateException("no session")
            val check = Recording { throw thrown }
            val e = assertFailsWith<TalosException.NotSent> { s.client.writer(check).reboot("n1") }
            assertEquals(NotSentReason.CHECK_FAILED, e.reason)
            assertEquals(1, e.attempt)
            assertSame(thrown, e.cause)
            assertEquals(listOf(1), check.attempts)
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `an error from the check leaves the write unchanged, and nothing is sent`() = runBlocking<Unit> {
        for (thrown in listOf<Error>(AssertionError("a test's check"), NotImplementedError())) {
            subject(endpoints = 2).use { s ->
                val check = Recording { throw thrown }
                val e = assertFailsWith<Error> { s.client.writer(check).reboot("n1") }
                assertSame(thrown, e)
                assertEquals(listOf(1), check.attempts, "no further endpoint is tried")
                assertEquals(emptyList(), s.reached())
            }
        }
    }

    @Test
    fun `a cancellation from the check stays itself, and nothing is sent`() = runBlocking<Unit> {
        subject(endpoints = 2).use { s ->
            val thrown = CancellationException("the screen left")
            val check = Recording { throw thrown }
            val e = assertFailsWith<CancellationException> { s.client.writer(check).shutdown("n1") }
            assertSame(thrown, e)
            assertEquals(listOf(1), check.attempts)
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `the writer of a closed client fails before it asks the check`() = runBlocking<Unit> {
        subject().use { s ->
            val check = Recording()
            val writer = s.client.writer(check)
            s.client.close()
            assertFailsWith<TalosException.ClientClosed> { writer.reboot("n1") }
            assertEquals(emptyList(), check.asked)
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `a caller that was cancelled gets its cancellation, from a closed client too, and the check is not asked`() = runBlocking<Unit> {
        for (closed in listOf(false, true)) {
            subject().use { s ->
                val check = Recording()
                val writer = s.client.writer(check)
                if (closed) s.client.close()
                var outcome: Result<Any?>? = null
                launch {
                    coroutineContext.cancel()
                    outcome = runCatching { writer.reboot("n1") }
                }.join()
                assertIs<CancellationException>(outcome!!.exceptionOrNull(), "closed: $closed, $outcome")
                assertEquals(emptyList(), check.asked)
                assertEquals(emptyList(), s.reached())
            }
        }
    }

    @Test
    fun `a write that no endpoint takes is Unavailable, with every failure`() = runBlocking<Unit> {
        subject(endpoints = 2, unreachable = 2).use { s ->
            val check = Recording()
            val e = assertFailsWith<TalosException.Unavailable> { s.client.writer(check).reboot("n1") }
            assertTrue(e !is TalosException.ClientClosed, "$e")
            assertTrue(e.message.orEmpty().startsWith("cannot reach ${s.endpoints.last()}"), e.message)
            val first = assertIs<TalosException.Unavailable>(e.suppressed.single())
            assertTrue(first.message.orEmpty().startsWith("cannot reach ${s.endpoints.first()}"), first.message)
            assertEquals(listOf(1, 2), check.attempts)
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `a client closed between two attempts stops the write and keeps the failure before`() = runBlocking<Unit> {
        subject(endpoints = 2, unreachable = 1, closeAfterFirstFails = true).use { s ->
            val check = Recording()
            val e = assertFailsWith<TalosException.ClientClosed> { s.client.writer(check).reboot("n1") }
            assertEquals("the client was closed", e.message)
            assertIs<TalosException.Unavailable>(e.suppressed.single())
            assertEquals(listOf(1), check.attempts)
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `a client closed while its last endpoint fails says so, and keeps that failure`() = runBlocking<Unit> {
        subject(endpoints = 1, unreachable = 1, closeAfterFirstFails = true).use { s ->
            val e = assertFailsWith<TalosException.ClientClosed> { s.client.writer(Recording()).reboot("n1") }
            assertIs<TalosException.Unavailable>(e.suppressed.single())
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `arguments are refused before the check is asked`() = runBlocking<Unit> {
        subject().use { s ->
            val check = Recording()
            val writer = s.client.writer(check)
            for (node in listOf("", "a,b", "n 1", "nä")) {
                assertFailsWith<IllegalArgumentException> { writer.reboot(node) }
            }
            assertEquals(emptyList(), check.asked)
            assertEquals(emptyList(), s.reached())
        }
    }

    @Test
    fun `a check that turns false between two writes stops the second only`() = runBlocking<Unit> {
        subject().use { s ->
            // Read from the thread that asks the check, which need not be this one.
            val allowed = AtomicBoolean(true)
            val writer = s.client.writer { allowed.get() }
            writer.reboot("n1")
            allowed.set(false)
            assertFailsWith<TalosException.NotSent> { writer.reboot("n2") }
            assertEquals(listOf("REBOOT n1"), s.reached())
        }
    }

    @Test
    fun `with the check that always allows every write is sent`() = runBlocking<Unit> {
        subject().use { s ->
            s.client.writer(SendCheck.Always).shutdown("n1")
            assertTrue(s.reached() == listOf("SHUTDOWN n1"))
        }
    }
}
