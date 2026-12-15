package io.github.johnnycube.taloskmp.client

import com.squareup.wire.GrpcClient
import com.squareup.wire.GrpcMethod
import com.squareup.wire.ProtoAdapter
import dev.talos.api.machine.RebootRequest
import dev.talos.api.machine.RebootResponse
import dev.talos.api.machine.VersionResponse
import io.github.johnnycube.taloskmp.writes.SendCheck
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okio.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The transports of `TalosClients` send only the client's read methods, and a write only with the write gate of
 * GrpcTalosClient's `write`: what source rules cannot see (a path built at run time, a method under another name) is
 * refused before it leaves.
 */
class PathGuardTest {
    private val pki = TestPki()
    private val writes = FakeWrites()
    private val apid = FakeApid(pki).also { it.writes(writes) }

    @AfterTest
    fun stop() = apid.close()

    private var inspected: OkHttpClient? = null

    private fun client(): GrpcTalosClient {
        val (keys, certificate) = pki.client("os:admin")
        val identity = TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
        return TalosClients.create(
            listOf(apid.endpoint),
            TestPki.pem(pki.ca),
            identity,
            callTimeout = 5.seconds,
            connectTimeout = 5.seconds,
            maxLogStreams = 4,
            keepalive = null,
            inspect = { http, _ -> inspected = http },
        ) as GrpcTalosClient
    }

    @Suppress("UNCHECKED_CAST")
    private fun GrpcTalosClient.transports(): List<TalosTransport> =
        GrpcTalosClient::class.java.getDeclaredField("transports").apply { isAccessible = true }.get(this) as List<TalosTransport>

    private fun refused(e: Throwable): String? = generateSequence(e) {
        it.cause
    }.filterIsInstance<PathRefusedException>().firstOrNull()?.path

    @Test
    fun aWriteBuiltAtRunTimeIsRefusedOnBothClientsOfATransport() = runBlocking<Unit> {
        // The review's FV: the Reboot path built at run time, under a method of another name, over the raw transport.
        val method = GrpcMethod("/machine.MachineService/" + "toobeR".reversed(), RebootRequest.ADAPTER, RebootResponse.ADAPTER)
        client().use { client ->
            val transport = client.transports().single()
            for (grpc in listOf(transport.calls, transport.streams)) {
                val call = grpc.newCall(method)
                call.requestMetadata = mapOf("node" to "n1")
                val e = assertFailsWith<IOException> { call.execute(RebootRequest()) }
                assertEquals("/machine.MachineService/Reboot", refused(e))
                // A gate it made up is no gate.
                val forged = grpc.newCall(method)
                forged.requestMetadata = mapOf("node" to "n1", WRITE_GATE_HEADER to "0".repeat(32))
                assertEquals("/machine.MachineService/Reboot", refused(assertFailsWith<IOException> { forged.execute(RebootRequest()) }))
            }
        }
        assertEquals(emptyList(), apid.requests.map { it.url.encodedPath })
        assertEquals(emptyList(), writes.received)
    }

    @Test
    fun everyOtherSpellingOfAPathIsRefused() = runBlocking<Unit> {
        // The review's GA: what a path can carry besides a read method. A query or a fragment is refused whatever the
        // path before it, so nothing rides behind a read method.
        val spellings = listOf(
            "/machine.MachineService/Version?/Reboot",
            "/machine.MachineService/Version#/Reboot",
            "/machine.MachineService/Version?x",
            "/machine.MachineService/Reboot/",
            "/machine.MachineService/reboot",
            "/Machine.MachineService/Reboot",
            "/machine.MachineService/%52eboot",
            "/machine.MachineService/Version/../Reboot",
            "/machine.MachineService/Version/%2e%2e/Reboot",
            "//machine.MachineService/Reboot",
            "machine.MachineService/Reboot",
            "/machine.MachineService//Reboot",
            "/machine.MachineService/Reboot;x",
            "/machine.MachineService/Version%3F/Reboot",
            "/machine.MachineService/Version/",
            "/machine.MachineService/version",
        )
        client().use { client ->
            val transport = client.transports().single()
            for (grpc in listOf(transport.calls, transport.streams)) {
                for (path in spellings) {
                    val call = grpc.newCall(GrpcMethod(path, RebootRequest.ADAPTER, RebootResponse.ADAPTER))
                    call.requestMetadata = mapOf("node" to "n1")
                    assertNotNull(refused(assertFailsWith<IOException>(path) { call.execute(RebootRequest()) }), path)
                }
                // A gate on a read path, a gate under another case or name, an empty one: none is the gate.
                for (metadata in listOf(
                    mapOf(WRITE_GATE_HEADER to "x"),
                    mapOf(WRITE_GATE_HEADER.uppercase() to "0".repeat(32)),
                    mapOf(WRITE_GATE_HEADER to ""),
                    mapOf("$WRITE_GATE_HEADER-bin" to "AAAA"),
                )) {
                    for (path in listOf("/machine.MachineService/Version", "/machine.MachineService/Reboot")) {
                        val call = grpc.newCall(GrpcMethod(path, ProtoAdapter.EMPTY, ProtoAdapter.EMPTY))
                        call.requestMetadata = metadata + ("node" to "n1")
                        if (path.endsWith("Version") && WRITE_GATE_HEADER !in metadata.keys.map { it.lowercase() }) continue
                        assertNotNull(refused(assertFailsWith<IOException>("$path $metadata") { call.execute(Unit) }), "$path $metadata")
                    }
                }
            }
        }
        assertEquals(emptyList(), apid.requests.map { it.url.toString() })
        assertEquals(emptyList(), writes.received)
    }

