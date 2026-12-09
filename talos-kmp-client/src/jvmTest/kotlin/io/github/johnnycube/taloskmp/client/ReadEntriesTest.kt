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

    /**
     * One call per READ entry, by class, name and JVM descriptor, as api/public-api.txt lists it: an overload is an
     * entry of its own. Only a `$default` entry, a DefaultImpls entry and the defaults constructor of a class fold into
     * the entry they call, so a call with defaults covers them.
     */
    private val calls: Map<String, Call> = mapOf(
        "TalosClient.version ($S$C)$O" to reads { talos, _ -> talos.version() },
        "TalosClient.hostname ($S$C)$O" to reads { talos, _ -> talos.hostname() },
        "TalosClient.machineStatus ($S$C)$O" to reads { talos, _ -> talos.machineStatus() },
        "TalosClient.services ($S$C)$O" to reads { talos, _ -> talos.services() },
        "TalosClient.memory ($S$C)$O" to reads { talos, _ -> talos.memory() },
        "TalosClient.loadAverage ($S$C)$O" to reads { talos, _ -> talos.loadAverage() },
        "TalosClient.etcdMembers ($S$C)$O" to reads { talos, _ -> talos.etcdMembers() },
        "TalosClient.etcdStatus ($S$C)$O" to reads { talos, _ -> talos.etcdStatus() },
        "TalosClient.clusterMembers ($S$C)$O" to reads { talos, _ -> talos.clusterMembers() },
        "TalosClient.disks ($S$C)$O" to reads { talos, _ -> talos.disks() },
        "TalosClient.networkLinks ($S$C)$O" to reads { talos, _ -> talos.networkLinks() },
        "TalosClient.networkAddresses ($S$C)$O" to reads { talos, _ -> talos.networkAddresses() },
        "TalosClient.mounts ($S$C)$O" to reads { talos, _ -> talos.mounts() },
        "TalosClient.resource ($S$S$S$S$C)$O" to reads { talos, _ -> talos.resource("runtime", MACHINE_STATUSES, "machine") },
        "TalosClient.resources ($S$S$S$C)$O" to reads { talos, _ -> talos.resources("runtime", MACHINE_STATUSES) },
        "TalosClient.logIds ($S$C)$O" to reads { talos, _ -> talos.logIds() },
        "TalosClient.logs ($S${S}ZLjava/lang/Integer;$LIMITS)$FLOW" to reads { talos, _ -> talos.logs("kubelet").drain() },
        "TalosClient.dmesg (${S}ZZ$LIMITS)$FLOW" to reads { talos, _ -> talos.dmesg().drain() },
        "GrpcTalosClient.version ($S$C)$O" to reads { _, grpc -> grpc.version("n1") },
        "GrpcTalosClient.hostname ($S$C)$O" to reads { _, grpc -> grpc.hostname("n1") },
        "GrpcTalosClient.machineStatus ($S$C)$O" to reads { _, grpc -> grpc.machineStatus("n1") },
        "GrpcTalosClient.services ($S$C)$O" to reads { _, grpc -> grpc.services("n1") },
        "GrpcTalosClient.memory ($S$C)$O" to reads { _, grpc -> grpc.memory("n1") },
        "GrpcTalosClient.loadAverage ($S$C)$O" to reads { _, grpc -> grpc.loadAverage("n1") },
        "GrpcTalosClient.etcdMembers ($S$C)$O" to reads { _, grpc -> grpc.etcdMembers("n1") },
        "GrpcTalosClient.etcdStatus ($S$C)$O" to reads { _, grpc -> grpc.etcdStatus("n1") },
        "GrpcTalosClient.clusterMembers ($S$C)$O" to reads { _, grpc -> grpc.clusterMembers("n1") },
        "GrpcTalosClient.disks ($S$C)$O" to reads { _, grpc -> grpc.disks("n1") },
        "GrpcTalosClient.networkLinks ($S$C)$O" to reads { _, grpc -> grpc.networkLinks("n1") },
        "GrpcTalosClient.networkAddresses ($S$C)$O" to reads { _, grpc -> grpc.networkAddresses("n1") },
        "GrpcTalosClient.mounts ($S$C)$O" to reads { _, grpc -> grpc.mounts("n1") },
        "GrpcTalosClient.resource ($S$S$S$S$C)$O" to reads { _, grpc -> grpc.resource("runtime", MACHINE_STATUSES, "machine", "n1") },
        "GrpcTalosClient.resources ($S$S$S$C)$O" to reads { _, grpc -> grpc.resources("runtime", MACHINE_STATUSES, "n1") },
        "GrpcTalosClient.logIds ($S$C)$O" to reads { _, grpc -> grpc.logIds("n1") },
        "GrpcTalosClient.logs ($S${S}ZLjava/lang/Integer;$LIMITS)$FLOW" to
            reads { _, grpc -> grpc.logs("kubelet", "n1", follow = false, tailLines = 10, limits = LogLimits.DEFAULT).drain() },
        "GrpcTalosClient.dmesg (${S}ZZ$LIMITS)$FLOW" to
            reads { _, grpc -> grpc.dmesg("n1", follow = false, tail = false, limits = LogLimits.DEFAULT).drain() },
        "GrpcTalosClient.close ()V" to quiet { _, grpc -> grpc.close() },
        "GrpcTalosClient.<init> (Ljava/util/List;JI${FUNCTION}$MARKER)V" to quiet { _, _ ->
            GrpcTalosClient(listOf(TalosTransport(apid.endpoint, grpcClient())), 5.seconds, 4) {}.close()
            GrpcTalosClient(listOf(TalosTransport(apid.endpoint, grpcClient())), 5.seconds).close()
        },
        "GrpcTalosClient.<init> (Ljava/util/List;J${FUNCTION}$MARKER)V" to quiet { _, _ ->
            GrpcTalosClient(listOf(apid.endpoint to grpcClient()), 5.seconds) {}.close()
            GrpcTalosClient(listOf(apid.endpoint to grpcClient())).close()
        },
        "TalosTransport.<init> (L$CLIENT/TalosEndpoint;$GRPC$GRPC)V" to quiet { _, _ ->
            TalosTransport(apid.endpoint, grpcClient(), grpcClient())
            TalosTransport(apid.endpoint, grpcClient())
        },
        "TalosTransport.getCalls ()$GRPC" to quiet { _, _ -> TalosTransport(apid.endpoint, grpcClient()).calls },
        "TalosTransport.getStreams ()$GRPC" to quiet { _, _ -> TalosTransport(apid.endpoint, grpcClient()).streams },
        "TalosTransport.getEndpoint ()L$CLIENT/TalosEndpoint;" to quiet { _, _ -> TalosTransport(apid.endpoint, grpcClient()).endpoint },
        "TalosTransport.toString ()Ljava/lang/String;" to quiet { _, _ -> TalosTransport(apid.endpoint, grpcClient()).toString() },
    )

    private val listed: List<String> =
        File(
            System.getProperty("taloskmp.client.apiDir") ?: fail("taloskmp.client.apiDir is not set"),
        ).resolve("public-api.txt").readLines()

    @Test
    fun everyReadEntryIsCalledHere() {
        assertEquals(readEntries(listed), calls.keys, "the READ entries of api/public-api.txt and the calls of this test")
    }

    @Test
    fun anOverloadOfAReadIsAnEntryOfItsOwn() {
        // The review's OV: version(node, fresh), which rebooted. Listed as READ, it needs a call of its own here.
        val overload = "READ   GrpcTalosClient.version (${S}Z$C)$O"
        val entries = readEntries(listed + overload)
        assertTrue("GrpcTalosClient.version (${S}Z$C)$O" in entries - calls.keys)
        // What does fold: the call with defaults and its DefaultImpls twin, and the defaults constructor.
        val folded = readEntries(
            listOf(
                "READ   TalosClient.version ($S$C)$O",
                "READ   TalosClient.version\$default (L$CLIENT/TalosClient;$S${C}I$O)$O",
                "READ   TalosClient\$DefaultImpls.version\$default (L$CLIENT/TalosClient;$S${C}I$O)$O",
                "READ   TalosTransport.<init> (L$CLIENT/TalosEndpoint;$GRPC$GRPC)V",
                "READ   TalosTransport.<init> (L$CLIENT/TalosEndpoint;$GRPC${GRPC}I$MARKER)V",
            ),
        )
        assertEquals(setOf("TalosClient.version ($S$C)$O", "TalosTransport.<init> (L$CLIENT/TalosEndpoint;$GRPC$GRPC)V"), folded)
    }

    /**
     * The READ entries of [lines], each folded into the entry it calls when it is a `$default` (the receiver and the
     * mask and marker dropped), a DefaultImpls twin, or a constructor with defaults whose base entry is listed.
     */
    private fun readEntries(lines: List<String>): Set<String> {
        val entries = lines.filter { it.startsWith("READ ") }.map { it.removePrefix("READ").trim() }.toSet()
        return entries.map { entry ->
            val (qualified, descriptor) = entry.split(' ', limit = 2)
            val cls = qualified.substringBeforeLast('.').removeSuffix("\$DefaultImpls")
            val member = qualified.substringAfterLast('.')
            val params = descriptor.substringAfter('(').substringBeforeLast(')')
            val returns = descriptor.substringAfterLast(')')
            when {
                member.endsWith("\$default") ->
                    "$cls.${member.removeSuffix("\$default")} (${params.removePrefix("L$CLIENT/$cls;").removeSuffix("I$O")})$returns"
                member == "<init>" && params.endsWith("I$MARKER") -> listOf(MARKER, "")
                    .map { tail -> "$cls.<init> (${params.removeSuffix("I$MARKER")}$tail)$returns" }
                    .firstOrNull { it in entries } ?: "$cls.$member $descriptor"
                else -> "$cls.$member $descriptor"
            }
        }.toSet()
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
        const val CLIENT = "io/github/johnnycube/taloskmp/client"
        const val S = "Ljava/lang/String;"
        const val C = "Lkotlin/coroutines/Continuation;"
        const val O = "Ljava/lang/Object;"
        const val FLOW = "Lkotlinx/coroutines/flow/Flow;"
        const val LIMITS = "L$CLIENT/LogLimits;"
        const val GRPC = "Lcom/squareup/wire/GrpcClient;"
        const val FUNCTION = "Lkotlin/jvm/functions/Function0;"
        const val MARKER = "Lkotlin/jvm/internal/DefaultConstructorMarker;"
        const val MACHINE_STATUSES = "MachineStatuses.runtime.talos.dev"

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
