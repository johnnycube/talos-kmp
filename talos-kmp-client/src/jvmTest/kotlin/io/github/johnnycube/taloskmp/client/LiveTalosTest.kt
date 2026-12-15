package io.github.johnnycube.taloskmp.client

import io.github.johnnycube.taloskmp.config.Talosconfig
import io.github.johnnycube.taloskmp.writes.SendCheck
import io.github.johnnycube.taloskmp.writes.WriteAccepted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Against a real cluster: set TALOS_KMP_IT_TALOSCONFIG to a talosconfig (os:reader is enough). One test per call of
 * the client, so a run against a Talos minor says which call works there; each runs against every node discovery
 * lists, the etcd calls against every control plane node. One more closes a client while it follows a log, which must
 * leave nothing in the log, and one asks for resources that are not there or not allowed: an unknown type, a missing
 * resource, a secret, a namespace the node does not have. The writes (reboot, shutdown, upgrade) are sent only where
 * Talos refuses them whatever the role, see [LiveWriteGuard]: a cluster in docker on Talos 1.12 or newer. Without the variable
 * the tests are reported as skipped; the compatibility workflow fails a run with a skipped test.
 */
class LiveTalosTest {
    private val path = System.getenv("TALOS_KMP_IT_TALOSCONFIG")

    @BeforeTest
    fun onlyWithACluster() = assumeTrue("TALOS_KMP_IT_TALOSCONFIG is not set", !path.isNullOrBlank())

    private fun live(block: suspend (talos: TalosClient, members: List<ClusterMember>) -> Unit) = runBlocking<Unit> {
        val context = Talosconfig.parse(File(path!!).readText()).context()
        TalosClients.fromContext(context).use { talos ->
            val members = talos.clusterMembers()
            assertTrue(members.isNotEmpty(), "discovery lists the nodes")
            block(talos, members)
        }
    }

    private val ClusterMember.node: String get() = addresses.first()

    /** The roles of the talosconfig, the organizations of its certificate (`os:reader`, `os:admin`, ...). */
    private val roles: Set<String> by lazy {
        val pem = Talosconfig.parse(File(path!!).readText()).context().certificatePem!!
        val certificate = java.security.cert.CertificateFactory.getInstance("X.509")
            .generateCertificate(pem.byteInputStream()) as java.security.cert.X509Certificate
        org.bouncycastle.asn1.x500.X500Name(certificate.subjectX500Principal.name)
            .getRDNs(org.bouncycastle.asn1.x500.style.BCStyle.O)
            .flatMap { rdn -> rdn.typesAndValues.map { it.value.toString() } }
            .toSet()
    }

    private val role: String get() = roles.sorted().joinToString(",")

    private val List<ClusterMember>.controlPlane: List<ClusterMember> get() = filter { it.machineType == MachineType.CONTROL_PLANE }

    @Test
    fun clusterMembersListsEveryNodeWithAControlPlane() = live { _, members ->
        println("members: " + members.joinToString { "${it.hostname} ${it.machineType} ${it.addresses}" })
        assertTrue(members.controlPlane.isNotEmpty(), "a control plane node among $members")
        assertTrue(members.all { it.addresses.isNotEmpty() && it.hostname.isNotBlank() })
    }

    @Test
    fun versionOfEveryNode() = live { talos, members ->
        for (member in members) {
            val version = talos.version(member.node)
            println("${member.hostname}: ${version.tag}")
            assertTrue(version.tag.startsWith("v"), version.tag)
        }
    }

    /**
     * The Hostname call answers the kernel's hostname, which Talos sets without the domain; discovery lists the name with
     * it (`HostnameStatus` FQDN). A node in docker keeps its container's name in the kernel: Talos does not set it there.
     */
    @Test
    fun hostnameOfEveryNode() = live { talos, members ->
        for (member in members) {
            val hostname = talos.hostname(member.node)
            println("${member.hostname}: kernel hostname $hostname")
            assertEquals(member.hostname.substringBefore('.'), hostname)
        }
    }

    @Test
    fun machineStatusOfEveryNode() = live { talos, members ->
        for (member in members) {
            val status = talos.machineStatus(member.node)
            println("${member.hostname}: ${status.stage} ready=${status.ready}")
            assertEquals(MachineStage.RUNNING, status.stage)
        }
    }

