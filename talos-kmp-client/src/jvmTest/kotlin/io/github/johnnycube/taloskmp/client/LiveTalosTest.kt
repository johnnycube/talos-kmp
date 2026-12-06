package io.github.johnnycube.taloskmp.client

import io.github.johnnycube.taloskmp.config.Talosconfig
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Against a real cluster: set TALOS_KMP_IT_TALOSCONFIG to a talosconfig (os:reader is enough). Every call of
 * the client runs against every node discovery lists. Skipped without it.
 */
class LiveTalosTest {
    private val path = System.getenv("TALOS_KMP_IT_TALOSCONFIG")

    @Test
    fun readsTheClusterThroughTheTalosApi() = runBlocking<Unit> {
        if (path.isNullOrBlank()) return@runBlocking
        val context = Talosconfig.parse(File(path).readText()).context()
        TalosClients.fromContext(context).use { talos ->
            val members = talos.clusterMembers()
            assertTrue(members.isNotEmpty(), "discovery lists the nodes")
            println("members: " + members.joinToString { "${it.hostname} ${it.machineType} ${it.addresses}" })
            for (member in members) {
                val node = member.addresses.first()
                val version = talos.version(node)
                val status = talos.machineStatus(node)
                val services = talos.services(node)
                val memory = talos.memory(node)
                val load = talos.loadAverage(node)
                println(
                    "${member.hostname}: ${version.tag} ${status.stage} ready=${status.ready} " +
                        "services=${services.count { it.health == ServiceHealth.HEALTHY }}/${services.size} healthy " +
                        "mem=${(memory.usedFraction * 100).toInt()}% load1=${load.load1}",
                )
                assertTrue(version.tag.startsWith("v"))
                if (member.machineType == MachineType.CONTROL_PLANE) {
                    val etcd = talos.etcdStatus(node)
                    assertEquals(members.count { it.machineType == MachineType.CONTROL_PLANE }, talos.etcdMembers(node).size)
                    println("  etcd member ${etcd.memberId} leader=${etcd.isLeader} db=${etcd.dbSizeBytes / 1_000_000} MB")
                }
            }
        }
    }
}
