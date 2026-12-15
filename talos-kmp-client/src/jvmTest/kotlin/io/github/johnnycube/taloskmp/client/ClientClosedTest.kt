package io.github.johnnycube.taloskmp.client

import cosi.resource.ListResponse
import dev.talos.api.common.Data
import dev.talos.api.machine.Version
import dev.talos.api.machine.VersionInfo
import dev.talos.api.machine.VersionResponse
import io.github.johnnycube.taloskmp.writes.SendCheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.ByteString.Companion.encodeUtf8
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * "You closed it" and "the network is down" are two things: whatever a close refuses or cuts short is
 * [TalosException.ClientClosed], for reads, lists, log streams and writes, before, between and during the endpoint
 * attempts.
 */
class ClientClosedTest {
    private val pki = TestPki()
    private val apid = FakeApid(pki)

    /** Lets the handlers that hold an answer back go. */
    private val release = CountDownLatch(1)

    private fun client(
        vararg endpoints: TalosEndpoint = arrayOf(apid.endpoint),
        configure: TalosClientConfig.() -> Unit = {
        },
    ): TalosClient {
        val (keys, certificate) = pki.client("os:admin")
        val identity = TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
        return TalosClients.create(endpoints.toList(), TestPki.pem(pki.ca), identity) {
            callTimeout = 10.seconds
            configure()
        }
    }

    @AfterTest
    fun stop() {
        release.countDown()
        apid.close()
    }

    /** A port nothing listens on. */
    private fun dead() = ServerSocket(0).use { TalosEndpoint("127.0.0.1", it.localPort) }

    /** [method] answers only once the test is over; the latch says that a request arrived. */
    private fun hold(method: String): CountDownLatch {
        val arrived = CountDownLatch(1)
        apid.on(method) {
            arrived.countDown()
            release.await(20, TimeUnit.SECONDS)
            FakeApid.status(14, "too late")
        }
        return arrived
    }

    private fun <T> CoroutineScope.start(call: suspend () -> T): Deferred<Result<T>> = async(Dispatchers.Default) { runCatching { call() } }

    private suspend fun Deferred<Result<*>>.failure(): Throwable =
        checkNotNull(withTimeout(8.seconds) { await() }.exceptionOrNull()) { "the call did not fail" }

    private suspend fun assertClosed(call: suspend () -> Any?) =
        assertEquals("the client was closed", assertFailsWith<TalosException.ClientClosed> { call() }.message)

    @Test
    fun `every call of a closed client is refused and sends nothing`() = runBlocking<Unit> {
        val talos = client()
        talos.close()
        talos.close()
        assertClosed { talos.version() }
        assertClosed { talos.clusterMembers() }
        assertClosed { talos.resource("runtime", "MachineStatuses.runtime.talos.dev", "machine") }
        assertClosed { talos.logs("kubelet").toList() }
        assertClosed { talos.dmesg(follow = true).toList() }
        assertClosed { talos.writer(SendCheck.Always).reboot("n1") }
        assertTrue(apid.requests.isEmpty())
    }

    @Test
    fun `a close while a read waits for its answer ends it, and no other endpoint is asked`() = runBlocking<Unit> {
        FakeApid(pki).use { other ->
            val arrived = hold(VERSION)
            val talos = client(apid.endpoint, other.endpoint)
            val call = start { talos.version() }
            assertTrue(arrived.await(5, TimeUnit.SECONDS))
            talos.close()
            assertIs<TalosException.ClientClosed>(call.failure())
            assertTrue(other.requests.isEmpty())
        }
    }

    @Test
    fun `a close while a list arrives ends it`() = runBlocking<Unit> {
        val streams = apid.stream("/cosi.resource.State/List")
        val talos = client()
        val call = start { talos.clusterMembers() }
        streams.next().send(ListResponse(FakeCosiState.resource("cluster", "Members.cluster.talos.dev", "a", ByteArray(0))))
        talos.close()
        assertIs<TalosException.ClientClosed>(call.failure())
    }

    @Test
    fun `a close between two attempts keeps the failure of the first`() = runBlocking<Unit> {
        ServerSocket(0).use { silent ->
            // The first endpoint refuses, the second takes the connection and says nothing: closed there.
            val talos = client(dead(), TalosEndpoint("127.0.0.1", silent.localPort), apid.endpoint)
            val call = start { talos.version() }
            silent.accept().use {
                talos.close()
                val closed = assertIs<TalosException.ClientClosed>(call.failure())
                assertEquals(2, closed.suppressed.size)
                assertTrue(closed.suppressed.all { it is TalosException.Unavailable && it !is TalosException.ClientClosed })
            }
            assertTrue(apid.requests.isEmpty())
        }
    }

    @Test
    fun `a close during the attempt at the only endpoint is the close, not the endpoint`() = runBlocking<Unit> {
        ServerSocket(0).use { silent ->
            val talos = client(TalosEndpoint("127.0.0.1", silent.localPort))
            val call = start { talos.version() }
            val logs = start { talos.logs("kubelet", follow = true).toList() }
            silent.accept().use {
                silent.accept().use {
                    talos.close()
                    assertIs<TalosException.ClientClosed>(call.failure())
                    assertIs<TalosException.ClientClosed>(logs.failure())
                }
            }
        }
    }

