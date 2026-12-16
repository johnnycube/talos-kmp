package io.github.johnnycube.taloskmp.client

import dev.talos.api.common.Data
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.encodeUtf8
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The threads that run a call, connect, or read and write a connection do not keep the endpoint's host in their name:
 * a crash report or a thread dump would carry it. One idle thread of OkHttp's may, see [ThreadNames]: it is let through
 * here by its exact name, and once.
 */
class ThreadNamesTest {
    private val pki = TestPki()
    private val apid = FakeApid(pki, serverDns = listOf(HOST))

    /** Lets the handler that holds an answer back go. */
    private val release = CountDownLatch(1)

    private fun client(port: Int): TalosClient {
        val (keys, certificate) = pki.client()
        val identity = TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
        return TalosClients.create(listOf(TalosEndpoint(HOST, port)), TestPki.pem(pki.ca), identity) {
            callTimeout = 20.seconds
            connectTimeout = 19.seconds
        }
    }

    @AfterTest
    fun stop() {
        release.countDown()
        apid.close()
    }

    private fun names(): List<String> = Thread.getAllStackTraces().keys.map { it.name }

    /** The names with the host in them, but for the test server's own threads and one idle thread of OkHttp's. */
    private fun withHost(): List<String> =
        names().filter { HOST in it && !it.startsWith("MockWebServer") }.let { if (IDLE in it) it - IDLE else it }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < deadline, "$what; threads: ${names().sorted()}")
            Thread.sleep(5)
        }
    }

    /** The moment in which OkHttp has named a thread and our code has not run on it yet may pass; nothing may stay. */
    private fun assertNoHost(during: String) {
        await("the host stays in a thread's name while $during") { withHost().isEmpty() }
        repeat(50) {
            assertEquals(emptyList(), withHost(), during)
            Thread.sleep(2)
        }
    }

    @Test
    fun `a call that waits, a followed log and their connection name no host`() = runBlocking<Unit> {
        val arrived = CountDownLatch(1)
        apid.on("/machine.MachineService/Version") {
            arrived.countDown()
            release.await(20, TimeUnit.SECONDS)
            FakeApid.status(14, "over")
        }
        val streams = apid.stream("/machine.MachineService/Logs")
        client(apid.endpoint.port).use { talos ->
            val log = launch(Dispatchers.Default) { talos.logs("kubelet", follow = true).collect() }
            val call = launch(Dispatchers.Default) { runCatching { talos.version() } }
            val stream = streams.next()
            assertTrue(arrived.await(5, TimeUnit.SECONDS))
            assertNoHost("a call waits and a log is followed")
            // The names say that the threads are there: without them the test would see nothing and pass.
            await("two calls and a connection run") {
                names().count { it.startsWith(ThreadNames.CALL) } == 2 && ThreadNames.CONNECTION in names()
            }
            repeat(20) { stream.send(Data(common_bytes = "line\n".encodeUtf8())) }
            assertNoHost("lines have arrived")
            release.countDown()
            call.join()
            log.cancelAndJoin()
        }
        // Its timers went with the client, and with them the idle thread's reason to wait.
        await("a thread names the host after the close") { names().none { HOST in it && !it.startsWith("MockWebServer") } }
    }

    @Test
    fun `a TLS handshake that waits names no host`() = runBlocking<Unit> {
        ServerSocket(0, 5, InetAddress.getByName(HOST)).use { silent ->
            client(silent.localPort).use { talos ->
                val call = launch(Dispatchers.Default) { runCatching { talos.version() } }
                silent.accept().use {
                    // The ClientHello has arrived: the handshake waits for its answer.
                    assertTrue(it.getInputStream().read() >= 0)
                    assertNoHost("a handshake waits")
                    assertTrue(names().any { it.startsWith(ThreadNames.CALL) }, "${names()}")
                    talos.close()
                    call.join()
                }
            }
        }
    }

    @Test
    fun `a connect that waits names no host`() = runBlocking<Unit> {
        ServerSocket(0, 1, InetAddress.getByName(HOST)).use { full ->
            // Nobody accepts: once the backlog is full, Linux leaves a further connect without an answer.
            val address = InetSocketAddress(InetAddress.getByName(HOST), full.localPort)
            val waiting = List(6) { Socket() }
            val fillers = waiting.map { socket -> thread(isDaemon = true) { runCatching { socket.connect(address, 20_000) } } }
            await("the backlog is full") { waiting.any { it.isConnected } }
            Thread.sleep(200)
            try {
                client(full.localPort).use { talos ->
                    val call = launch(Dispatchers.Default) { runCatching { talos.version() } }
                    await("a connect runs") { ThreadNames.CONNECT in names() }
                    assertNoHost("a connect waits")
                    assertTrue(ThreadNames.CONNECT in names(), "the connect still waits")
                    talos.close()
                    call.join()
                }
            } finally {
                waiting.forEach { it.close() }
                fillers.forEach { it.join(5_000) }
            }
        }
    }

    @Test
    fun `only a name that has the host as OkHttp writes it is changed`() {
        fun renamed(name: String, host: String): String {
            var after = ""
            thread(name = name) {
                ThreadNames.hide(host, "neutral")
                after = Thread.currentThread().name
            }.join()
            return after
        }
        for (name in listOf("OkHttp node", "OkHttp node ping", "OkHttp node[3] windowUpdate", "OkHttp https://node:50000/...")) {
            assertEquals("neutral", renamed(name, "node"))
        }
        assertEquals("neutral", renamed("x.y fd00::1", "fd00::1"), "whatever a shrinker makes of OkHttp's own name")
        assertEquals("neutral", renamed("OkHttp connect https://[fd00::1]:50000/...", "fd00::1"))
        assertEquals("DefaultDispatcher-worker-1", renamed("DefaultDispatcher-worker-1", "worker"))
        assertEquals("OkHttp TaskRunner", renamed("OkHttp TaskRunner", "node"))
    }

    private companion object {
        const val HOST = "localhost"

        /** The task of OkHttp that runs none of the library's code. */
        const val IDLE = "OkHttp $HOST onSettings"
    }
}
