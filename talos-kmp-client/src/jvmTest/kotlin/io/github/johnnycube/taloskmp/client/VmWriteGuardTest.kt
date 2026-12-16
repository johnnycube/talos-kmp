package io.github.johnnycube.taloskmp.client

import io.github.johnnycube.taloskmp.writes.ConnectionTrust
import io.github.johnnycube.taloskmp.writes.OutgoingWrite
import io.github.johnnycube.taloskmp.writes.RebootMode
import io.github.johnnycube.taloskmp.writes.SendCheck
import io.github.johnnycube.taloskmp.writes.TalosWriter
import io.github.johnnycube.taloskmp.writes.TalosWriterImplementation
import io.github.johnnycube.taloskmp.writes.TrustKind
import io.github.johnnycube.taloskmp.writes.WriteAccepted
import io.github.johnnycube.taloskmp.writes.WriteAction
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** Each condition of [VmWriteGuard] with a fault planted in it, alone: every one of them must refuse by itself. */
class VmWriteGuardTest {
    private val ca = "a".repeat(64)
    private val uuid = "1aeb7f35-4eb7-4fcb-9768-b2b3bb2234f6"
    private val name = "w1-0f532ee00d31"
    private val runText =
        "hostname=$name\nuuid=$uuid\ncaSha256=$ca\nport=36059\nguestAddress=10.0.2.15\ntalos=v1.14.8\nrestrict=on\npid=4242\n"
    private val run = VmRun.parse(runText)
    private val network = "user,id=n0,ipv6=off,hostfwd=tcp:127.0.0.1:36059-:50000,restrict=on"
    private val qemu = listOf("qemu-system-x86_64", "-name", name, "-smbios", "type=1,uuid=$uuid", "-netdev", network)
    private val machine = ClusterMember(name, name, MachineType.CONTROL_PLANE, listOf("10.0.2.15"), "Talos (v1.14.8)")
    private val etcd = EtcdMember(1u, name, false, listOf("https://10.0.2.15:2380"), listOf("https://10.0.2.15:2379"))
    private val elsewhere = EtcdMember(1u, name, false, listOf("https://192.168.10.10:2380"), etcd.clientUrls)
    private val good = VmFacts(
        endpoints = listOf("127.0.0.1:36059"),
        nodes = listOf("127.0.0.1"),
        caSha256 = listOf(ca),
        members = listOf(machine),
        etcdMembers = listOf(etcd),
        hostname = name,
        uuid = uuid,
        version = TalosVersion("v1.14.8", "sha", "linux", "amd64", "metal"),
        process = qemu,
    )

    private fun member(hostname: String = name, addresses: List<String>) =
        ClusterMember(hostname, hostname, MachineType.CONTROL_PLANE, addresses, "Talos (v1.14.8)")

    private fun network(changed: String) = good.copy(process = qemu.dropLast(1) + changed)

    @Test
    fun `the machine made for the run may be written to`() {
        assertEquals(emptyList(), VmWriteGuard.refusals(run, good))
    }

