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

/** No thread of the process carries an endpoint's host in its name while the client works (poctos P2-33). */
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
            connectTimeout = 20.seconds
        }
    }

    @AfterTest
    fun stop() {
        release.countDown()
        apid.close()
    }

    private fun names(): List<String> = Thread.getAllStackTraces().keys.map { it.name }

    /** The names with the host in them, but for the test server's own threads. */
    private fun withHost(): List<String> = names().filter { HOST in it && !it.startsWith("MockWebServer") }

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
        assertNoHost("the client is closed")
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

    @Test
    fun `a sweep renames the tasks of a connection to the host and nothing else`() {
        val names = listOf(
            "OkHttp node.sweep.test onSettings" to ThreadNames.CONNECTION,
            "OkHttp node.sweep.test[3] onReset" to ThreadNames.CONNECTION,
            "OkHttp node.sweep.test" to ThreadNames.CONNECTION,
            // Our code runs in these two and knows the better name.
            "OkHttp https://node.sweep.test:50000/..." to null,
            "OkHttp connect https://node.sweep.test:50000/..." to null,
            "sync node.sweep.test" to null,
            "the app talks to node.sweep.test now" to null,
            "OkHttp node.sweep.test.example" to null,
        )
        val stop = CountDownLatch(1)
        val threads = names.map { (name, _) -> thread(name = name, isDaemon = true) { stop.await(10, TimeUnit.SECONDS) } }
        try {
            ThreadNames.sweep("node.sweep.test")
            assertEquals(names.map { (name, after) -> after ?: name }, threads.map { it.name })
        } finally {
            stop.countDown()
        }
    }

    private companion object {
        const val HOST = "localhost"
    }
}
