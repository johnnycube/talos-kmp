package io.github.johnnycube.taloskmp.client

import com.squareup.wire.GrpcClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * Every entry that api/public-api.txt lists as READ is called here against FakeApid, and each may call only read
 * methods of apid: an allow-list of gRPC method paths, so Reboot, Shutdown, Upgrade and any method added to apid later
 * fail. ClientWritesApiTest ties public-api.txt to the dumps, so a new public entry that may reach the network is
 * called here, or this test fails.
 */
class ReadEntriesTest {
    private val pki = TestPki()

    // No handlers: every call is answered UNIMPLEMENTED, after FakeApid has recorded it.
    private val apid = FakeApid(pki)

    @AfterTest
    fun stop() = apid.close()

    private fun client(): GrpcTalosClient {
        val (keys, certificate) = pki.client("os:admin")
        val identity = TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
        return TalosClients.create(listOf(apid.endpoint), TestPki.pem(pki.ca), identity, callTimeout = 5.seconds) as GrpcTalosClient
    }

    /** A Wire client of its own, as a consumer that builds its transports would have; it is never called here. */
    private fun grpcClient(): GrpcClient = GrpcClient.Builder().client(OkHttpClient()).baseUrl(apid.endpoint.baseUrl).build()

    private class Call(val sends: Boolean, val run: suspend (TalosClient, GrpcTalosClient) -> Unit)

    private fun reads(run: suspend (TalosClient, GrpcTalosClient) -> Unit) = Call(sends = true, run)

    private fun quiet(run: suspend (TalosClient, GrpcTalosClient) -> Unit) = Call(sends = false, run)

    private suspend fun Flow<*>.drain() {
        toList()
    }

    /** One call per READ entry, by class and name; `$default` and DefaultImpls entries are the calls with defaults. */
    private val calls: Map<String, Call> = mapOf(
        "TalosClient.version" to reads { talos, _ -> talos.version() },
        "TalosClient.hostname" to reads { talos, _ -> talos.hostname() },
        "TalosClient.machineStatus" to reads { talos, _ -> talos.machineStatus() },
        "TalosClient.services" to reads { talos, _ -> talos.services() },
        "TalosClient.memory" to reads { talos, _ -> talos.memory() },
        "TalosClient.loadAverage" to reads { talos, _ -> talos.loadAverage() },
        "TalosClient.etcdMembers" to reads { talos, _ -> talos.etcdMembers() },
        "TalosClient.etcdStatus" to reads { talos, _ -> talos.etcdStatus() },
        "TalosClient.clusterMembers" to reads { talos, _ -> talos.clusterMembers() },
        "TalosClient.disks" to reads { talos, _ -> talos.disks() },
        "TalosClient.networkLinks" to reads { talos, _ -> talos.networkLinks() },
        "TalosClient.networkAddresses" to reads { talos, _ -> talos.networkAddresses() },
        "TalosClient.mounts" to reads { talos, _ -> talos.mounts() },
        "TalosClient.resource" to reads { talos, _ -> talos.resource("runtime", "MachineStatuses.runtime.talos.dev", "machine") },
        "TalosClient.resources" to reads { talos, _ -> talos.resources("runtime", "MachineStatuses.runtime.talos.dev") },
        "TalosClient.logIds" to reads { talos, _ -> talos.logIds() },
        "TalosClient.logs" to reads { talos, _ -> talos.logs("kubelet").drain() },
        "TalosClient.dmesg" to reads { talos, _ -> talos.dmesg().drain() },
        "GrpcTalosClient.version" to reads { _, grpc -> grpc.version("n1") },
        "GrpcTalosClient.hostname" to reads { _, grpc -> grpc.hostname("n1") },
        "GrpcTalosClient.machineStatus" to reads { _, grpc -> grpc.machineStatus("n1") },
        "GrpcTalosClient.services" to reads { _, grpc -> grpc.services("n1") },
        "GrpcTalosClient.memory" to reads { _, grpc -> grpc.memory("n1") },
        "GrpcTalosClient.loadAverage" to reads { _, grpc -> grpc.loadAverage("n1") },
        "GrpcTalosClient.etcdMembers" to reads { _, grpc -> grpc.etcdMembers("n1") },
        "GrpcTalosClient.etcdStatus" to reads { _, grpc -> grpc.etcdStatus("n1") },
        "GrpcTalosClient.clusterMembers" to reads { _, grpc -> grpc.clusterMembers("n1") },
        "GrpcTalosClient.disks" to reads { _, grpc -> grpc.disks("n1") },
        "GrpcTalosClient.networkLinks" to reads { _, grpc -> grpc.networkLinks("n1") },
        "GrpcTalosClient.networkAddresses" to reads { _, grpc -> grpc.networkAddresses("n1") },
        "GrpcTalosClient.mounts" to reads { _, grpc -> grpc.mounts("n1") },
        "GrpcTalosClient.resource" to reads { _, grpc -> grpc.resource("runtime", "MachineStatuses.runtime.talos.dev", "machine", "n1") },
        "GrpcTalosClient.resources" to reads { _, grpc -> grpc.resources("runtime", "MachineStatuses.runtime.talos.dev", "n1") },
        "GrpcTalosClient.logIds" to reads { _, grpc -> grpc.logIds("n1") },
        "GrpcTalosClient.logs" to
            reads { _, grpc -> grpc.logs("kubelet", "n1", follow = false, tailLines = 10, limits = LogLimits.DEFAULT).drain() },
        "GrpcTalosClient.dmesg" to reads { _, grpc -> grpc.dmesg("n1", follow = false, tail = false, limits = LogLimits.DEFAULT).drain() },
        "GrpcTalosClient.close" to quiet { _, grpc -> grpc.close() },
        "GrpcTalosClient.<init>" to quiet { _, _ ->
            GrpcTalosClient(listOf(TalosTransport(apid.endpoint, grpcClient())), 5.seconds, 4) {}.close()
            GrpcTalosClient(listOf(TalosTransport(apid.endpoint, grpcClient())), 5.seconds).close()
            GrpcTalosClient(listOf(apid.endpoint to grpcClient()), 5.seconds) {}.close()
            GrpcTalosClient(listOf(apid.endpoint to grpcClient())).close()
        },
        "TalosTransport.<init>" to quiet { _, _ ->
            TalosTransport(apid.endpoint, grpcClient(), grpcClient())
            TalosTransport(apid.endpoint, grpcClient())
        },
        "TalosTransport.getCalls" to quiet { _, _ -> TalosTransport(apid.endpoint, grpcClient()).calls },
        "TalosTransport.getStreams" to quiet { _, _ -> TalosTransport(apid.endpoint, grpcClient()).streams },
        "TalosTransport.getEndpoint" to quiet { _, _ -> TalosTransport(apid.endpoint, grpcClient()).endpoint },
        "TalosTransport.toString" to quiet { _, _ -> TalosTransport(apid.endpoint, grpcClient()).toString() },
    )

