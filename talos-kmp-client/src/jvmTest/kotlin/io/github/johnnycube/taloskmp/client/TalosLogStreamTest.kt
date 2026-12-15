package io.github.johnnycube.taloskmp.client

import dev.talos.api.common.ContainerDriver
import dev.talos.api.common.Data
import dev.talos.api.common.Metadata
import dev.talos.api.machine.DmesgRequest
import dev.talos.api.machine.LogsContainer
import dev.talos.api.machine.LogsContainersResponse
import dev.talos.api.machine.LogsRequest
import dev.talos.api.machine.Version
import dev.talos.api.machine.VersionInfo
import dev.talos.api.machine.VersionResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class TalosLogStreamTest {
    private val pki = TestPki()
    private val apid = FakeApid(pki)
    private val clientPair = pki.client()
    private val identity = TalosIdentity.Pem(TestPki.pem(clientPair.second), TestPki.goEd25519KeyPem(clientPair.first))

    private fun client(
        vararg endpoints: TalosEndpoint = arrayOf(apid.endpoint),
        callTimeout: Duration = 5.seconds,
        connectTimeout: Duration = callTimeout * 0.9,
        maxLogStreams: Int = GrpcTalosClient.DEFAULT_MAX_LOG_STREAMS,
    ) = TalosClients.create(endpoints.toList(), TestPki.pem(pki.ca), identity) {
        this.callTimeout = callTimeout
        this.connectTimeout = connectTimeout
        this.maxLogStreams = maxLogStreams
    }

    private val version = VersionResponse(listOf(Version(version = VersionInfo(tag = "v1"))))

    private fun data(text: String) = Data(common_bytes = text.encodeUtf8())

    private fun data(bytes: ByteString) = Data(common_bytes = bytes)

    private fun body(request: RecordedRequest): ByteArray = request.body!!.toByteArray().drop(5).toByteArray()

    /** Collects [lines] in the background: what arrived is in the channel, how it ended in the result. */
    private fun CoroutineScope.collect(lines: kotlinx.coroutines.flow.Flow<LogLine>): Pair<Channel<LogLine>, Deferred<Result<Unit>>> {
        val received = Channel<LogLine>(Channel.UNLIMITED)
        val end = async(Dispatchers.Default) {
            runCatching { lines.collect { received.send(it) } }.also { received.close() }
        }
        return received to end
    }

    private suspend fun Channel<LogLine>.next(): LogLine = withTimeout(5.seconds) { receive() }

    /** The threads that run a call right now: the client names them so. Coroutines in debug mode append theirs. */
    private fun callThreads(): Int = Thread.getAllStackTraces().keys.count { it.name.startsWith(ThreadNames.CALL) }

    private fun awaitCallThreads(count: Int): Boolean {
        val deadline = System.nanoTime() + 5_000_000_000
        while (callThreads() != count) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(10)
        }
        return true
    }

    @AfterTest
    fun stop() = apid.close()

    @Test
    fun `followed logs deliver each line when it is complete and cancelling closes the call`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        client().use { talos ->
            val logs = talos.logs("kubelet", node = "192.0.2.101", follow = true, tailLines = 10)
            assertTrue(apid.requests.isEmpty(), "a cold flow sends nothing before it is collected")
            val (lines, end) = collect(logs)
            val stream = streams.next()

            // The chunks end inside a line and inside the three bytes of the euro sign.
            val euro = "price 5 €\n".encodeUtf8()
            stream.send(data("first li"))
            stream.send(data("ne\nsecond line\nthi"), data("rd\n"), data(euro.substring(0, euro.size - 3)))
            assertEquals(listOf("first line", "second line", "third"), List(3) { lines.next().text })
            stream.send(data(euro.substring(euro.size - 3)))
            assertEquals(LogLine("price 5 €"), lines.next())
            assertFalse(end.isCompleted, "a followed stream stays open")

            end.cancelAndJoin()
            assertTrue(stream.awaitClientGone(), "the client reset the stream when its collector was cancelled")
        }
        val request = apid.requests.single()
        assertEquals("192.0.2.101", request.headers["node"])
        assertEquals(
            LogsRequest(namespace = "system", id = "kubelet", driver = ContainerDriver.CONTAINERD, follow = true, tail_lines = 10),
            LogsRequest.ADAPTER.decode(body(request)),
        )
    }

    @Test
    fun `logs without follow end with the stream and its last line`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        client().use { talos ->
            val all = async(Dispatchers.Default) { talos.logs("etcd").toList() }
            val stream = streams.next()
            stream.send(data("one\r\n\ntwo ä\n"), data("no line feed"))
            stream.end()
            assertEquals(listOf("one", "", "two ä", "no line feed"), all.await().map { it.text })
        }
        val sent = LogsRequest.ADAPTER.decode(body(apid.requests.single()))
        // No tailLines asks for everything: -1 on the wire, because Talos reads 0 as "no old line".
        assertEquals(LogsRequest(namespace = "system", id = "etcd", follow = false, tail_lines = -1), sent)
        assertEquals(null, apid.requests.single().headers["node"])
    }

    @Test
    fun `a Kubernetes container log is asked from the CRI`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        client().use { talos ->
            val id = "kube-system/kube-apiserver-cp-01:kube-apiserver:e4209f4dad74"
            // Not in the public API yet, see docs/ROADMAP.md.
            val all = async(Dispatchers.Default) {
                (talos as GrpcTalosClient).logs(
                    id,
                    null,
                    follow = false,
                    tailLines = 0,
                    LogNamespace.KUBERNETES,
                    LogLimits.DEFAULT,
                ).toList()
            }
            streams.next().end()
            assertEquals(emptyList(), all.await())
            assertEquals(
                LogsRequest(namespace = "k8s.io", id = id, driver = ContainerDriver.CRI, tail_lines = 0),
                LogsRequest.ADAPTER.decode(body(apid.requests.single())),
            )
        }
    }

    @Test
    fun `dmesg follows the kernel log`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Dmesg")
        client().use { talos ->
            val (lines, end) = collect(talos.dmesg("n1", follow = true, onlyNew = true))
            val stream = streams.next()
            // One message per kernel record, some with continuation lines.
            stream.send(data("kern:    info: [2026-12-06T17:46:30.054653768Z]: usb 1-1: new device\n SUBSYSTEM=usb\n DEVICE=c189:1\n"))
            stream.send(data("kern:     err: [2026-12-06T17:46:31.1Z]: � oops\n"))
            assertEquals(
                listOf(
                    "kern:    info: [2026-12-06T17:46:30.054653768Z]: usb 1-1: new device",
                    " SUBSYSTEM=usb",
                    " DEVICE=c189:1",
                    "kern:     err: [2026-12-06T17:46:31.1Z]: � oops",
                ),
                List(4) { lines.next().text },
            )
            end.cancelAndJoin()
            assertTrue(stream.awaitClientGone())
        }
        val request = apid.requests.single()
        assertEquals("n1", request.headers["node"])
        assertEquals(DmesgRequest(follow = true, tail = true), DmesgRequest.ADAPTER.decode(body(request)))
    }

    @Test
    fun `bytes that are not UTF-8 and overlong lines are delivered marked`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        client().use { talos ->
            val all = async(Dispatchers.Default) { talos.logs("kubelet", limits = LogLimits(maxLineBytes = 16)).toList() }
            val stream = streams.next()
            stream.send(data(ByteString.of('o'.code.toByte(), 'k'.code.toByte(), 0xFF.toByte(), '\n'.code.toByte())))
            stream.send(data("0123456789abcdefTHE REST"), data(" IS SKIPPED\nshort\n"))
            stream.end()
            assertEquals(
                listOf(LogLine("ok�"), LogLine("0123456789abcdef", truncated = true), LogLine("short")),
                all.await(),
            )
        }
    }

    @Test
    fun `a collector that leaves early closes the call`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        client().use { talos ->
            val first = async(Dispatchers.Default) { talos.logs("kubelet", follow = true).first() }
            val stream = streams.next()
            stream.send(data("one\ntwo\n"))
            assertEquals("one", first.await().text)
            assertTrue(stream.awaitClientGone())
        }
    }

    @Test
    fun `a gRPC status ends the flow with its failure after the lines before it`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs", status = 13, message = "reader failed")
        client().use { talos ->
            val (lines, end) = collect(talos.logs("kubelet", follow = true))
            val stream = streams.next()
            stream.send(data("still fine\nhalf a li"))
            stream.end()
            assertEquals("still fine", lines.next().text)
            val error = assertFailsWith<TalosException.Failed> { end.await().getOrThrow() }
            assertEquals("INTERNAL" to "reader failed", error.status to error.message)
            // The failure is the end: the half line before it is not passed off as a line.
            assertTrue(lines.receiveCatching().isClosed)
        }
    }

    @Test
    fun `a refused call fails the flow with the kind of its status`() = runBlocking<Unit> {
        apid.on("/machine.MachineService/Logs") { FakeApid.status(2, "log \"nosuch\" was not registered") }
        apid.on("/machine.MachineService/Dmesg") { FakeApid.status(7, "not authorized") }
        client().use { talos ->
            // What Talos answers for a log it does not have.
            val unknown = assertFailsWith<TalosException.Failed> { talos.logs("nosuch", follow = true).toList() }
            assertEquals("UNKNOWN" to "log \"nosuch\" was not registered", unknown.status to unknown.message)
            assertFailsWith<TalosException.PermissionDenied> { talos.dmesg(follow = true).toList() }
        }
    }

    @Test
    fun `an error in a message's metadata fails the flow`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        client().use { talos ->
            val (lines, end) = collect(talos.logs("kubelet", "n1", follow = true))
            val stream = streams.next()
            stream.send(data("a line\n"), Data(metadata = Metadata(hostname = "n1", error = "node unreachable")))
            assertEquals("a line", lines.next().text)
            assertEquals("node unreachable", assertFailsWith<TalosException.Failed> { end.await().getOrThrow() }.message)
            assertTrue(stream.awaitClientGone())
        }
    }

    @Test
    fun `a stream that breaks is Unavailable and is not opened again`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        client().use { talos ->
            val (lines, end) = collect(talos.logs("kubelet", follow = true))
            val stream = streams.next()
            stream.send(data("before the break\n"))
            assertEquals("before the break", lines.next().text)
            stream.breakOff()
            val error = assertFailsWith<TalosException.Unavailable> { end.await().getOrThrow() }
            assertTrue(error.message!!.startsWith("the stream from ${apid.endpoint} broke: "), error.message)
        }
        assertEquals(1, apid.requests.size, "the library does not reconnect")
    }

    @Test
    fun `a quiet stream that breaks before its first message moves on to the next endpoint`() = runBlocking<Unit> {
        // Nothing was delivered, so nothing is repeated; and from the client a stream that breaks before the node
        // sent anything looks like an endpoint out of reach.
        FakeApid(pki).use { second ->
            val first = apid.stream("/machine.MachineService/Logs")
            val next = second.stream("/machine.MachineService/Logs")
            client(apid.endpoint, second.endpoint).use { talos ->
                val (lines, end) = collect(talos.logs("kubelet", follow = true, tailLines = 0))
                first.next().breakOff()
                val stream = next.next()
                stream.send(data("from the second endpoint\n"))
                assertEquals("from the second endpoint", lines.next().text)
                end.cancelAndJoin()
            }
        }
        // With no other endpoint it is a failure, and the message does not claim more than is known.
        val only = apid.stream("/machine.MachineService/Dmesg")
        client().use { talos ->
            val (_, end) = collect(talos.dmesg(follow = true, onlyNew = true))
            only.next().breakOff()
            val error = assertFailsWith<TalosException.Unavailable> { end.await().getOrThrow() }
            assertTrue(
                error.message!!.startsWith("cannot reach ${apid.endpoint}, or its stream broke before the first message: "),
                error.message,
            )
        }
    }

    @Test
    fun `an unreachable endpoint is skipped and the next one remembered`() = runBlocking<Unit> {
        val closed = ServerSocket(0).use { TalosEndpoint("127.0.0.1", it.localPort) }
        val streams = apid.stream("/machine.MachineService/Logs")
        apid.answer("/machine.MachineService/Version", version)
        client(closed, apid.endpoint).use { talos ->
            val all = async(Dispatchers.Default) { talos.logs("kubelet").toList() }
            val stream = streams.next()
            stream.send(data("from the second endpoint\n"))
            stream.end()
            assertEquals(listOf(LogLine("from the second endpoint")), all.await())
            // The next call goes straight to the endpoint that answered.
            assertEquals("v1", talos.version().tag)
        }
        assertEquals(2, apid.requests.size)
    }

    @Test
    fun `no endpoint in reach is Unavailable`() = runBlocking<Unit> {
        val closed = ServerSocket(0).use { TalosEndpoint("127.0.0.1", it.localPort) }
        client(closed).use { talos ->
            assertFailsWith<TalosException.Unavailable> { talos.dmesg(follow = true).toList() }
        }
    }

    @Test
    fun `an endpoint that accepts the connection and stays silent in TLS is skipped by every kind of call`() = runBlocking<Unit> {
        // The TCP connection opens and the TLS handshake never gets an answer. The handshake has the connect timeout,
        // not the longer call timeout: otherwise the deadline of the call would end it first and nothing would ever
        // move on to the endpoint that answers.
        ServerSocket(0).use { silent ->
            val streams = apid.stream("/machine.MachineService/Logs")
            apid.answer("/machine.MachineService/Version", version)
            fun talos() = client(
                TalosEndpoint("127.0.0.1", silent.localPort),
                apid.endpoint,
                callTimeout = 20.seconds,
                connectTimeout = 2.seconds,
            )
            val unary = async(Dispatchers.Default) { talos().use { it.version().tag } }
            val finite = async(Dispatchers.Default) { talos().use { it.logs("finite").toList().map(LogLine::text) } }
            val followed = async(Dispatchers.Default) { talos().use { it.logs("followed", follow = true).first().text } }
            repeat(2) {
                val stream = streams.next()
                stream.send(data("from the endpoint that answers\n"))
                stream.end()
            }
            withTimeout(10.seconds) {
                assertEquals("v1", unary.await())
                assertEquals(listOf("from the endpoint that answers"), finite.await())
                assertEquals("from the endpoint that answers", followed.await())
            }
        }
    }

    @Test
    fun `a quiet followed stream outlives the call timeout`() = runBlocking<Unit> {
        // Like apid, the headers come only with the first message, long after the call timeout.
        val streams = apid.stream("/machine.MachineService/Logs", headersDelayMillis = 3000)
        client(callTimeout = 2.seconds).use { talos ->
            val (lines, end) = collect(talos.logs("kubelet", follow = true, tailLines = 0))
            val stream = streams.next()
            delay(4000)
            assertFalse(end.isCompleted, "quiet is not a failure")
            stream.send(data("at last\n"))
            assertEquals("at last", lines.next().text)
            delay(2500)
            stream.send(data("and again\n"))
            assertEquals("and again", lines.next().text)
            end.cancelAndJoin()
        }
    }

    @Test
    fun `without follow a stream that stops sending ends with DeadlineExceeded`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        client(callTimeout = 3.seconds).use { talos ->
            val (lines, end) = collect(talos.logs("kubelet"))
            val stream = streams.next()
            stream.send(data("then nothing\n"))
            assertEquals("then nothing", lines.next().text)
            assertFailsWith<TalosException.DeadlineExceeded> { end.await().getOrThrow() }
            assertTrue(stream.awaitClientGone())
        }
    }

    @Test
    fun `a slow collector loses the oldest lines and learns how many while the stream keeps flowing`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        client().use { talos ->
            val goOn = CountDownLatch(1)
            val received = mutableListOf<LogLine>()
            val limits = LogLimits(maxBufferedBytes = 64 * 1024)
            val collector = async(Dispatchers.Default) {
                talos.logs("kubelet", follow = true, limits = limits).collect { line ->
                    received += line
                    // The collector takes its first line and stalls.
                    if (received.size == 1) goOn.await(60, TimeUnit.SECONDS)
                }
            }
            val stream = streams.next()
            // 20 MiB, more than the HTTP/2 flow-control window of the connection (16 MiB): if the client read at the
            // pace of its collector, the server could not write this.
            val linesPerMessage = 160
            val messages = 1280
            var number = 0
            repeat(messages) {
                val text =
                    buildString { repeat(linesPerMessage) { append("line %08d ".format(number++)).append("x".repeat(88)).append('\n') } }
                assertTrue(stream.send(data(text)), "the server wrote message $it while the collector stalled")
            }
            // Every other call still gets through on the same connection.
            apid.answer("/machine.MachineService/Version", version)
            assertEquals("v1", talos.version().tag)
            assertEquals(listOf(0, 0), apid.requests.map { it.connectionIndex }, "the stream and the call share a connection")

            goOn.countDown()
            stream.end()
            collector.await()

            val total = linesPerMessage * messages
            assertEquals("line %08d ".format(total - 1), received.last().text.take(14))
            // Nothing is out of order, and what is missing is accounted for, line by line.
            var expected = 0
            for (line in received) {
                expected += line.skippedBefore
                assertEquals("line %08d ".format(expected), line.text.take(14))
                expected++
            }
            assertEquals(total, expected)
            // For the server to write 20 MiB into a window of 16, the client read at least 4 MiB (some 40 000 lines)
            // while its collector held one line and the buffer some 400.
            assertTrue(received.sumOf { it.skippedBefore } > 10_000, "skipped ${received.sumOf { it.skippedBefore }} lines")
        }
    }

    @Test
    fun `followed streams do not use up the calls to their endpoint`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        apid.answer("/machine.MachineService/Version", version)
        client().use { talos ->
            // OkHttp runs five calls per host at a time; a followed stream is a call that does not end.
            val followed = List(8) { collect(talos.logs("service-$it", follow = true)) }
            val open = List(8) { streams.next() }
            assertEquals("v1", talos.version().tag)
            open.forEachIndexed { index, stream -> stream.send(data("hello $index\n")) }
            assertEquals(8, followed.map { it.first.next().text }.toSet().size)
            followed.forEach { it.second.cancelAndJoin() }
        }
    }

    @Test
    fun `closing the client ends its followed streams`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Dmesg")
        val talos = client()
        val (lines, end) = collect(talos.dmesg(follow = true))
        val stream = streams.next()
        stream.send(data("kern: info: up\n"))
        assertEquals("kern: info: up", lines.next().text)
        talos.close()
        val error = assertFailsWith<TalosException.Unavailable> { withTimeout(5.seconds) { end.await() }.getOrThrow() }
        assertEquals("the client was closed", error.message)
        assertTrue(stream.awaitClientGone())
        assertFailsWith<TalosException.Unavailable> { talos.logs("kubelet").toList() }
    }

    @Test
    fun `streams that were given up leave nothing behind`() = runBlocking<Unit> {
        val prompt = apid.stream("/machine.MachineService/Logs")
        // Like apid, which sends the response headers with the first message: these calls are given up before.
        val late = apid.stream("/machine.MachineService/Dmesg", headersDelayMillis = 1000)
        client().use { talos ->
            // More rounds than the client has places for streams: one that kept its place or its thread would show.
            var lastLate: FakeStream? = null
            repeat(70) { round ->
                if (round % 2 == 0) {
                    val (lines, end) = collect(talos.logs("kubelet", follow = true))
                    val stream = prompt.next()
                    stream.send(data("line $round\n"))
                    assertEquals("line $round", lines.next().text)
                    end.cancelAndJoin()
                } else {
                    val (_, end) = collect(talos.dmesg(follow = true))
                    lastLate = late.next()
                    end.cancelAndJoin()
                }
            }
            assertTrue(lastLate!!.awaitClientGone(), "the server saw the client give up the call it had not answered yet")
            assertTrue(awaitCallThreads(0), "${callThreads()} threads still run a call")

            val (lines, end) = collect(talos.logs("kubelet", follow = true))
            val stream = prompt.next()
            stream.send(data("still works\n"))
            assertEquals("still works", lines.next().text)
            assertEquals(1, callThreads(), "a running stream holds one thread")
            end.cancelAndJoin()
            assertTrue(awaitCallThreads(0))
        }
    }

    @Test
    fun `a connection the pings give up on is closed without a word in the log`() = runBlocking<Unit> {
        apid.answer("/machine.MachineService/Version", version)
        JulCapture().use { log ->
            SilentPath(apid.endpoint.port).use { path ->
                var sockets: ClientSockets? = null
                val endpoints = listOf(TalosEndpoint("127.0.0.1", path.port))
                TalosClients.create(endpoints, TestPki.pem(pki.ca), identity, 5.seconds, 5.seconds, 64, keepalive = 1.seconds) { _, s ->
                    sockets = s
                }.use { talos ->
                    assertEquals("v1", talos.version().tag)
                    assertEquals(1, sockets!!.openSockets())

                    // The peer freezes: OkHttp's pinger gives the connection up after a ping without an answer, from
                    // its own thread, not the reader's. The socket must go with it, not when TCP gives up.
                    path.swallow()
                    val deadline = System.nanoTime() + 8_000_000_000
                    while (sockets!!.openSockets() > 0 && System.nanoTime() < deadline) delay(20)
                    assertEquals(0, sockets!!.openSockets(), "the socket of the connection given up is closed")
                    delay(300)
                    assertEquals(emptyList(), log.atLeast(Level.WARNING))
                }
            }
        }
    }

    @Test
    fun `a connection that died without a word ends a followed stream`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        SilentPath(apid.endpoint.port).use { path ->
            // The client pings its connections: every second here, every six minutes outside the tests.
            val endpoints = listOf(TalosEndpoint("127.0.0.1", path.port))
            TalosClients.create(endpoints, TestPki.pem(pki.ca), identity, 5.seconds, 5.seconds, 64, keepalive = 1.seconds).use { talos ->
                val (lines, end) = collect(talos.logs("kubelet", follow = true))
                val stream = streams.next()
                stream.send(data("alive\n"))
                assertEquals("alive", lines.next().text)
                delay(2500)
                assertFalse(end.isCompleted, "pings that are answered change nothing")

                // The path goes dead as a NAT that forgot the connection does: nothing arrives, nothing says so.
                path.swallow()
                val error = assertFailsWith<TalosException.Unavailable> { withTimeout(10.seconds) { end.await() }.getOrThrow() }
                assertTrue(error.message!!.startsWith("the stream from 127.0.0.1:${path.port} broke: "), error.message)
            }
        }
    }

    @Test
    fun `closing the client ends a stream that waits for a place`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        val talos = client(maxLogStreams = 1)
        val running = collect(talos.logs("kubelet", follow = true))
        streams.next()
        val waiting = collect(talos.logs("etcd", follow = true))
        assertFalse(streams.arrives(300))
        talos.close()
        val error = assertFailsWith<TalosException.Unavailable> { withTimeout(5.seconds) { waiting.second.await() }.getOrThrow() }
        assertEquals("the client was closed", error.message)
        assertFailsWith<TalosException.Unavailable> { withTimeout(5.seconds) { running.second.await() }.getOrThrow() }
        assertEquals(1, apid.requests.size)
    }

    @Test
    fun `closing the client closes its connections`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        apid.answer("/machine.MachineService/Version", version)
        repeat(12) { round ->
            val talos = client()
            assertEquals("v1", talos.version().tag)
            // Closed with a followed stream running, with one that waits for its first message, and idle.
            val running = if (round % 3 != 2) collect(talos.logs("kubelet", follow = true)) else null
            if (running != null) {
                val stream = streams.next()
                if (round % 3 == 0) {
                    stream.send(data("line\n"))
                    assertEquals("line", running.first.next().text)
                }
            }
            talos.close()
            running?.second?.await()
        }
        // The server sees every connection go, at once and not when a keep-alive runs out.
        assertTrue(apid.awaitNoConnections(), "${apid.openConnections()} connections stayed open")
    }

    @Test
    fun `at its limit of streams a client makes a further one wait and nothing else`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        apid.answer("/machine.MachineService/Version", version)
        client(callTimeout = 2.seconds).use { talos ->
            val running = List(64) { collect(talos.logs("service-$it", follow = true)) }
            repeat(64) { streams.next() }

            // The 65th waits for a place; its call does not go out. Other calls are not held up.
            val waiting = collect(talos.logs("one-too-many", follow = true))
            assertFalse(streams.arrives(500), "the stream over the limit was opened")
            assertEquals("v1", talos.version().tag)
            // Cancelling the one that waits returns at once.
            withTimeout(1.seconds) { waiting.second.cancelAndJoin() }

            // A read without follow does not wait forever, and says what it waited for.
            val error = assertFailsWith<TalosException.DeadlineExceeded> { talos.logs("finite").toList() }
            assertEquals("no log stream became free within 2s: 64 are running", error.message)

            // A place that becomes free lets the next one in.
            val patient = collect(talos.logs("patient", follow = true))
            assertFalse(streams.arrives(300))
            running[0].second.cancelAndJoin()
            val stream = streams.next()
            stream.send(data("in at last\n"))
            assertEquals("in at last", patient.first.next().text)

            patient.second.cancelAndJoin()
            running.forEach { it.second.cancelAndJoin() }
        }
        // Neither the cancelled stream nor the one that gave up ever reached the server.
        val asked = apid.requests.filter { it.url.encodedPath.endsWith("/Logs") }.map { LogsRequest.ADAPTER.decode(body(it)).id }
        assertEquals(65, asked.size)
        assertFalse("one-too-many" in asked || "finite" in asked)
    }

    @Test
    fun `closing the client ends its connections without a word in the log`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        apid.answer("/machine.MachineService/Version", version)
        JulCapture().use { log ->
            repeat(12) { round ->
                var pool: okhttp3.ConnectionPool? = null
                var sockets: ClientSockets? = null
                val talos = TalosClients.create(
                    listOf(apid.endpoint),
                    TestPki.pem(pki.ca),
                    identity,
                    5.seconds,
                    5.seconds,
                    64,
                    keepalive = null,
                    // Long enough never to be what closes a socket here: the connections have to close themselves.
                    closeGrace = 30.seconds,
                ) { h, s ->
                    pool = h.connectionPool
                    sockets = s
                }
                assertEquals("v1", talos.version().tag)
                // Closed with a followed stream running, with one that waits for its first message, and idle.
                val running = if (round % 3 != 2) collect(talos.logs("kubelet", follow = true)) else null
                if (running != null) {
                    val stream = streams.next()
                    if (round % 3 == 0) {
                        stream.send(data("line\n"))
                        assertEquals("line", running.first.next().text)
                    }
                }
                assertEquals(1, sockets!!.openSockets())
                talos.close()
                // Within moments, not when a keep-alive runs out (the bound is generous for a loaded machine).
                val deadline = System.nanoTime() + 10_000_000_000
                while ((sockets!!.openSockets() > 0 || pool!!.connectionCount() > 0) && System.nanoTime() < deadline) {
                    Thread.sleep(5)
                }
                assertEquals(0, sockets!!.openSockets(), "round $round: the client's socket is open")
                assertEquals(0, pool!!.connectionCount(), "round $round: the pool holds a connection")
                running?.second?.await()
                assertTrue(apid.awaitNoConnections(), "round $round: the server still has the connection")
            }
            assertTrue(apid.awaitNoConnections(), "${apid.openConnections()} connections stayed open")
            // The threads that read the connections are done by now; whatever they had to say is in the log.
            Thread.sleep(200)
            assertEquals(emptyList(), log.atLeast(Level.WARNING))
            // Every connection ended in TLS, with the client's close_notify, not by a socket that went away.
            val closeNotifies = log.records.count {
                it.loggerName.endsWith("ProvTlsClient") && it.message.contains("raised warning(1) close_notify(0)")
            }
            assertEquals(12, closeNotifies, log.atLeast(Level.FINE).joinToString("\n"))
        }
    }

    @Test
    fun `log ids are listed sorted`() = runBlocking<Unit> {
        apid.answer(
            "/machine.MachineService/LogsContainers",
            LogsContainersResponse(listOf(LogsContainer(ids = listOf("machined", "controller-runtime", "kubelet")))),
        )
        client().use { talos ->
            assertEquals(listOf("controller-runtime", "kubelet", "machined"), talos.logIds("n1"))
        }
        assertEquals("n1", apid.requests.single().headers["node"])
    }

    @Test
    fun `invalid arguments are refused before any call`() = runBlocking<Unit> {
        client().use { talos ->
            assertFailsWith<IllegalArgumentException> { talos.logs(" ") }
            assertFailsWith<IllegalArgumentException> { talos.logs("kubelet", tailLines = -1) }
            assertFailsWith<IllegalArgumentException> { talos.logs("kubelet", node = "a,b") }
            assertFailsWith<IllegalArgumentException> { talos.dmesg(node = " ") }
            assertFailsWith<IllegalArgumentException> { LogLimits(maxLineBytes = 3) }
            assertFailsWith<IllegalArgumentException> { LogLimits(maxLineBytes = 1024 * 1024 + 1) }
            assertFailsWith<IllegalArgumentException> { LogLimits(maxBufferedBytes = 0) }
        }
        assertTrue(apid.requests.isEmpty())
    }
}

/** A TCP path to [target] that can die the silent way: its connections stay open and nothing passes any more. */
private class SilentPath(private val target: Int) : AutoCloseable {
    private val server = ServerSocket(0)
    private val sockets = CopyOnWriteArrayList<Socket>()

    @Volatile
    private var swallowing = false

    val port: Int get() = server.localPort

    init {
        thread(isDaemon = true) {
            try {
                while (true) {
                    val client = server.accept()
                    val upstream = Socket("127.0.0.1", target)
                    sockets += listOf(client, upstream)
                    pump(client, upstream)
                    pump(upstream, client)
                }
            } catch (_: IOException) {
                // Closed.
            }
        }
    }

    private fun pump(from: Socket, to: Socket) = thread(isDaemon = true) {
        try {
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = from.getInputStream().read(buffer)
                if (read < 0) break
                if (!swallowing) {
                    to.getOutputStream().write(buffer, 0, read)
                    to.getOutputStream().flush()
                }
            }
        } catch (_: IOException) {
            // One side is gone.
        }
    }

    fun swallow() {
        swallowing = true
    }

    override fun close() {
        server.close()
        sockets.forEach { it.close() }
    }
}