    @Test
    fun servicesOfEveryNode() = live { talos, members ->
        for (member in members) {
            val services = talos.services(member.node)
            println("${member.hostname}: services=${services.count { it.health == ServiceHealth.HEALTHY }}/${services.size} healthy")
            assertTrue(services.isNotEmpty())
        }
    }

    @Test
    fun memoryOfEveryNode() = live { talos, members ->
        for (member in members) {
            val memory = talos.memory(member.node)
            println("${member.hostname}: mem=${(memory.usedFraction * 100).toInt()}%")
            assertTrue(memory.usedFraction in 0.0..1.0, "$memory")
        }
    }

    @Test
    fun loadAverageOfEveryNode() = live { talos, members ->
        for (member in members) {
            val load = talos.loadAverage(member.node)
            println("${member.hostname}: load1=${load.load1}")
            assertTrue(load.load1 >= 0.0)
        }
    }

    @Test
    fun etcdMembersOnEveryControlPlaneNode() = live { talos, members ->
        for (member in members.controlPlane) {
            assertEquals(members.controlPlane.size, talos.etcdMembers(member.node).size)
        }
    }

    @Test
    fun etcdStatusOnEveryControlPlaneNode() = live { talos, members ->
        for (member in members.controlPlane) {
            val etcd = talos.etcdStatus(member.node)
            println("${member.hostname}: etcd member ${etcd.memberId} leader=${etcd.isLeader} db=${etcd.dbSizeBytes / 1_000_000} MB")
            assertTrue(etcd.dbSizeBytes > 0)
        }
    }

    @Test
    fun disksOfEveryNode() = live { talos, members ->
        for (member in members) {
            // A node in docker has no disk of its own, so the list may be empty there.
            val disks = talos.disks(member.node)
            println("${member.hostname}: disks=${disks.map { "${it.id} ${it.sizeBytes} ${it.transport} fw=${it.firmwareVersion}" }}")
            assertTrue(disks.all { it.id.isNotBlank() && it.devPath.startsWith("/dev/") }, "$disks")
        }
    }

