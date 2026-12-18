package io.github.johnnycube.taloskmp.client

import cosi.resource.ListResponse
import cosi.resource.Resource
import cosi.resource.Spec
import dev.talos.api.common.Data
import dev.talos.api.machine.Reboot
import dev.talos.api.machine.RebootResponse
import dev.talos.api.machine.Version
import dev.talos.api.machine.VersionInfo
import dev.talos.api.machine.VersionResponse
import dev.talos.api.resource.definitions.cluster.MemberSpec
import io.github.johnnycube.taloskmp.writes.SendCheck
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import okhttp3.Headers.Companion.headersOf
import okio.Buffer
import okio.GzipSink
import okio.buffer
import java.net.ProxySelector
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * An endpoint that answers with something the client cannot or will not read: [TalosException.Protocol] for a read, with no
 * other endpoint asked, and an unknown outcome for a write. Nothing of it is thrown on a thread of OkHttp, where no caller
 * could catch it and Android would end the app.
 */
class AnswersTest {
    private val pki = TestPki()
    private val apid = FakeApid(pki)
    private val other = FakeApid(pki)
    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private val handlerBefore = Thread.getDefaultUncaughtExceptionHandler()

    init {
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
    }

    private fun client(first: TalosEndpoint = apid.endpoint): TalosClient {
        val (keys, certificate) = pki.client("os:admin")
        val identity = TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
        return TalosClients.create(listOf(first, other.endpoint), TestPki.pem(pki.ca), identity) { callTimeout = 10.seconds }
    }

    @AfterTest
    fun stop() {
        Thread.setDefaultUncaughtExceptionHandler(handlerBefore)
        apid.close()
        other.close()
    }

    /** An OK answer with [body] as its bytes, frame headers included. */
    private fun raw(body: Buffer, vararg headers: String): MockResponse {
        val builder = MockResponse.Builder().addHeader("content-type", "application/grpc").body(body)
            .trailers(headersOf("grpc-status", "0"))
        headers.asList().chunked(2).forEach { (name, value) -> builder.addHeader(name, value) }
        return builder.build()
    }

    private fun frame(message: ByteArray, flag: Int = 0, length: Int = message.size): Buffer =
        Buffer().writeByte(flag).writeInt(length).write(message)

    private fun gzip(bytes: Buffer): Buffer = Buffer().also { out -> GzipSink(out).buffer().use { it.writeAll(bytes) } }

    private fun field(number: Int, value: ByteArray) = byteArrayOf((number shl 3 or 2).toByte(), value.size.toByte()) + value

    private suspend fun refused(call: suspend (TalosClient) -> Any?): TalosException.Protocol {
        val error = client().use { talos -> assertFailsWith<TalosException.Protocol> { call(talos) } }
        assertEquals(emptyList<Throwable>(), uncaught.toList(), "thrown where no caller can catch it")
        assertTrue(other.requests.isEmpty(), "the endpoint answered: no other one is asked")
        return error
    }

    @Test
    fun `a time out of range is a protocol failure`() = runBlocking<Unit> {
        // Timestamp.seconds = Long.MAX_VALUE, as a varint.
        val time = byteArrayOf(8) + ByteArray(8) { -1 } + 0x7f
        val status = field(1, field(1, field(7, time)))
        apid.on("/cosi.resource.State/Get") { raw(frame(status)) }
        refused { it.machineStatus("n1") }
        val services = field(1, field(2, field(1, "kubelet".toByteArray()) + field(4, field(4, time))))
        apid.on("/machine.MachineService/ServiceList") { raw(frame(services)) }
        refused { it.services("n1") }
        apid.on("/cosi.resource.State/List") { raw(frame(status)) }
        refused { it.disks("n1") }
    }

    @Test
    fun `bytes that are no protobuf are a protocol failure`() = runBlocking<Unit> {
        val junk = ByteArray(16) { -1 }
        apid.on(VERSION) { raw(frame(junk)) }
        apid.on("/cosi.resource.State/List") { raw(frame(junk)) }
        apid.on("/machine.MachineService/Logs") { raw(frame(junk)) }
        refused { it.version("n1") }
        refused { it.disks("n1") }
        refused { it.logs("kubelet", "n1").toList() }
    }

    @Test
    fun `a write whose answer cannot be read has an unknown outcome`() = runBlocking<Unit> {
        val answers = listOf(
            raw(frame(ByteArray(16) { -1 })),
            raw(frame(gzip(Buffer()).readByteArray(), flag = 1), "grpc-encoding", "gzip"),
            raw(frame(ByteArray(8), length = LIMIT + 1)),
            raw(Buffer()),
        )
        for (answer in answers) {
            apid.on(FakeWrites.REBOOT) { answer }
            val unknown = client().use { talos ->
                assertFailsWith<TalosException.UnknownOutcome> { talos.writer(SendCheck.Always).reboot("n1") }
            }
            assertIs<TalosException.Protocol>(unknown.cause)
        }
        assertEquals(answers.size, apid.requests.size)
        assertTrue(other.requests.isEmpty() && uncaught.isEmpty())
    }

    /**
     * [call] on a client whose first endpoint is behind a proxy that answers CONNECT with no HTTP. OkHttp throws a
     * ProtocolException for it, as Wire does for an answer without a message, but nothing has left for the endpoint: the next
     * one is asked, once.
     */
    private suspend fun <T> behindABrokenProxy(call: suspend (TalosClient) -> T): T {
        val host = "apid.proxied.invalid"
        val before = ProxySelector.getDefault()
        ConnectProxy(target = null, refusal = "NONSENSE\r\n\r\n").use { proxy ->
            ProxySelector.setDefault(proxy.selectorFor(host, before))
            try {
                return client(TalosEndpoint(host)).use { call(it) }
            } finally {
                ProxySelector.setDefault(before)
                assertEquals(1, proxy.requests.size)
                assertTrue(uncaught.isEmpty())
            }
        }
    }

