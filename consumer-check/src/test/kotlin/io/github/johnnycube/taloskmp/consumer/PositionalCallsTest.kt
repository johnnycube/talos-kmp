package io.github.johnnycube.taloskmp.consumer

import io.github.johnnycube.taloskmp.client.AddressFamily
import io.github.johnnycube.taloskmp.client.AddressScope
import io.github.johnnycube.taloskmp.client.ClusterMember
import io.github.johnnycube.taloskmp.client.Disk
import io.github.johnnycube.taloskmp.client.EtcdMember
import io.github.johnnycube.taloskmp.client.EtcdMemberStatus
import io.github.johnnycube.taloskmp.client.LinkOperationalState
import io.github.johnnycube.taloskmp.client.LoadAverage
import io.github.johnnycube.taloskmp.client.LogLimits
import io.github.johnnycube.taloskmp.client.LogLine
import io.github.johnnycube.taloskmp.client.MachineType
import io.github.johnnycube.taloskmp.client.MemoryUsage
import io.github.johnnycube.taloskmp.client.Mount
import io.github.johnnycube.taloskmp.client.NetworkAddress
import io.github.johnnycube.taloskmp.client.NetworkLink
import io.github.johnnycube.taloskmp.client.ResourceMetadata
import io.github.johnnycube.taloskmp.client.ServiceHealth
import io.github.johnnycube.taloskmp.client.ServiceStatus
import io.github.johnnycube.taloskmp.client.TalosClient
import io.github.johnnycube.taloskmp.client.TalosEndpoint
import io.github.johnnycube.taloskmp.client.TalosException
import io.github.johnnycube.taloskmp.client.TalosIdentity
import io.github.johnnycube.taloskmp.client.TalosResource
import io.github.johnnycube.taloskmp.client.TalosVersion
import io.github.johnnycube.taloskmp.client.UnmetCondition
import io.github.johnnycube.taloskmp.config.TalosContext
import io.github.johnnycube.taloskmp.config.TalosSignIn
import io.github.johnnycube.taloskmp.testing.FakeTalosClient
import io.github.johnnycube.taloskmp.writes.ConnectionTrust
import io.github.johnnycube.taloskmp.writes.OutgoingWrite
import io.github.johnnycube.taloskmp.writes.TalosWriteApi
import io.github.johnnycube.taloskmp.writes.TrustKind
import io.github.johnnycube.taloskmp.writes.WriteAction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * Calls by position, with values that differ: two neighbouring parameters of one type that change places still compile,
 * for a caller with named arguments without any change, and hand a caller without names the wrong value. One call for
 * every public constructor and function with such neighbours; PublicApiTest finds one that is missing here.
 *
 * As PublicApi.kt, from 1.0 on this file is only added to.
 */
class PositionalCallsTest {
    @Test
    fun theNodesOwnWords() {
        val version = TalosVersion("tag", "sha", "os", "arch", "platform")
        assertEquals(
            listOf("tag", "sha", "os", "arch", "platform"),
            listOf(version.tag, version.sha, version.os, version.arch, version.platform),
        )
        val condition = UnmetCondition("name", "reason")
        assertEquals(listOf("name", "reason"), listOf(condition.name, condition.reason))
        val service = ServiceStatus("id", "state", ServiceHealth.HEALTHY, "message", TIME)
        assertEquals(
            listOf("id", "state", ServiceHealth.HEALTHY, "message", TIME),
            listOf(service.id, service.state, service.health, service.healthMessage, service.lastHealthChange),
        )
        val memory = MemoryUsage(3, 2, 1)
        assertEquals(listOf(3L, 2L, 1L), listOf(memory.totalBytes, memory.availableBytes, memory.freeBytes))
        val load = LoadAverage(0.1, 0.5, 1.5)
        assertEquals(listOf(0.1, 0.5, 1.5), listOf(load.load1, load.load5, load.load15))
    }