    @Test
    fun `a close ends a followed log, one that waits for its first line and one that waits for a place`() = runBlocking<Unit> {
        val streams = apid.stream(LOGS)
        val talos = client { maxLogStreams = 2 }
        val running = start { talos.logs("kubelet", follow = true).toList() }
        streams.next().send(Data(common_bytes = "one\n".encodeUtf8()))
        val quiet = start { talos.logs("etcd", follow = true).toList() }
        streams.next()
        val waiting = start { talos.logs("apid", follow = true).toList() }
        assertTrue(!streams.arrives(200), "the third stream waits for a place")
        talos.close()
        for (stream in listOf(running, quiet, waiting)) assertIs<TalosException.ClientClosed>(stream.failure())
    }

    @Test
    fun `a write the close cuts short is an unknown outcome with the close as its cause`() = runBlocking<Unit> {
        val arrived = hold(FakeWrites.REBOOT)
        val talos = client()
        val call = start { talos.writer(SendCheck.Always).reboot("n1") }
        assertTrue(arrived.await(5, TimeUnit.SECONDS))
        talos.close()
        val unknown = assertIs<TalosException.UnknownOutcome>(call.failure())
        assertIs<TalosException.ClientClosed>(unknown.cause)
        assertEquals(null, unknown.status)
    }

    @Test
    fun `a network that breaks without a close is not a closed client`() = runBlocking<Unit> {
        client(dead()).use { talos ->
            val read = assertFailsWith<TalosException.Unavailable> { talos.version() }
            assertTrue(read !is TalosException.ClientClosed)
            val write = assertFailsWith<TalosException.Unavailable> { talos.writer(SendCheck.Always).reboot("n1") }
            assertTrue(write !is TalosException.ClientClosed)
        }
        val streams = apid.stream(LOGS)
        client().use { talos ->
            val logs = start { talos.logs("kubelet", follow = true).toList() }
            streams.next().breakOff()
            assertTrue(logs.failure().let { it is TalosException.Unavailable && it !is TalosException.ClientClosed })
        }
    }

    /** Every kind of call: one answer, a list, a resource, a log, a followed log, a write. */
    private fun calls(talos: TalosClient): Map<String, suspend () -> Any?> = mapOf(
        "version" to { talos.version() },
        "clusterMembers" to { talos.clusterMembers() },
        "resource" to { talos.resource("runtime", "MachineStatuses.runtime.talos.dev", "machine") },
        "logs" to { talos.logs("kubelet").toList() },
        "dmesg" to { talos.dmesg(follow = true).toList() },
        "reboot" to { talos.writer(SendCheck.Always).reboot("n1") },
    )

    @Test
    fun `a caller that was cancelled gets its cancellation from a closed client too`() = runBlocking<Unit> {
        val talos = client(dead(), apid.endpoint)
        talos.close()
        for ((name, call) in calls(talos)) {
            var outcome: Result<Any?>? = null
            launch {
                coroutineContext.cancel()
                outcome = runCatching { call() }
            }.join()
            assertIs<CancellationException>(outcome!!.exceptionOrNull(), "$name: $outcome")
        }
        assertTrue(apid.requests.isEmpty())
    }

    @Test
    fun `a caller that left before the close gets its cancellation, whatever the call was doing`() = runBlocking<Unit> {
        for (name in calls(client()).keys) {
            ServerSocket(0).use { silent ->
                val talos = client(TalosEndpoint("127.0.0.1", silent.localPort))
                var outcome: Result<Any?>? = null
                val job = launch(Dispatchers.Default) { outcome = runCatching { calls(talos).getValue(name)() } }
                silent.accept().use {
                    // The cancellation first, and the close before anything could react to it.
                    job.cancel()
                    talos.close()
                    withTimeout(8.seconds) { job.join() }
                }
                assertIs<CancellationException>(outcome!!.exceptionOrNull(), "$name: $outcome")
            }
        }
    }

    @Test
    fun `an answer that arrived before the close is the answer`() = runBlocking<Unit> {
        apid.answer(VERSION, VersionResponse(listOf(Version(version = VersionInfo(tag = "v1")))))
        val talos = client {
            callTimeout = 500.milliseconds
            connectTimeout = 450.milliseconds
        }
        val version = talos.version()
        talos.close()
        assertEquals("v1", version.tag)
    }

    @Test
    fun `the direct kinds of TalosException are fixed`() {
        // A consumer's `when` without an else is complete only as long as this list stays: a new failure is a subtype
        // of one of them.
        val kinds = TalosException::class.java.permittedSubclasses.map { it.simpleName }.sorted()
        val fixed = listOf(
            "DeadlineExceeded",
            "Failed",
            "NotFound",
            "NotSent",
            "PermissionDenied",
            "Protocol",
            "Unauthenticated",
            "Unavailable",
            "UnknownOutcome",
        )
        assertEquals(fixed, kinds)
    }

    private companion object {
        const val VERSION = "/machine.MachineService/Version"
        const val LOGS = "/machine.MachineService/Logs"
    }
}
