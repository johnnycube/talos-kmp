package io.github.johnnycube.taloskmp.client

import io.github.johnnycube.taloskmp.writes.SendCheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

    private fun client(): TalosClient {
        val (keys, certificate) = pki.client("os:admin")
        val identity = TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
        return TalosClients.create(listOf(apid.endpoint), TestPki.pem(pki.ca), identity) { callTimeout = 5.seconds }
    }

    private fun reads(run: suspend (TalosClient) -> Unit) = run

    private suspend fun Flow<*>.drain() {
        toList()
    }

    /**
     * One call per READ entry, by class, name and JVM descriptor, as api/public-api.txt lists it: an overload is an
     * entry of its own. Only a `$default` entry, a DefaultImpls entry and the defaults constructor of a class fold into
     * the entry they call, so a call with defaults covers them.
     */
    private val calls: Map<String, suspend (TalosClient) -> Unit> = mapOf(
        "TalosClient.version ($S$C)$O" to reads { talos -> talos.version() },
        "TalosClient.hostname ($S$C)$O" to reads { talos -> talos.hostname() },
        "TalosClient.machineStatus ($S$C)$O" to reads { talos -> talos.machineStatus() },
        "TalosClient.services ($S$C)$O" to reads { talos -> talos.services() },
        "TalosClient.memory ($S$C)$O" to reads { talos -> talos.memory() },
        "TalosClient.loadAverage ($S$C)$O" to reads { talos -> talos.loadAverage() },
        "TalosClient.etcdMembers ($S$C)$O" to reads { talos -> talos.etcdMembers() },
        "TalosClient.etcdStatus ($S$C)$O" to reads { talos -> talos.etcdStatus() },
        "TalosClient.clusterMembers ($S$C)$O" to reads { talos -> talos.clusterMembers() },
        "TalosClient.disks ($S$C)$O" to reads { talos -> talos.disks() },
        "TalosClient.networkLinks ($S$C)$O" to reads { talos -> talos.networkLinks() },
        "TalosClient.networkAddresses ($S$C)$O" to reads { talos -> talos.networkAddresses() },
        "TalosClient.mounts ($S$C)$O" to reads { talos -> talos.mounts() },
        "TalosClient.resource ($S$S$S$S$C)$O" to reads { talos -> talos.resource("runtime", MACHINE_STATUSES, "machine") },
        "TalosClient.resources ($S$S$S$C)$O" to reads { talos -> talos.resources("runtime", MACHINE_STATUSES) },
        "TalosClient.logIds ($S$C)$O" to reads { talos -> talos.logIds() },
        "TalosClient.logs ($S${S}ZLjava/lang/Integer;$LIMITS)$FLOW" to reads { talos -> talos.logs("kubelet").drain() },
        "TalosClient.dmesg (${S}ZZ$LIMITS)$FLOW" to reads { talos -> talos.dmesg().drain() },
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
        val overload = "READ   TalosClient.version (${S}Z$C)$O"
        val entries = readEntries(listed + overload)
        assertTrue("TalosClient.version (${S}Z$C)$O" in entries - calls.keys)
        // What does fold: the call with defaults and its DefaultImpls twin, and the defaults constructor.
        val folded = readEntries(
            listOf(
                "READ   TalosClient.version ($S$C)$O",
                "READ   TalosClient.version\$default (L$CLIENT/TalosClient;$S${C}I$O)$O",
                "READ   TalosClient\$DefaultImpls.version\$default (L$CLIENT/TalosClient;$S${C}I$O)$O",
                "READ   Channel.<init> (L$CLIENT/TalosClient;$S)V",
                "READ   Channel.<init> (L$CLIENT/TalosClient;${S}I$MARKER)V",
            ),
        )
        assertEquals(setOf("TalosClient.version ($S$C)$O", "Channel.<init> (L$CLIENT/TalosClient;$S)V"), folded)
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
        val used = mutableSetOf<String>()
        for ((entry, call) in calls) {
            val paths = record(call)
            assertEquals(emptyList(), offending(paths), "$entry called a method that does not read")
            assertTrue(paths.isNotEmpty(), "$entry reached FakeApid")
            used += paths
        }
        // The allow-list of the transports is this test's list, and holds nothing the reads do not use.
        assertEquals(READ_PATHS, used, "the read methods the client uses and its transports' allow-list")
    }

    @Test
    fun theRuleSeesAWrite() = runBlocking {
        // The review's T17: a read-looking entry that writes. Whatever its name, the method path gives it away.
        val restartService = reads { talos -> talos.writer(SendCheck.Always).reboot("n1") }
        assertEquals(listOf("/machine.MachineService/Reboot"), offending(record(restartService)))
        val shutdown = reads { talos -> talos.writer(SendCheck.Always).shutdown("n1") }
        assertEquals(listOf("/machine.MachineService/Shutdown"), offending(record(shutdown)))
        val upgrade = reads { talos -> talos.writer(SendCheck.Always).upgrade("n1", "installer:v1") }
        assertEquals(listOf("/machine.MachineService/Upgrade"), offending(record(upgrade)))
    }

    /**
     * The method paths that [call] sent to FakeApid, each with a client of its own, and the one its transport refused
     * to send, if any: what the call tried to send counts, whether the guard let it out or not.
     */
    private suspend fun record(call: suspend (TalosClient) -> Unit): List<String> {
        apid.requests.clear()
        val talos = client()
        var refused: String? = null
        try {
            withTimeout(20.seconds) { call(talos) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // UNIMPLEMENTED from FakeApid, or what a write makes of it: only what was sent counts here.
            refused = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<PathRefusedException>().firstOrNull()?.path
        } finally {
            talos.close()
        }
        return apid.requests.map { it.url.encodedPath } + listOfNotNull(refused)
    }

    private fun offending(paths: List<String>) = paths.filterNot { it in READ_PATHS }

    private companion object {
        const val CLIENT = "io/github/johnnycube/taloskmp/client"
        const val S = "Ljava/lang/String;"
        const val C = "Lkotlin/coroutines/Continuation;"
        const val O = "Ljava/lang/Object;"
        const val FLOW = "Lkotlinx/coroutines/flow/Flow;"
        const val LIMITS = "L$CLIENT/LogLimits;"
        const val MARKER = "Lkotlin/jvm/internal/DefaultConstructorMarker;"
        const val MACHINE_STATUSES = "MachineStatuses.runtime.talos.dev"
    }
}
