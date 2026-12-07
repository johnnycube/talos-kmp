package io.github.johnnycube.taloskmp.client

import io.github.johnnycube.taloskmp.config.Talosconfig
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
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Against a real cluster: set TALOS_KMP_IT_TALOSCONFIG to a talosconfig (os:reader is enough). One test per call of
 * the client, so a run against a Talos minor says which call works there; each runs against every node discovery
 * lists, the etcd calls against every control plane node. One more closes a client while it follows a log, which must
 * leave nothing in the log. Without the variable the tests are reported as skipped; the compatibility workflow fails
 * a run with a skipped test.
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

    @Test
    fun hostnameOfEveryNode() = live { talos, members ->
        for (member in members) {
            assertEquals(member.hostname, talos.hostname(member.node))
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
        val quiet = withTimeoutOrNull(3.seconds) { talos.dmesg(node, follow = true, tail = true).take(1).toList() }
        println("dmesg followed from the tail for 3 s: ${quiet?.size ?: 0} new lines")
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
            ) { p, s ->
                pool = p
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
