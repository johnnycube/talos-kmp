package io.github.johnnycube.taloskmp.client

import io.github.johnnycube.taloskmp.config.TalosContext
import io.github.johnnycube.taloskmp.writes.RebootMode
import io.github.johnnycube.taloskmp.writes.SendCheck
import io.github.johnnycube.taloskmp.writes.TalosWriter
import io.github.johnnycube.taloskmp.writes.TrustKind
import io.github.johnnycube.taloskmp.writes.WriteAccepted
import io.github.johnnycube.taloskmp.writes.WriteAction
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The one way a test may really reboot or shut down a machine: the throwaway machine that `compatibility/talos_vm.py`
 * made for this run, in QEMU on this computer, and nothing else. It is apart from [LiveWriteGuard], whose rule (every
 * node in docker, where Talos refuses the writes) stays as it is for every other live test.
 *
 * What the machine must be comes from the script's run file ([VmRun]), never from the machine or the talosconfig. What it
 * is, is read anew right before each write ([VmFacts]). All conditions of [refusals] must hold; what is missing or cannot
 * be read refuses.
 */
internal object VmWriteGuard {
    /** The machine's own loopback, the only node a write may name: the call cannot go on to another machine. */
    const val NODE = "127.0.0.1"

    /** How old the facts may be when the write leaves. */
    val FRESH: Duration = 3.seconds

    /** Why no write may be sent to what [seen] describes; empty when one may. */
    fun refusals(run: VmRun, seen: VmFacts): List<String> = buildList {
        // A literal address, so no name that resolves elsewhere; and only this computer's loopback.
        if (seen.endpoints.isEmpty() || seen.endpoints.any { !LOOPBACK_ENDPOINT.matches(it) }) {
            add("endpoint: ${seen.endpoints} is not 127.0.0.1 with a port alone")
        }
        if (seen.nodes.any { it != NODE }) add("nodes: the talosconfig names ${seen.nodes}, not $NODE alone")
        if (seen.caSha256 != listOf(run.caSha256)) add("CA: ${seen.caSha256} is not the CA made for this run")
        val member = seen.members?.singleOrNull()
        when {
            member == null -> add("members: ${seen.members?.size ?: "unreadable"}, not one machine")
            member.hostname != run.hostname -> add("members: the one machine is called ${member.hostname}")
            member.addresses != listOf(run.guestAddress) -> add("members: ${member.addresses} is not ${run.guestAddress} alone")
        }
        val etcd = seen.etcdMembers?.singleOrNull()
        when {
            etcd == null -> add("etcd: ${seen.etcdMembers?.size ?: "unreadable"}, not one member")
            etcd.hostname != run.hostname -> add("etcd: the one member is called ${etcd.hostname}")
            (etcd.peerUrls + etcd.clientUrls).any { hostOf(it) != run.guestAddress } ->
                add("etcd: ${etcd.peerUrls + etcd.clientUrls} names more than ${run.guestAddress}")
        }
        if (seen.hostname != run.hostname) add("hostname: ${seen.hostname} is not the one made for this run")
        if (seen.uuid != run.uuid) add("UUID: ${seen.uuid} is not the one made for this run")
        if (seen.version?.platform != "metal" || seen.version.tag != run.talos) {
            add("version: ${seen.version?.tag} on ${seen.version?.platform} is not ${run.talos} on metal")
        }
        addAll(processRefusals(run, seen.process))
    }

    /** Whether the process of the run file is QEMU with this machine, forwarding to this port, and cut off. */
    fun processRefusals(run: VmRun, process: List<String>?): List<String> = buildList {
        if (process?.firstOrNull()?.substringAfterLast('/') != "qemu-system-x86_64") {
            add("process: ${run.pid} is not QEMU")
            return@buildList
        }
        if (after(process, "-smbios") != listOf("type=1,uuid=${run.uuid}")) add("process: QEMU runs another machine")
        val networks = after(process, "-netdev") + after(process, "-nic") + after(process, "-net")
        if (networks.size != 1) {
            add("process: QEMU has ${networks.size} networks, not one")
            return@buildList
        }
        val options = networks.single().split(',')
        val forwards = options.filter { it.startsWith("hostfwd=") }
        if (options.firstOrNull() != "user" || forwards != listOf("hostfwd=tcp:127.0.0.1:${run.port}-:50000")) {
            add("process: QEMU's network is not the user network with port ${run.port} on 127.0.0.1 alone")
        }
        // `guestfwd` for one would let the machine out in spite of `restrict`.
        val restricts = options.filter { it.startsWith("restrict=") }
        val others = options.drop(1) - setOf("id=n0", "ipv6=off") - forwards.toSet() - restricts.toSet()
        if (others.isNotEmpty()) add("process: QEMU's network has options the script does not set: $others")
        if (restricts != listOf("restrict=on")) add("restrict: the machine is not cut off from the network")
    }

    private fun after(command: List<String>, option: String): List<String> =
        command.zipWithNext().filter { it.first == option }.map { it.second }

    private fun hostOf(url: String): String? = runCatching { java.net.URI(url).host }.getOrNull()

    private val LOOPBACK_ENDPOINT = Regex("""127\.0\.0\.1:\d{1,5}""")
}