    @Test
    fun aMethodOffTheReadListIsRefused() = runBlocking<Unit> {
        val containers = GrpcMethod("/machine.MachineService/Containers", ProtoAdapter.EMPTY, VersionResponse.ADAPTER)
        client().use { client ->
            val e = assertFailsWith<IOException> { client.transports().single().calls.newCall(containers).execute(Unit) }
            assertEquals("/machine.MachineService/Containers", refused(e))
        }
        assertEquals(emptyList(), apid.requests.map { it.url.encodedPath })
    }

    /** Talos's third write is not in this version: no transport lets it out, not even with the writer's own gate. */
    @Test
    fun anUpgradeIsRefusedWithTheWriteGateToo() {
        val gate = Class.forName("io.github.johnnycube.taloskmp.client.GrpcTalosClientKt").getDeclaredField("WRITE_GATE")
            .apply { isAccessible = true }.get(null) as String
        assertTrue(
            admits("/machine.MachineService/Reboot", gate) && admits("/machine.MachineService/Shutdown", gate),
            "the gate is the gate",
        )
        for (path in listOf("/machine.MachineService/Upgrade", "/machine.LifecycleService/Upgrade", "/machine.MachineService/Reset")) {
            assertFalse(admits(path, gate), path)
            assertFalse(admits(path, null), path)
        }
    }

    @Test
    fun theWriterPassesAndItsGateNeverLeaves() = runBlocking<Unit> {
        client().use { client ->
            // FakeApid has no Version here: it answers UNIMPLEMENTED, after the request reached it.
            assertFailsWith<TalosException> { client.version("n1") }
            client.writer(SendCheck.Always).reboot("n1")
        }
        assertEquals(listOf("/machine.MachineService/Version", "/machine.MachineService/Reboot"), apid.requests.map { it.url.encodedPath })
        assertEquals(1, writes.received.size)
        for (request in apid.requests) assertNull(request.headers[WRITE_GATE_HEADER], "the write gate left the device")
    }

    @Test
    fun aTransportNotMarkedGuardedSendsNoGateSoItsWritesFailClosed() = runBlocking<Unit> {
        // The same guarded OkHttp client, under a transport GrpcTalosClient was not told is guarded: the writer adds
        // no gate, and the guard lets no write out. Nothing is sent, and no further endpoint is tried.
        val guarded = client()
        val http = assertNotNull(inspected)
        val grpc = GrpcClient.Builder().client(http).baseUrl(apid.endpoint.baseUrl).build()
        val unguarded = GrpcTalosClient(listOf(TalosTransport(apid.endpoint, grpc), TalosTransport(apid.endpoint, grpc)), 5.seconds)
        try {
            val e = assertFailsWith<TalosFenceRefusedException> { unguarded.writer(SendCheck.Always).reboot("n1") }
            assertEquals("/machine.MachineService/Reboot", refused(e))
            assertEquals("/machine.MachineService/Reboot", e.path)
            assertTrue("nothing was sent" in e.message.orEmpty())
            // A read is a read either way.
            assertFailsWith<TalosException> { unguarded.version("n1") }
        } finally {
            unguarded.close()
            guarded.close()
        }
        assertEquals(listOf("/machine.MachineService/Version"), apid.requests.map { it.url.encodedPath })
        assertEquals(emptyList(), writes.received)
    }

    @Test
    fun aReadTheTransportRefusesIsAFaultNotAnUnreachableEndpoint() = runBlocking<Unit> {
        // A transport that refuses everything, as the guard refuses a read method missing from the allow-list: the
        // read fails at once with TalosFenceRefusedException, an IllegalStateException, and does not move on to the
        // next endpoint; a log stream too.
        val refusing = OkHttpClient.Builder().addInterceptor { chain ->
            throw PathRefusedException(chain.request().url.encodedPath)
        }.build()
        val grpc = GrpcClient.Builder().client(refusing).baseUrl(apid.endpoint.baseUrl).build()
        val client = GrpcTalosClient(listOf(TalosTransport(apid.endpoint, grpc), TalosTransport(apid.endpoint, grpc)), 5.seconds)
        client.use {
            val e = assertFailsWith<TalosFenceRefusedException> { it.version("n1") }
            assertEquals("/machine.MachineService/Version", refused(e))
            assertIs<IllegalStateException>(e, "a catch of IllegalStateException still catches it")
            assertFalse(TalosException::class.java.isInstance(e), "a bug of the library is no answer of a node")
            val logs = assertFailsWith<TalosFenceRefusedException> { it.logIds("n1") }
            assertEquals("/machine.MachineService/LogsContainers", refused(logs))
            val dmesg = assertFailsWith<TalosFenceRefusedException> { it.dmesg("n1").toList() }
            assertEquals("/machine.MachineService/Dmesg", dmesg.path)
        }
    }
}