    @Test
    fun theCluster() {
        val member = EtcdMember(1UL, "hostname", true, listOf("peer"), listOf("client"))
        assertEquals(
            listOf(1UL, "hostname", true, listOf("peer"), listOf("client")),
            listOf(member.id, member.hostname, member.isLearner, member.peerUrls, member.clientUrls),
        )
        val status = EtcdMemberStatus(1UL, 2UL, 3, 4, 5, 6, true, listOf("error"))
        assertEquals(listOf(1UL, 2UL), listOf(status.memberId, status.leaderId))
        assertEquals(listOf(3L, 4L, 5L, 6L), listOf(status.dbSizeBytes, status.dbSizeInUseBytes, status.raftIndex, status.raftTerm))
        val node = ClusterMember("id", "hostname", MachineType.WORKER, listOf("10.0.0.1"), "os")
        assertEquals(listOf("id", "hostname", "os"), listOf(node.id, node.hostname, node.operatingSystem))
    }

    @Test
    fun disksAndMounts() {
        val disk = Disk("id", "/dev/a", 1, "model", "serial", "wwid", "transport", true, false, false, "firmware")
        assertEquals(
            listOf("id", "/dev/a", "model", "serial", "wwid", "transport", "firmware"),
            listOf(disk.id, disk.devPath, disk.model, disk.serial, disk.wwid, disk.transport, disk.firmwareVersion),
        )
        assertEquals(listOf(true, false, false), listOf(disk.readOnly, disk.rotational, disk.cdrom))
        val rotational = Disk("id", "/dev/a", 1, "model", "serial", "wwid", "transport", false, true, false, "firmware")
        assertEquals(listOf(false, true, false), listOf(rotational.readOnly, rotational.rotational, rotational.cdrom))
        val mount = Mount("id", "source", "target", "xfs", "volume", true, false)
        assertEquals(
            listOf("id", "source", "target", "xfs", "volume", true, false),
            listOf(mount.id, mount.source, mount.target, mount.filesystem, mount.volumeId, mount.readOnly, mount.encrypted),
        )
    }

    @Test
    fun theNetwork() {
        val link = NetworkLink("id", 1, "alias", 2, "kind", "mac", 3, LinkOperationalState.UP, true, 4, 5, "driver")
        assertEquals(
            listOf("id", "alias", "kind", "mac", "driver"),
            listOf(link.id, link.alias, link.kind, link.hardwareAddress, link.driver),
        )
        assertEquals(listOf(1, 2, 3, 5), listOf(link.index, link.hardwareType, link.mtu, link.masterIndex))
        assertEquals(4L, link.speedMegabits)
        val address = NetworkAddress("id", "10.0.0.1/24", "link", 1, AddressFamily.IPV4, AddressScope.GLOBAL)
        assertEquals(listOf("id", "10.0.0.1/24", "link"), listOf(address.id, address.address, address.linkName))
    }

    @Test
    fun aResource() {
        val metadata = ResourceMetadata(
            "namespace",
            "type",
            "id",
            "version",
            "owner",
            "phase",
            TIME,
            LATER,
            mapOf("label" to "1"),
            mapOf("annotation" to "2"),
        )
        assertEquals(
            listOf("namespace", "type", "id", "version", "owner", "phase"),
            listOf(metadata.namespace, metadata.type, metadata.id, metadata.version, metadata.owner, metadata.phase),
        )
        assertEquals(listOf(TIME, LATER), listOf(metadata.created, metadata.updated))
        assertEquals(listOf(mapOf("label" to "1"), mapOf("annotation" to "2")), listOf(metadata.labels, metadata.annotations))
    }

    @Test
    fun whatAClientIsBuiltFrom() {
        val context = TalosContext("name", listOf("endpoint"), listOf("node"), "ca", "certificate", "key", TalosSignIn.NONE, "cluster")
        assertEquals(listOf(listOf("endpoint"), listOf("node")), listOf(context.endpoints, context.nodes))
        assertEquals(
            listOf("name", "ca", "certificate", "key", "cluster"),
            listOf(context.name, context.caPem, context.certificatePem, context.privateKeyPem, context.cluster),
        )
        // The other one is the key, which an identity does not show.
        assertEquals("certificate", TalosIdentity.Pem("certificate", "key").certificatePem)
        assertEquals("certificate", TalosIdentity.Pem("certificate", "key".encodeToByteArray()).certificatePem)
        val endpoint = TalosEndpoint("host", 1)
        assertEquals(listOf("host", 1), listOf(endpoint.host, endpoint.port))
        val limits = LogLimits(8_192, 65_536)
        assertEquals(listOf(8_192, 65_536), listOf(limits.maxLineBytes, limits.maxBufferedBytes))
    }

