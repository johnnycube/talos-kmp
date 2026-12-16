package io.github.johnnycube.taloskmp.client

import dev.talos.api.common.Metadata
import dev.talos.api.common.NetIP
import dev.talos.api.machine.EtcdMemberListResponse
import dev.talos.api.machine.EtcdMembers
import dev.talos.api.machine.Hostname
import dev.talos.api.machine.HostnameResponse
import dev.talos.api.machine.PlatformInfo
import dev.talos.api.machine.Version
import dev.talos.api.machine.VersionInfo
import dev.talos.api.machine.VersionResponse
import dev.talos.api.resource.definitions.cluster.MemberSpec
import io.github.johnnycube.taloskmp.config.TalosContext
import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.toByteString
import org.junit.AssumptionViolatedException
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import dev.talos.api.machine.EtcdMember as ProtoEtcdMember

/** What [LiveWriters] and [VmFacts] ask, and that nothing leaves without it, against a [FakeApid]. */
class LiveWritersTest {
    private val pki = TestPki()
    private val previous = TestPki("talos-previous")
    private val apid = FakeApid(pki)
    private val writes = FakeWrites().also(apid::writes)
    private val caPem = TestPki.pem(pki.ca, previous.ca)

    private val endpoint = "127.0.0.1:${apid.endpoint.port}"

    @AfterTest
    fun stop() = apid.close()

    private fun <T> withClient(block: suspend (TalosClient) -> T): T = runBlocking {
        val (keys, certificate) = pki.client("os:admin")
        val identity = TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
        TalosClients.create(listOf(apid.endpoint), caPem, identity).use { block(it) }
    }

    /** Discovery's answer: name to address. */
    private fun members(vararg members: Pair<String, String>, system: List<cosi.resource.Resource> = emptyList()) = apid.cosi(
        FakeCosiState(
            members.map { (name, address) ->
                val ip = address.split('.').map { it.toInt().toByte() }.toByteArray().toByteString()
                FakeCosiState.resource(
                    "cluster",
                    "Members.cluster.talos.dev",
                    name,
                    MemberSpec(hostname = name, addresses = listOf(NetIP(ip))),
                )
            } + system,
        ),
    )

    /** Each node's platform, by the address the request names. */
    private fun versions(platforms: Map<String, String>) = apid.on("/machine.MachineService/Version") { request ->
        val platform = PlatformInfo(name = platforms.getValue(request.headers["node"]!!))
        FakeApid.ok(VersionResponse(listOf(Version(version = VersionInfo(tag = "v1.14.8"), platform = platform))))
    }

    @Test
    fun `in docker the writer sends to the judged nodes alone`() {
        members("cp" to "10.5.0.2", "worker" to "10.5.0.3")
        versions(mapOf("10.5.0.2" to "container", "10.5.0.3" to "container"))
        withClient { talos ->
            val docker = LiveWriters.docker(talos)
            assertEquals(setOf("10.5.0.2", "10.5.0.3"), docker.nodes.keys)
            docker.writes.reboot("10.5.0.3")
            assertFailsWith<TalosException.NotSent> { docker.writes.reboot("192.168.10.10") }
        }
        assertEquals(listOf<String?>("10.5.0.3"), writes.received.map { it.node })
    }

    @Test
    fun `one node outside docker and no writer is handed out`() {
        members("cp" to "10.5.0.2", "real" to "192.168.10.10")
        versions(mapOf("10.5.0.2" to "container", "192.168.10.10" to "metal"))
        withClient { talos -> assertFailsWith<AssumptionViolatedException> { LiveWriters.docker(talos) } }
        assertEquals(0, writes.received.size)
    }

    @Test
    fun `without a run file the machine gets nothing`() {
        val nowhere = java.io.File("/nonexistent/w1")
        withClient { talos ->
            val context = TalosContext("x", listOf(endpoint), listOf("127.0.0.1"), caPem, null, null)
            assertFailsWith<VmRefused> { LiveWriters.vm(talos, context, listOf(endpoint), nowhere).reboot() }
        }
        assertEquals(0, apid.requests.size)
    }

    /** Each fact from its own source: the node's own hostname is not the one discovery lists, and every CA counts. */
    @Test
    fun `the facts are the machine's own answers and every CA the client trusts`() {
        val type = "SystemInformations.hardware.talos.dev"
        val system = FakeCosiState.resource("hardware", type, "systeminformation", ByteArray(0), "manufacturer: QEMU\nuuid: the-uuid\n")
        members("listed" to "10.0.2.15", system = listOf(system))
        versions(mapOf(VmWriteGuard.NODE to "metal"))
        apid.answer("/machine.MachineService/Hostname", HostnameResponse(listOf(Hostname(metadata = Metadata(), hostname = "own"))))
        val etcd = ProtoEtcdMember(id = 7, hostname = "member", peer_urls = listOf("https://10.0.2.15:2380"))
        apid.answer("/machine.MachineService/EtcdMemberList", EtcdMemberListResponse(listOf(EtcdMembers(members = listOf(etcd)))))
        val context = TalosContext("x", listOf("ignored"), listOf("127.0.0.1", "10.0.0.1"), caPem, null, null)
        val facts = withClient { VmFacts.read(it, context, listOf(endpoint), ProcessHandle.current().pid()) }

        assertEquals("own", facts.hostname)
        assertEquals(listOf("listed"), facts.members?.map { it.hostname })
        assertEquals(listOf("member"), facts.etcdMembers?.map { it.hostname })
        assertEquals("the-uuid", facts.uuid)
        assertEquals("metal", facts.version?.platform)
        assertEquals(listOf(endpoint), facts.endpoints)
        assertEquals(listOf("127.0.0.1", "10.0.0.1"), facts.nodes)
        assertEquals(listOf(pki.ca, previous.ca).map { sha256(it.encoded) }, facts.caSha256)
        assertEquals(VmFacts.command(ProcessHandle.current().pid()), facts.process)
        assertEquals(setOf<String?>(VmWriteGuard.NODE), apid.requests.map { it.headers["node"] }.toSet(), "asked of the machine itself")
    }

    @Test
    fun `what the machine does not answer is unknown`() {
        val context = TalosContext("x", emptyList(), emptyList(), null, null, null)
        val facts = withClient { VmFacts.read(it, context, emptyList(), Long.MAX_VALUE) }
        assertEquals(VmFacts(emptyList(), emptyList(), emptyList(), null, null, null, null, null, null), facts)
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