/** What the script made for this run. Every line must be there once and have its form, or there is no run. */
internal class VmRun private constructor(
    val hostname: String,
    val uuid: String,
    val caSha256: String,
    val port: Int,
    val guestAddress: String,
    val talos: String,
    val pid: Long,
) {
    companion object {
        private val FORMS = mapOf(
            "hostname" to Regex("""w1-[0-9a-f]{12}"""),
            "uuid" to Regex("""[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"""),
            "caSha256" to Regex("""[0-9a-f]{64}"""),
            "port" to Regex("""[1-9]\d{3,4}"""),
            // QEMU's user network, which exists inside the QEMU process only.
            "guestAddress" to Regex("""10\.0\.2\.\d{1,3}"""),
            "talos" to Regex("""v\d+\.\d+\.\d+"""),
            "restrict" to Regex("on"),
            "pid" to Regex("""[1-9]\d*"""),
        )

        /** @throws IllegalArgumentException when anything is missing, twice, unknown or malformed. */
        fun parse(text: String): VmRun {
            val lines = text.lines().filter { it.isNotEmpty() }.map { it.substringBefore('=') to it.substringAfter('=', "") }
            require(lines.map { it.first }.sorted() == FORMS.keys.sorted()) { "the run file has not each line once" }
            val values = lines.toMap()
            for ((name, form) in FORMS) require(form.matches(values.getValue(name))) { "the run file's $name is malformed" }
            return VmRun(
                hostname = values.getValue("hostname"),
                uuid = values.getValue("uuid"),
                caSha256 = values.getValue("caSha256"),
                port = values.getValue("port").toInt(),
                guestAddress = values.getValue("guestAddress"),
                talos = values.getValue("talos"),
                pid = values.getValue("pid").toLong(),
            )
        }
    }
}

/** What is there right now; null is what could not be read. */
internal data class VmFacts(
    /** The addresses the client dials. */
    val endpoints: List<String>,
    /** The nodes the talosconfig names. */
    val nodes: List<String>,
    /** The certificates of the CA the client trusts. */
    val caSha256: List<String>,
    val members: List<ClusterMember>?,
    val etcdMembers: List<EtcdMember>?,
    val hostname: String?,
    /** The SMBIOS UUID as Talos reads it from the firmware. */
    val uuid: String?,
    val version: TalosVersion?,
    /** The command line of the process the run file names. */
    val process: List<String>?,
) {
    companion object {
        suspend fun read(talos: TalosClient, context: TalosContext, endpoints: List<String>, pid: Long): VmFacts = VmFacts(
            endpoints = endpoints,
            nodes = context.nodes,
            caSha256 = fingerprints(context.caPem),
            members = answer { talos.clusterMembers(VmWriteGuard.NODE) },
            etcdMembers = answer { talos.etcdMembers(VmWriteGuard.NODE) },
            hostname = answer { talos.hostname(VmWriteGuard.NODE) },
            uuid = answer {
                val type = "SystemInformations.hardware.talos.dev"
                val spec = talos.resource("hardware", type, "systeminformation", VmWriteGuard.NODE).yamlSpec
                Regex("""(?m)^uuid: (\S+)$""").findAll(spec).singleOrNull()?.groupValues?.get(1)
            },
            version = answer { talos.version(VmWriteGuard.NODE) },
            process = command(pid),
        )

        fun command(pid: Long): List<String>? =
            runCatching { File("/proc/$pid/cmdline").readText().split('\u0000').filter { it.isNotEmpty() } }.getOrNull()

        private suspend fun <T> answer(read: suspend () -> T): T? = try {
            read()
        } catch (_: TalosException) {
            null
        }

        private fun fingerprints(pem: String?): List<String> = CertificateFactory.getInstance("X.509")
            .generateCertificates(pem.orEmpty().byteInputStream())
            .map { certificate -> MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) } }
    }
}

/** No write was sent: what [VmWriteGuard] found. */
internal class VmRefused(val reasons: List<String>) : IllegalStateException("no write sent: $reasons")

/**
 * Sends a write to the machine of a run, and only after [VmWriteGuard] found nothing against it: the run file and the facts
 * are read for each write, and the write's own check asks once more what it is about to send, to whom, with which trust and
 * how old the facts are.
 */
internal class VmWriter(
    private val runFile: () -> String,
    private val facts: suspend (VmRun) -> VmFacts,
    private val process: (Long) -> List<String>?,
    private val writer: (SendCheck) -> TalosWriter,
    private val time: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    /** Told when the guard let the write go, right before it leaves. */
    private val onLeaving: () -> Unit = {},
) {
    suspend fun reboot(mode: RebootMode = RebootMode.DEFAULT): WriteAccepted =
        allowed(WriteAction.REBOOT, mode).reboot(VmWriteGuard.NODE, mode)

    suspend fun shutdown(): WriteAccepted = allowed(WriteAction.SHUTDOWN, mode = null).shutdown(VmWriteGuard.NODE)

    private suspend fun allowed(action: WriteAction, mode: RebootMode?): TalosWriter {
        val started = time.markNow()
        val run = try {
            VmRun.parse(runFile())
        } catch (e: Exception) {
            throw VmRefused(listOf("run file: ${e.message}"))
        }
        val seen = facts(run)
        val refusals = VmWriteGuard.refusals(run, seen)
        if (refusals.isNotEmpty()) throw VmRefused(refusals)
        return writer(check(run, seen, action, mode, started))
    }

    private fun check(run: VmRun, seen: VmFacts, action: WriteAction, mode: RebootMode?, started: ComparableTimeMark): SendCheck {
        val used = java.util.concurrent.atomic.AtomicBoolean()
        return SendCheck { write ->
            val yes = write.action == action && write.rebootMode == mode && !write.force &&
                write.node == VmWriteGuard.NODE &&
                write.endpoint in seen.endpoints &&
                write.trust.kind == TrustKind.CUSTOM_CA && write.trust.caCertificatesSha256 == listOf(run.caSha256) &&
                started.elapsedNow() <= VmWriteGuard.FRESH &&
                VmWriteGuard.processRefusals(run, process(run.pid)).isEmpty() &&
                used.compareAndSet(false, true)
            if (yes) onLeaving()
            yes
        }
    }
}