    @Test
    fun `a read goes on to the next endpoint after a broken proxy`() = runBlocking<Unit> {
        other.answer(VERSION, VersionResponse(listOf(Version(version = VersionInfo(tag = "v1")))))
        assertEquals("v1", behindABrokenProxy { it.version("n1") }.tag)
        assertEquals(1, other.requests.size)
    }

    @Test
    fun `a write goes on to the next endpoint after a broken proxy, and is sent once`() = runBlocking<Unit> {
        other.answer(FakeWrites.REBOOT, RebootResponse(listOf(Reboot())))
        behindABrokenProxy { it.writer(SendCheck.Always).reboot("n1") }
        assertEquals(listOf(FakeWrites.REBOOT), other.requests.map { it.url.encodedPath })
    }

    @Test
    fun `an answer to a call for one message has one`() = runBlocking<Unit> {
        val version = VersionResponse(listOf(Version(version = VersionInfo(tag = "v1"))))
        apid.on(VERSION) { FakeApid.ok(version, version) }
        refused { it.version("n1") }
        apid.on(VERSION) { FakeApid.ok() }
        refused { it.version("n1") }
    }

    @Test
    fun `no call asks for a compressed answer`() = runBlocking<Unit> {
        apid.answer(VERSION, VersionResponse(listOf(Version(version = VersionInfo(tag = "v1")))))
        apid.answer("/machine.MachineService/Logs", Data())
        apid.writes(FakeWrites())
        client().use { talos ->
            talos.version("n1")
            talos.logs("kubelet", "n1").toList()
            talos.writer(SendCheck.Always).reboot("n1")
        }
        assertEquals(3, apid.requests.size)
        for (request in apid.requests) {
            assertEquals(null, request.headers["grpc-accept-encoding"])
            // Without one OkHttp asks for gzip itself, and unpacks it without a limit.
            assertEquals("identity", request.headers["accept-encoding"])
        }
    }

    @Test
    fun `a compressed answer is refused before it is unpacked`() = runBlocking<Unit> {
        val version = VersionResponse(listOf(Version(version = VersionInfo(tag = "v1")))).encode()
        apid.on(VERSION) { raw(frame(gzip(Buffer().write(version)).readByteArray(), flag = 1), "grpc-encoding", "gzip") }
        assertTrue("compressed" in refused { it.version("n1") }.message.orEmpty())
        // The other way to compress, by HTTP, which OkHttp would undo by itself.
        apid.on(VERSION) { raw(gzip(frame(version)), "content-encoding", "gzip") }
        refused { it.version("n1") }
        apid.on("/machine.MachineService/Logs") { raw(frame(gzip(Buffer()).readByteArray(), flag = 1), "grpc-encoding", "gzip") }
        refused { it.logs("kubelet", "n1").toList() }
    }

    @Test
    fun `a message larger than Talos sends is refused by its announced size`() = runBlocking<Unit> {
        // The rest of it would never come: the refusal does not wait for it.
        apid.on(VERSION) {
            raw(frame(ByteArray(8), length = LIMIT + 1)).newBuilder().throttleBody(64, 1, TimeUnit.SECONDS).build()
        }
        assertTrue("$LIMIT" in refused { it.version("n1") }.message.orEmpty())
        // A length above Int.MAX_VALUE is not a negative one.
        apid.on(VERSION) { raw(frame(ByteArray(8), length = -1)) }
        refused { it.version("n1") }
        // The second message of a stream counts as the first does.
        apid.on("/cosi.resource.State/List") {
            raw(frame(ListResponse().encode()).apply { writeAll(frame(ByteArray(8), length = LIMIT + 1)) })
        }
        refused { it.disks("n1") }
    }

    @Test
    fun `a message of exactly 32 MiB is read`() = runBlocking<Unit> {
        fun answer(length: Int) = VersionResponse(listOf(Version(version = VersionInfo(tag = "x".repeat(length)))))
        val length = LIMIT - (answer(LIMIT - 100).encode().size - (LIMIT - 100))
        assertEquals(LIMIT, answer(length).encode().size)
        apid.on(VERSION) { FakeApid.ok(answer(length)) }
        assertEquals(length, client().use { it.version("n1") }.tag.length)
    }

    @Test
    fun `cluster members and fields the client does not know count towards the 32 MiB of a list`() = runBlocking<Unit> {
        val mib = "x".repeat(1024 * 1024)
        val member = ListResponse(Resource(spec = Spec(proto_spec = MemberSpec(hostname = mib).encodeByteString())))
        apid.answer("/cosi.resource.State/List", *Array(33) { member })
        refused { it.clusterMembers("n1") }
        // Field 99 with a MiB of bytes: the tag and the length as varints, then the bytes.
        val field = Buffer().writeByte(99 shl 3 or 2 and 0x7f or 0x80).writeByte(99 shr 4)
            .write(byteArrayOf(-128, -128, 64)).write(mib.toByteArray())
        val unknown = ListResponse(unknownFields = field.readByteString())
        apid.answer("/cosi.resource.State/List", *Array(33) { unknown })
        refused { it.disks("n1") }
    }

    private companion object {
        const val VERSION = "/machine.MachineService/Version"
        const val LIMIT = 32 * 1024 * 1024
    }
}
