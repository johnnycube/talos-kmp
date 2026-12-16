package io.github.johnnycube.taloskmp.client

import io.github.johnnycube.taloskmp.config.TalosContext
import io.github.johnnycube.taloskmp.writes.TalosWriter
import org.junit.Assume.assumeTrue
import java.io.File

/**
 * The only two ways a live test gets a writer, each behind its guard. `LiveWriteSourceTest` holds the live tests to it: they
 * name no other way to one.
 */
internal object LiveWriters {
    /** A writer to [nodes], the nodes [LiveWriteGuard] said yes to, by their own `Version` answers. */
    class Docker(val nodes: Map<String, TalosVersion>, val writes: TalosWriter)

    /**
     * For a cluster in docker, where Talos refuses every write. Asks the cluster itself which nodes it has and what they run;
     * the test is skipped unless [LiveWriteGuard] says yes to all of them. The writer sends to those nodes alone.
     */
    suspend fun docker(talos: TalosClient): Docker {
        val nodes = talos.clusterMembers().map { it.addresses.first() }.distinct().associateWith { talos.version(it) }
        val refusal = LiveWriteGuard.refusal(nodes)
        assumeTrue("no write sent: $refusal", refusal == null)
        return Docker(nodes, talos.writer { write -> write.node in nodes })
    }

    /**
     * For the throwaway machine whose files are in [directory]: asks [VmWriteGuard] anew for every write. [context] and
     * [endpoints] are what [talos] was made from; the check compares them with what is about to be sent.
     */
    fun vm(
        talos: TalosClient,
        context: TalosContext,
        endpoints: List<String>,
        directory: File,
        onLeaving: () -> Unit = {},
    ): VmWriter = VmWriter(
        runFile = { directory.resolve("run.properties").readText() },
        facts = { VmFacts.read(talos, context, endpoints, it.pid) },
        process = VmFacts::command,
        writer = { check -> talos.writer(check) },
        onLeaving = onLeaving,
    )
}