    @Test
    fun theFailures() {
        val cause = IllegalStateException("cause")
        val unknownType = TalosException.UnknownResourceType("type", "message")
        assertEquals(listOf("type", "message"), listOf(unknownType.type, unknownType.message))
        val failed = TalosException.Failed("status", "message")
        assertEquals(listOf("status", "message"), listOf(failed.status, failed.message))
        val unknownOutcome = TalosException.UnknownOutcome("status", "message", cause)
        assertEquals(listOf("status", "message", cause), listOf(unknownOutcome.status, unknownOutcome.message, unknownOutcome.cause))
    }

    @Test
    @OptIn(TalosWriteApi::class)
    fun aWriteThatIsAboutToGoOut() {
        val trust = ConnectionTrust(TrustKind.UNKNOWN)
        val write = OutgoingWrite(WriteAction.SHUTDOWN, "node", "endpoint", trust, null, true, 2)
        assertEquals(listOf("node", "endpoint"), listOf(write.node, write.endpoint))
        assertEquals(listOf(WriteAction.SHUTDOWN, true, 2), listOf(write.action, write.force, write.attempt))
    }

    /** By position and by name, the same call arrives: the names say which value belongs where. */
    @Test
    fun theReadsOfTheClientAndOfTheFake() = runBlocking<Unit> {
        val recorder = Recorder()
        val client: TalosClient = recorder
        client.resource("namespace", "type", "id", "node")
        client.resource(namespace = "namespace", type = "type", id = "id", node = "node")
        client.resources("namespace", "type", "node")
        client.resources(namespace = "namespace", type = "type", node = "node")
        client.logs("id", "node", true, 1, LIMITS)
        client.logs(id = "id", node = "node", follow = true, tailLines = 1, limits = LIMITS)
        client.dmesg("node", true, false, LIMITS)
        client.dmesg(node = "node", follow = true, onlyNew = false, limits = LIMITS)
        recorder.assertPairs(4)

        val fake: FakeTalosClient = recorder
        fake.resource("namespace", "type", "id", "node")
        fake.resource(namespace = "namespace", type = "type", id = "id", node = "node")
        fake.resources("namespace", "type", "node")
        fake.resources(namespace = "namespace", type = "type", node = "node")
        fake.logs("id", "node", true, 1, LIMITS)
        fake.logs(id = "id", node = "node", follow = true, tailLines = 1, limits = LIMITS)
        fake.dmesg("node", true, false, LIMITS)
        fake.dmesg(node = "node", follow = true, onlyNew = false, limits = LIMITS)
        recorder.assertPairs(4)
    }

    /** Keeps what arrives in the order of the parameters, whatever the library calls them. */
    private class Recorder : FakeTalosClient() {
        private val calls = mutableListOf<List<Any?>>()

        fun assertPairs(count: Int) {
            assertEquals(2 * count, calls.size)
            for ((byPosition, byName) in calls.chunked(2)) assertEquals(byPosition, byName)
            calls.clear()
        }

        override suspend fun resource(namespace: String, type: String, id: String, node: String?): TalosResource {
            calls += listOf(namespace, type, id, node)
            return TalosResource(METADATA, ByteArray(0), "")
        }

        override suspend fun resources(namespace: String, type: String, node: String?): List<TalosResource> {
            calls += listOf(namespace, type, node)
            return emptyList()
        }

        override fun logs(id: String, node: String?, follow: Boolean, tailLines: Int?, limits: LogLimits): Flow<LogLine> {
            calls += listOf(id, node, follow, tailLines, limits)
            return emptyFlow()
        }

        override fun dmesg(node: String?, follow: Boolean, onlyNew: Boolean, limits: LogLimits): Flow<LogLine> {
            calls += listOf(node, follow, onlyNew, limits)
            return emptyFlow()
        }
    }

    private companion object {
        val TIME = Instant.fromEpochSeconds(1)
        val LATER = Instant.fromEpochSeconds(2)
        val LIMITS = LogLimits(8_192, 65_536)
        val METADATA = ResourceMetadata("namespace", "type", "id", "1", "", "running", null, null)
    }
}
