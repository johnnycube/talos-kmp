package io.github.johnnycube.taloskmp.testing

import io.github.johnnycube.taloskmp.client.TalosClient
import io.github.johnnycube.taloskmp.client.TalosException
import io.github.johnnycube.taloskmp.client.writer
import io.github.johnnycube.taloskmp.writes.ConnectionTrust
import io.github.johnnycube.taloskmp.writes.OutgoingWrite
import io.github.johnnycube.taloskmp.writes.SendCheck
import io.github.johnnycube.taloskmp.writes.TrustKind
import io.github.johnnycube.taloskmp.writes.WriteAccepted
import io.github.johnnycube.taloskmp.writes.WriteAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.lang.reflect.InvocationTargetException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What the fake offers a test beyond TalosWriterContract, which holds its writer to the client's. */
class FakeTalosClientTest {
    @Test
    fun `every read that is not overridden says its name`() {
        val fake = FakeTalosClient()
        val reads = TalosClient::class.java.declaredMethods.filter {
            !it.isSynthetic && !it.isDefault && '$' !in it.name &&
                it.name != "close"
        }
        assertTrue(reads.size >= 18, "found ${reads.map { it.name }}")
        for (read in reads) {
            val arguments = read.parameterTypes.map { type ->
                when (type) {
                    Boolean::class.javaPrimitiveType -> false
                    String::class.java -> "x"
                    kotlin.coroutines.Continuation::class.java -> IgnoredResult
                    io.github.johnnycube.taloskmp.client.LogLimits::class.java -> io.github.johnnycube.taloskmp.client.LogLimits.DEFAULT
                    else -> null
                }
            }
            val thrown = assertFailsWith<InvocationTargetException>(read.name) { read.invoke(fake, *arguments.toTypedArray()) }.cause
            assertIs<UnsupportedOperationException>(thrown, read.name)
            assertEquals("FakeTalosClient.${read.name} is not overridden in this test", thrown.message)
        }
    }

    private object IgnoredResult : kotlin.coroutines.Continuation<Any?> {
        override val context = kotlin.coroutines.EmptyCoroutineContext

        override fun resumeWith(result: Result<Any?>) = Unit
    }

    @Test
    fun `an overridden read answers, without an opt-in`() = runTest {
        val fake = object : FakeTalosClient() {
            override suspend fun hostname(node: String?) = "cp-1 of $node"
        }
        val client: TalosClient = fake
        assertEquals("cp-1 of n1", client.hostname("n1"))
    }

    @Test
    fun `it counts the writers and says when it was closed`() = runTest {
        val fake = FakeTalosClient()
        val client: TalosClient = fake
        client.writer(SendCheck.Always)
        fake.writer(SendCheck.Always)
        assertEquals(2, fake.writersBuilt)
        assertTrue(!fake.isClosed)
        client.close()
        assertTrue(fake.isClosed)
    }

    @Test
    fun `endpoints, what is unreachable and the trust may change between two writes`() = runTest {
        val fake = FakeTalosClient(listOf("CP-1.lan:50000", "cp-2.lan:50000"))
        val writer = fake.writer(SendCheck.Always)
        writer.reboot("n1")
        fake.unreachable = setOf("cp-1.LAN:50000")
        writer.reboot("n1")
        val other = ConnectionTrust(TrustKind.UNKNOWN)
        fake.unreachable = emptySet()
        fake.endpoints = listOf("cp-3.lan:50000")
        fake.trust = other
        assertEquals("fake-3", writer.reboot("n1").actorId)
        assertEquals(
            listOf("cp-1.lan:50000" to 1, "cp-2.lan:50000" to 2, "cp-3.lan:50000" to 1),
            fake.sent.map {
                it.endpoint to it.attempt
            },
        )
        assertEquals(other, fake.sent.last().trust)
        assertFailsWith<IllegalArgumentException> { fake.endpoints = emptyList() }
        assertFailsWith<IllegalArgumentException> { FakeTalosClient(emptyList()) }
    }

    @Test
    fun `a rewritten attempt is what the check sees and what is sent`() = runTest {
        val fake = FakeTalosClient()
        fake.rewrite =
            { OutgoingWrite(WriteAction.SHUTDOWN, "n2", it.endpoint, it.trust, rebootMode = null, force = true, attempt = it.attempt) }
        val asked = mutableListOf<OutgoingWrite>()
        assertFailsWith<TalosException.NotSent> {
            fake.writer {
                asked += it
                it.action == WriteAction.REBOOT
            }.reboot("n1")
        }
        assertEquals(listOf(WriteAction.SHUTDOWN to "n2"), asked.map { it.action to it.node })
        assertEquals(emptyList(), fake.sent)
        fake.writer(SendCheck.Always).reboot("n1")
        assertEquals(listOf(WriteAction.SHUTDOWN to "n2"), fake.sent.map { it.action to it.node })
    }

    @Test
    fun `what onSent does ends the write, and nothing is tried after it`() = runBlocking<Unit> {
        val fake = FakeTalosClient(listOf("cp-1:50000", "cp-2:50000"))
        val writer = fake.writer(SendCheck.Always)
        fake.onSent = { WriteAccepted("of ${it.node}") }
        assertEquals("of n1", writer.reboot("n1").actorId)
        val unknown = TalosException.UnknownOutcome(null, "lost")
        fake.onSent = { throw unknown }
        assertSame(unknown, assertFailsWith<TalosException.UnknownOutcome> { writer.reboot("n1") })
        fake.onSent = {
            currentCoroutineContext().cancel(CancellationException("the screen left"))
            throw TalosException.Unavailable("after the cancellation")
        }
        val call = async { runCatching { writer.reboot("n1") } }
        call.join()
        assertTrue(call.isCancelled)
        fake.onSent = {
            fake.close()
            throw TalosException.UnknownOutcome(null, "cut short", TalosException.ClientClosed("the client was closed"))
        }
        assertIs<TalosException.ClientClosed>(assertFailsWith<TalosException.UnknownOutcome> { writer.reboot("n1") }.cause)
        assertEquals(4, fake.sent.size)
        assertFailsWith<TalosException.ClientClosed> { writer.reboot("n1") }
        assertEquals(4, fake.sent.size)
    }
}