    @Test
    fun `each planted fault refuses by itself and for its own reason`() {
        val plants = mapOf(
            "a LAN address as the endpoint" to ("endpoint" to good.copy(endpoints = listOf("192.168.10.10:50000"))),
            "a name as the endpoint" to ("endpoint" to good.copy(endpoints = listOf("localhost:36059"))),
            "a name that starts like the loopback" to ("endpoint" to good.copy(endpoints = listOf("127.0.0.1.example.org:50000"))),
            "a name that ends like the loopback" to ("endpoint" to good.copy(endpoints = listOf("talos-127.0.0.1:50000"))),
            "a second endpoint elsewhere" to ("endpoint" to good.copy(endpoints = listOf("127.0.0.1:36059", "10.5.0.2:50000"))),
            "the guest's own address as the endpoint" to ("endpoint" to good.copy(endpoints = listOf("10.0.2.15:50000"))),
            "no endpoint" to ("endpoint" to good.copy(endpoints = emptyList())),
            "a LAN node in the talosconfig" to ("nodes" to good.copy(nodes = listOf("127.0.0.1", "192.168.10.10"))),
            "the CA of another cluster" to ("CA" to good.copy(caSha256 = listOf("b".repeat(64)))),
            "a second CA beside the run's" to ("CA" to good.copy(caSha256 = listOf(ca, "b".repeat(64)))),
            "no CA" to ("CA" to good.copy(caSha256 = emptyList())),
            "a second machine" to ("members" to good.copy(members = listOf(machine, member("w1-b", listOf("10.0.2.16"))))),
            "no machine listed" to ("members" to good.copy(members = emptyList())),
            "members unreadable" to ("members" to good.copy(members = null)),
            "the one machine under another name" to ("members" to good.copy(members = listOf(member("talos-cp-1", listOf("10.0.2.15"))))),
            "the one machine with a LAN address" to ("members" to good.copy(members = listOf(member(addresses = listOf("192.168.10.10"))))),
            "a LAN address beside the guest's" to
                ("members" to good.copy(members = listOf(member(addresses = listOf("10.0.2.15", "192.168.10.10"))))),
            "another address of QEMU's network" to ("members" to good.copy(members = listOf(member(addresses = listOf("10.0.2.16"))))),
            "a second etcd member" to ("etcd" to good.copy(etcdMembers = listOf(etcd, etcd))),
            "etcd unreadable" to ("etcd" to good.copy(etcdMembers = null)),
            "the etcd member of another machine" to
                ("etcd" to good.copy(etcdMembers = listOf(EtcdMember(1u, "talos-cp-1", false, etcd.peerUrls, etcd.clientUrls)))),
            "the etcd member elsewhere" to
                ("etcd" to good.copy(etcdMembers = listOf(elsewhere))),
            "another hostname" to ("hostname" to good.copy(hostname = "w1-0f532ee00d32")),
            "hostname unreadable" to ("hostname" to good.copy(hostname = null)),
            "another SMBIOS UUID" to ("UUID" to good.copy(uuid = "1aeb7f35-4eb7-4fcb-9768-b2b3bb2234f7")),
            "UUID unreadable" to ("UUID" to good.copy(uuid = null)),
            "another Talos" to ("version" to good.copy(version = TalosVersion("v1.14.7", "sha", "linux", "amd64", "metal"))),
            "another platform" to ("version" to good.copy(version = TalosVersion("v1.14.8", "sha", "linux", "amd64", "nocloud"))),
            "version unreadable" to ("version" to good.copy(version = null)),
            "no such process" to ("process" to good.copy(process = null)),
            "another program under the process id" to ("process" to good.copy(process = listOf("sleep", "1000"))),
            "QEMU with another machine" to
                ("process" to good.copy(process = qemu.map { it.replace(uuid, "1aeb7f35-4eb7-4fcb-9768-b2b3bb2234f7") })),
            "another port forwarded" to ("process" to network(network.replace("36059", "36060"))),
            "a port open to the LAN" to ("process" to network(network.replace("127.0.0.1", "0.0.0.0"))),
            "a second port forwarded" to ("process" to network("$network,hostfwd=tcp::2222-:22")),
            "a way out beside the cut-off" to ("process" to network("$network,guestfwd=tcp:10.0.2.100:80-tcp:192.168.10.10:80")),
            "a bridge" to ("process" to network(network.replace("user,", "bridge,"))),
            "a second network" to ("process" to good.copy(process = qemu + listOf("-nic", "bridge,br=br0"))),
            "a machine that is not cut off" to ("restrict" to network(network.removeSuffix(",restrict=on"))),
            "a machine that says it is not cut off" to ("restrict" to network(network.replace("restrict=on", "restrict=off"))),
        )
        for ((plant, expected) in plants) {
            val (reason, facts) = expected
            val refusals = VmWriteGuard.refusals(run, facts)
            assertEquals(listOf(reason), refusals.map { it.substringBefore(':') }, "$plant: $refusals")
        }
    }

    @Test
    fun `a run file with a line missing, twice, unknown or malformed is no run`() {
        val lines = runText.trim().lines()
        for (line in lines) {
            val key = line.substringBefore('=')
            assertFailsWith<IllegalArgumentException>("without $key") { VmRun.parse((lines - line).joinToString("\n")) }
            assertFailsWith<IllegalArgumentException>("$key twice") { VmRun.parse((lines + line).joinToString("\n")) }
            assertFailsWith<IllegalArgumentException>("$key empty") { VmRun.parse((lines - line + "$key=").joinToString("\n")) }
        }
        for (wrong in listOf(
            runText.replace("restrict=on", "restrict=off"),
            runText.replace("guestAddress=10.0.2.15", "guestAddress=192.168.10.10"),
            runText.replace("guestAddress=10.0.2.15", "guestAddress=10.0.2.15,192.168.10.10"),
            runText.replace("hostname=$name", "hostname=talos-cp-1"),
            runText + "extra=1\n",
            "",
        )) {
            assertFailsWith<IllegalArgumentException>(wrong) { VmRun.parse(wrong) }
        }
    }

    /** Asks its check about [attempts], as the library's writer does before each, and counts what leaves. */
    @OptIn(TalosWriterImplementation::class)
    private class Recorder(
        private val check: SendCheck,
        private val sent: MutableList<OutgoingWrite>,
        private val attempts: List<OutgoingWrite>,
    ) :
        TalosWriter {
        private fun send(): WriteAccepted {
            for (attempt in attempts) if (check.allows(attempt)) sent += attempt
            return WriteAccepted("x")
        }

        override suspend fun reboot(node: String, mode: RebootMode): WriteAccepted = send()

        override suspend fun shutdown(node: String, force: Boolean): WriteAccepted = send()
    }