    @Test
    fun networkLinksOfEveryNode() = live { talos, members ->
        for (member in members) {
            val links = talos.networkLinks(member.node)
            println(
                "${member.hostname}: links=${links.map {
                    "${it.id} ${it.hardwareType} ${it.kind} ${it.operationalState} ${it.hardwareAddress}"
                }}",
            )
            val loopback = links.single { it.id == "lo" }
            assertEquals(772, loopback.hardwareType)
            assertTrue(links.any { it.id != "lo" && it.operationalState == LinkOperationalState.UP && it.mtu > 0 }, "$links")
        }
    }

    @Test
    fun networkAddressesOfEveryNode() = live { talos, members ->
        for (member in members) {
            val addresses = talos.networkAddresses(member.node)
            println("${member.hostname}: addresses=${addresses.map { "${it.address} ${it.linkName} ${it.family} ${it.scope}" }}")
            assertTrue(addresses.any { it.address == "127.0.0.1/8" && it.linkName == "lo" && it.scope == AddressScope.HOST }, "$addresses")
            val node = addresses.single { it.address.substringBefore('/') == member.node }
            assertEquals(AddressFamily.IPV4, node.family)
            assertEquals(AddressScope.GLOBAL, node.scope)
        }
    }

    @Test
    fun mountsOfEveryNode() = live { talos, members ->
        for (member in members) {
            val mounts = talos.mounts(member.node)
            println("${member.hostname}: mounts=${mounts.map { "${it.id} ${it.target} ${it.filesystem}" }}")
            assertEquals("/var", mounts.single { it.id == "EPHEMERAL" }.target)
        }
    }

    @Test
    fun resourcesOfAnyTypeOnEveryNode() = live { talos, members ->
        for (member in members) {
            val status = talos.resource("runtime", "MachineStatuses.runtime.talos.dev", "machine", member.node)
            assertEquals("machine", status.metadata.id)
            assertTrue(status.protoSpec().isNotEmpty() && status.yamlSpec.contains("stage"), "${status.yamlSpec.take(200)}")
            assertTrue(status.metadata.created != null && status.metadata.updated != null)
            val links = talos.resources("network", "LinkStatuses.net.talos.dev", member.node)
            assertEquals(talos.networkLinks(member.node).map { it.id }, links.map { it.metadata.id })
            println("${member.hostname}: machine status v${status.metadata.version}, ${status.protoSpec().size} bytes, links ${links.size}")
        }
    }

    @Test
    fun resourceFailuresAreTyped() = live { talos, members ->
        val node = members.first().node
        val unknown = assertFailsWith<TalosException.UnknownResourceType> { talos.resources("runtime", "NoSuchThings.talos.dev", node) }
        println("unknown type, list: ${unknown.message}")
        val unknownGet =
            assertFailsWith<TalosException.UnknownResourceType> { talos.resource("runtime", "NoSuchThings.talos.dev", "x", node) }
        println("unknown type, get: ${unknownGet.message}")
        // An alias is not a type.
        assertFailsWith<TalosException.UnknownResourceType> { talos.resources("runtime", "disks", node) }
        val missing =
            assertFailsWith<TalosException.NotFound> { talos.resource("runtime", "MachineStatuses.runtime.talos.dev", "nope", node) }
        println("missing resource: ${missing.message}")
        assertTrue(missing !is TalosException.UnknownResourceType)
        // A secret: os:reader may not read it, a role that may gets it.
        val secrets = runCatching { talos.resources("secrets", "OSRootSecrets.secrets.talos.dev", node) }
        when (role) {
            "os:reader" -> assertIs<TalosException.PermissionDenied>(secrets.exceptionOrNull(), "$secrets")
            else -> println("role $role: secrets ${secrets.map { it.size }}")
        }
        // A namespace the node does not have is refused too.
        val namespace =
            assertFailsWith<TalosException.PermissionDenied> { talos.resources("no-such-namespace", "Disks.block.talos.dev", node) }
        println("unknown namespace: ${namespace.message}; secrets: ${secrets.exceptionOrNull()?.message}")
    }

    @Test
    fun logIdsOfEveryNode() = live { talos, members ->
        for (member in members) {
            val ids = talos.logIds(member.node)
            println("${member.hostname} logs: $ids")
            assertTrue(ids.containsAll(listOf("kubelet", "machined")))
        }
    }

    @Test
    fun serviceLogsEndOrStayOpenWhenFollowed() = live { talos, members ->
        val node = members.controlPlane.first().node

        // The last lines of the kubelet log, and then all the node keeps of it: both end, and the second has the lines
        // of the first.
        val tail = talos.logs("kubelet", node, tailLines = 5).toList()
        val kept = talos.logs("kubelet", node).toList()
        println("kubelet on $node: ${kept.size} lines kept, ${kept.count { it.truncated }} truncated")
        assertEquals(5, tail.size)
        assertTrue(kept.none { it.skippedBefore > 0 })
        assertTrue(kept.map { it.text }.containsAll(tail.map { it.text }))

        // Followed, the stream stays open: lines for a few seconds, then the collector leaves.
        val started = TimeSource.Monotonic.markNow()
        var followed = 0
        val ended = withTimeoutOrNull(4.seconds) {
            talos.logs("kubelet", node, follow = true, tailLines = 3).collect { line ->
                followed++
                if (followed <= 5) println("  kubelet +${started.elapsedNow().inWholeMilliseconds} ms: ${line.text.take(100)}")
            }
        }
        assertEquals(null, ended, "a followed log does not end by itself")
        assertTrue(followed >= 3, "the last three lines came first")
        println("kubelet followed for ${started.elapsedNow()}: $followed lines")

        // A log the node does not have, and the same calls right afterwards on the same connection.
        val unknown = assertFailsWith<TalosException.Failed> { talos.logs("no-such-log", node, follow = true).toList() }
        println("unknown log: ${unknown.status} ${unknown.message}")
        assertTrue(talos.version(node).tag.startsWith("v"))
    }

    @Test
    fun theKernelLogEndsOrIsFollowedFromTheTail() = live { talos, members ->
        val node = members.controlPlane.first().node
        val kernel = talos.dmesg(node).toList()
        println("dmesg on $node: ${kernel.size} lines, last: ${kernel.lastOrNull()?.text?.take(100)}")
        assertTrue(kernel.isNotEmpty())
        val quiet = withTimeoutOrNull(3.seconds) { talos.dmesg(node, follow = true, onlyNew = true).take(1).toList() }
        println("dmesg followed from the tail for 3 s: ${quiet?.size ?: 0} new lines")
    }

    /**
     * A write against every node, where it cannot change anything: only when every node runs in docker ("container"
     * platform) on Talos 1.12 or newer, see [LiveWriteGuard]; Talos refuses reboot, shutdown and upgrade there before
     * it does anything. Against any other cluster the test is skipped, whatever the role: it would reboot, shut down
     * or upgrade real machines. The answer the test expects is Talos's rule for the role (`machined.go` of 1.12 to
     * 1.14 and of v1.15.0-rc.0): reboot and shutdown for `os:operator` and `os:admin`, upgrade for `os:admin`; with another role
     * `PERMISSION_DENIED`, otherwise `FAILED_PRECONDITION` for container mode.
     */
    private fun refusedWrite(allowed: Set<String>, write: suspend (talos: TalosClient, node: String) -> WriteAccepted) =
        live { talos, members ->
            val versions = members.map { it.node }.distinct().associateWith { talos.version(it) }
            val refusal = LiveWriteGuard.refusal(versions)
            assumeTrue("no write sent: $refusal", refusal == null)
            for ((node, version) in versions) {
                val outcome = runCatching { write(talos, node) }
                val failure = outcome.exceptionOrNull()
                println(
                    "$node (${version.platform}, ${version.tag}), role $role: ${failure?.let {
                        "${it::class.simpleName} ${it.message}"
                    } ?: outcome}",
                )
                if (roles.none { it in allowed }) {
                    assertIs<TalosException.PermissionDenied>(failure, "$outcome")
                } else {
                    val refused = assertIs<TalosException.Failed>(failure, "$outcome")
                    assertEquals("FAILED_PRECONDITION", refused.status)
                    assertEquals("method is not supported in container mode", refused.message)
                }
            }
        }

    @Test
    fun rebootOfEveryNodeIsRefusedWhereItCannotChangeAnything() =
        refusedWrite(setOf("os:admin", "os:operator")) { talos, node -> talos.writer(SendCheck.Always).reboot(node) }

    @Test
    fun shutdownOfEveryNodeIsRefusedWhereItCannotChangeAnything() =
        refusedWrite(setOf("os:admin", "os:operator")) { talos, node -> talos.writer(SendCheck.Always).shutdown(node) }

    @Test
    fun upgradeOfEveryNodeIsRefusedWhereItCannotChangeAnything() =
        refusedWrite(setOf("os:admin")) { talos, node ->
            talos.writer(SendCheck.Always).upgrade(node, "ghcr.io/siderolabs/installer:${talos.version(node).tag}")
        }

    /** Not a call: a client closed while it follows a log, as a lock of the app closes it, must leave nothing in the log. */
    @Test
    fun closesItsConnectionsWithoutAWordInTheLog() = runBlocking<Unit> {
        val context = Talosconfig.parse(File(path!!).readText()).context()
        JulCapture().use { log ->
            var sockets: ClientSockets? = null
            var pool: okhttp3.ConnectionPool? = null
            val talos = TalosClients.create(
                context.endpoints.map(TalosEndpoint::parse),
                context.caPem!!,
                TalosIdentity.Pem(context.certificatePem!!, context.privateKeyPem!!),
                GrpcTalosClient.DEFAULT_CALL_TIMEOUT,
                5.seconds,
                GrpcTalosClient.DEFAULT_MAX_LOG_STREAMS,
                keepalive = null,
            ) { h, s ->
                pool = h.connectionPool
                sockets = s
            }
            val node = talos.clusterMembers().controlPlane.first().node
            assertTrue(talos.version(node).tag.startsWith("v"))
            coroutineScope {
                val first = CompletableDeferred<Unit>()
                val stream = launch(Dispatchers.Default) {
                    runCatching { talos.logs("kubelet", node, follow = true, tailLines = 1).collect { first.complete(Unit) } }
                }
                withTimeout(10.seconds) { first.await() }
                talos.close()
                stream.join()
            }
            val deadline = TimeSource.Monotonic.markNow() + 2.seconds
            while ((sockets!!.openSockets() > 0 || pool!!.connectionCount() > 0) && deadline.hasNotPassedNow()) delay(10)
            assertEquals(0, sockets!!.openSockets(), "the client's sockets are closed")
            assertEquals(0, pool!!.connectionCount(), "the pool holds no connection")
            delay(500)
            assertEquals(emptyList(), log.atLeast(java.util.logging.Level.WARNING))
            println("closed: ${log.atLeast(java.util.logging.Level.FINE).count { "close_notify" in it }} close_notify records")
        }
    }
}