    @Test
    fun everyReadEntryIsCalledHere() {
        val listed = File(System.getProperty("taloskmp.client.apiDir") ?: fail("taloskmp.client.apiDir is not set"))
            .resolve("public-api.txt").readLines()
            .filter { it.startsWith("READ ") }
            .map { line ->
                val entry = line.removePrefix("READ").trim().substringBefore(' ')
                val cls = entry.substringBeforeLast('.').removeSuffix("\$DefaultImpls")
                "$cls.${entry.substringAfterLast('.').substringBefore('$').substringBefore('-')}"
            }
            .toSet()
        assertEquals(listed, calls.keys, "the READ entries of api/public-api.txt and the calls of this test")
    }

    @Test
    fun everyReadEntryCallsOnlyReadMethods() = runBlocking {
        for ((entry, call) in calls) {
            val paths = record(call)
            assertEquals(emptyList(), offending(paths), "$entry called a method that does not read")
            if (call.sends) assertTrue(paths.isNotEmpty(), "$entry reached FakeApid") else assertEquals(emptyList(), paths, entry)
        }
    }

    @Test
    fun theRuleSeesAWrite() = runBlocking {
        // The review's T17: a read-looking entry that writes. Whatever its name, the method path gives it away.
        val restartService = reads { talos, _ -> talos.writer().reboot("n1") }
        assertEquals(listOf("/machine.MachineService/Reboot"), offending(record(restartService)))
        val shutdown = reads { talos, _ -> talos.writer().shutdown("n1") }
        assertEquals(listOf("/machine.MachineService/Shutdown"), offending(record(shutdown)))
        val upgrade = reads { talos, _ -> talos.writer().upgrade("n1", "installer:v1") }
        assertEquals(listOf("/machine.MachineService/Upgrade"), offending(record(upgrade)))
    }

    /** The method paths that [call] sent to FakeApid, each with a client of its own. */
    private suspend fun record(call: Call): List<String> {
        apid.requests.clear()
        val grpc = client()
        try {
            withTimeout(20.seconds) { call.run(grpc, grpc) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // UNIMPLEMENTED from FakeApid, or what a write makes of it: only what was sent counts here.
        } finally {
            grpc.close()
        }
        return apid.requests.map { it.url.encodedPath }
    }

    private fun offending(paths: List<String>) = paths.filterNot { it in READ_METHODS }

    private companion object {
        /** The methods of apid that only read, and that the client calls. */
        val READ_METHODS = setOf(
            "/machine.MachineService/Version",
            "/machine.MachineService/Hostname",
            "/machine.MachineService/ServiceList",
            "/machine.MachineService/Memory",
            "/machine.MachineService/LoadAvg",
            "/machine.MachineService/EtcdMemberList",
            "/machine.MachineService/EtcdStatus",
            "/machine.MachineService/LogsContainers",
            "/machine.MachineService/Logs",
            "/machine.MachineService/Dmesg",
            "/cosi.resource.State/Get",
            "/cosi.resource.State/List",
        )
    }
}