    private val trust = ConnectionTrust(TrustKind.CUSTOM_CA, listOf(ca))
    private val outgoing = reboot()

    private fun reboot(
        node: String = "127.0.0.1",
        endpoint: String = "127.0.0.1:36059",
        trust: ConnectionTrust = this.trust,
        mode: RebootMode = RebootMode.DEFAULT,
    ) = OutgoingWrite(WriteAction.REBOOT, node, endpoint, trust, mode, force = false, attempt = 1)

    private suspend fun sent(
        attempts: List<OutgoingWrite>,
        facts: VmFacts = good,
        text: String = runText,
        processAtSend: List<String>? = qemu,
        reading: () -> Unit = {},
        time: TestTimeSource = TestTimeSource(),
        write: suspend VmWriter.() -> Unit = { reboot() },
    ): List<OutgoingWrite> {
        val sent = mutableListOf<OutgoingWrite>()
        VmWriter(
            runFile = { text },
            facts = {
                reading()
                facts
            },
            process = { processAtSend },
            writer = { check -> Recorder(check, sent, attempts) },
            time = time,
        ).write()
        return sent
    }

    @Test
    fun `the check lets out the one write the guard allowed and nothing else`() = runTest {
        assertEquals(listOf(outgoing), sent(listOf(outgoing)))
        assertEquals(listOf(outgoing), sent(listOf(outgoing, outgoing)), "one write, one attempt")
        val shutdown = OutgoingWrite(WriteAction.SHUTDOWN, "127.0.0.1", "127.0.0.1:36059", trust, null, force = false, attempt = 1)
        assertEquals(listOf(shutdown), sent(listOf(shutdown)) { shutdown() })
        val plants = mapOf(
            "the guest's address as the node" to reboot(node = "10.0.2.15"),
            "a LAN node" to reboot(node = "192.168.10.10"),
            "an endpoint the facts were not read from" to reboot(endpoint = "127.0.0.1:50000"),
            "another CA" to reboot(trust = ConnectionTrust(TrustKind.CUSTOM_CA, listOf("b".repeat(64)))),
            "an unknown trust" to reboot(trust = ConnectionTrust(TrustKind.UNKNOWN)),
            "another mode" to reboot(mode = RebootMode.POWERCYCLE),
            "another action" to shutdown,
        )
        for ((plant, attempt) in plants) assertEquals(emptyList(), sent(listOf(attempt)), plant)
    }

    @Test
    fun `facts that aged and a machine that changed since they were read send nothing`() = runTest {
        val time = TestTimeSource()
        assertEquals(emptyList(), sent(listOf(outgoing), time = time, reading = { time += 4.seconds }))
        assertEquals(emptyList(), sent(listOf(outgoing), processAtSend = null))
        assertEquals(emptyList(), sent(listOf(outgoing), processAtSend = qemu.map { it.replace("restrict=on", "restrict=off") }))
    }

    @Test
    fun `a refusal or a run file that cannot be used asks for no writer at all`() = runTest {
        for ((facts, text) in listOf(good.copy(uuid = null) to runText, good to runText.replace("restrict=on\n", ""), good to "")) {
            var asked = false
            val writer = VmWriter(
                { text },
                { facts },
                { qemu },
                {
                    asked = true
                    Recorder(it, mutableListOf(), listOf(outgoing))
                },
            )
            assertFailsWith<VmRefused> { writer.reboot() }
            assertFailsWith<VmRefused> { writer.shutdown() }
            assertEquals(false, asked)
        }
    }

    /** In the tests that take a talosconfig from the environment, a writer comes from one of the two guarded places only. */
    @Test
    fun `no live test gets a writer past its guard`() {
        val tests = File(System.getProperty("taloskmp.client.srcDir")).resolve("jvmTest").walkTopDown().filter { it.extension == "kt" }
            .filter { it.name != "VmWriteGuardTest.kt" }.associate { it.name to it.readText() }
        val live = tests.filterValues { "getenv" in it }
        assertEquals(setOf("LiveTalosTest.kt", "LiveVmWriteTest.kt"), live.keys)
        val vm = live.getValue("LiveVmWriteTest.kt")
        assertEquals(1, Regex("""\.writer\(""").findAll(vm).count())
        val guarded = """VmWriter\(\s*runFile = [^,]+,\s*facts = \{ VmFacts\.read\(talos, context, endpoints, it\.pid\) },\s*""" +
            """process = VmFacts::command,\s*writer = \{ check -> talos\.writer\(check\) },"""
        assertTrue(Regex(guarded).containsMatchIn(vm), "the guarded writer")
        assertTrue("SendCheck" !in vm && "newWriter" !in vm, "no check of its own")
    }
}
