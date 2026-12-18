package io.github.johnnycube.taloskmp.client

import io.github.johnnycube.taloskmp.config.Talosconfig
import io.github.johnnycube.taloskmp.writes.RebootMode
import io.github.johnnycube.taloskmp.writes.WriteAccepted
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.runners.MethodSorters
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Instant
import java.time.ZoneId
import kotlin.concurrent.thread
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Reboots and shuts down a machine for real: the throwaway one that `compatibility/talos_vm.py create DIR` made in QEMU on
 * this computer, and no other ([VmWriteGuard]). `TALOS_KMP_IT_VM` names its DIR; without it every test is skipped.
 *
 * ```
 * python3 compatibility/talos_vm.py create /tmp/w1
 * TALOS_KMP_IT_VM=/tmp/w1 ./gradlew --no-build-cache :talos-kmp-client:jvmTest --rerun --tests '*.LiveVmWriteTest' -i
 * python3 compatibility/talos_vm.py destroy /tmp/w1
 * ```
 *
 * The tests run in the order of their names, the shutdown last. That the machine went and came back is taken from outside
 * the library, from DIR/timeline.log: the boot id of the kernel that runs, and QEMU's own events.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class LiveVmWriteTest {
    private val directory = System.getenv("TALOS_KMP_IT_VM").orEmpty().let(::File)

    @BeforeTest
    fun onlyWithAMachine() = assumeTrue("TALOS_KMP_IT_VM is not set", directory.path.isNotEmpty())

    private val context by lazy { Talosconfig.parse(directory.resolve("operator").readText()).context() }

    private fun client(port: Int): Pair<TalosClient, List<String>> {
        val endpoints = listOf("127.0.0.1:$port")
        val talos = TalosClients.create(
            endpoints.map(TalosEndpoint::parse),
            context.caPem!!,
            TalosIdentity.Pem(context.certificatePem!!, context.privateKeyPem!!),
        )
        return talos to endpoints
    }

    /** The only writer here: it asks [VmWriteGuard] anew for every write. */
    private fun guarded(talos: TalosClient, endpoints: List<String>, onLeaving: () -> Unit = {}) =
        LiveWriters.vm(talos, context, endpoints, directory, onLeaving)

    private fun say(text: String) = println("W1 ${Instant.now().atZone(ZoneId.systemDefault()).toLocalTime()} $text")

    private val port: Int get() = VmRun.parse(directory.resolve("run.properties").readText()).port

    private fun bootId(): String? = directory.resolve("timeline.log").readLines()
        .mapNotNull { it.substringAfter(" boot id: ", "").takeIf { id -> "-" in id } }.lastOrNull()

    private fun resets(): Int = directory.resolve("timeline.log").readLines().count { "qemu: RESET" in it }

    /** Tells a follower in another process, such as an app's own test, what left and when it was answered. A refused write never left. */
    private fun announce(action: String, sent: Instant?, outcome: String) {
        if (sent == null) return
        directory.resolve("writes.log").appendText("$action;${sent.toEpochMilli()};${Instant.now().toEpochMilli()};$outcome\n")
    }

    private suspend fun describe(talos: TalosClient): String = try {
        talos.machineStatus(VmWriteGuard.NODE).let { status ->
            "${status.stage} ready=${status.ready} ${status.unmetConditions.joinToString { it.name }}".trim()
        }
    } catch (e: TalosException) {
        "${e::class.simpleName}: ${e.message}"
    }

    /** Polls until [end] says so, and says each change of what the machine answers. */
    private suspend fun watch(talos: TalosClient, limit: Duration, end: suspend (String) -> Boolean) = withTimeout(limit) {
        var last = ""
        do {
            val now = describe(talos)
            if (now != last) say("  $now")
            last = now
            delay(250.milliseconds)
        } while (!end(now))
    }

    /**
     * Up, ready, and with its control plane pods for ten seconds: the next write starts from rest, and a follower that
     * polls every few seconds saw the end of the last one. Talos says ready for a moment before it knows its static pods.
     */
    private suspend fun settled(talos: TalosClient) {
        var since: TimeSource.Monotonic.ValueTimeMark? = null
        watch(talos, 5.minutes) {
            since = if (it.startsWith("RUNNING ready=true") && podsReady(talos)) since ?: TimeSource.Monotonic.markNow() else null
            since?.let { mark -> mark.elapsedNow() > 10.seconds } == true
        }
    }

    private suspend fun podsReady(talos: TalosClient): Boolean = runCatching {
        val pods = talos.resources("k8s", "StaticPodStatuses.kubernetes.talos.dev", VmWriteGuard.NODE)
        pods.size == 3 && talos.etcdStatus(VmWriteGuard.NODE).isLeader
    }.getOrDefault(false)

    private suspend fun backAs(talos: TalosClient, before: String?) {
        watch(talos, 5.minutes) { bootId() != before && it.startsWith("RUNNING ready=true") && podsReady(talos) }
        assertNotEquals(before, bootId(), "another kernel runs")
        say("back, boot id ${bootId()}")
    }

    private suspend fun <T> outcome(action: String, leaving: () -> Instant?, write: suspend () -> T): Result<T> {
        val result = runCatching { write() }
        val text = result.fold({ "$it" }, { "${it::class.simpleName}: ${it.message}, cause ${it.cause?.let { c -> c::class.simpleName }}" })
        announce(action, leaving(), text.lineSequence().first())
        say("$action left at ${leaving()?.atZone(ZoneId.systemDefault())?.toLocalTime()}: $text")
        return result
    }

    private fun reboots(mode: RebootMode, expectReset: Boolean?) = runBlocking<Unit> {
        val (talos, endpoints) = client(port)
        talos.use {
            settled(talos)
            val before = bootId()
            val resets = resets()
            var left: Instant? = null
            val accepted = outcome("reboot $mode", { left }) {
                guarded(talos, endpoints) { left = Instant.now() }.reboot(mode)
            }.getOrThrow()
            assertTrue(accepted.actorId.isNotEmpty())
            backAs(talos, before)
            say("QEMU saw ${resets() - resets} resets")
            if (expectReset != null) assertEquals(expectReset, resets() > resets, "through the firmware")
        }
    }

    @Test
    fun aRebootIsAcceptedAndAnotherKernelRuns() = reboots(RebootMode.DEFAULT, expectReset = null)

    @Test
    fun bPowerCycleGoesThroughTheFirmware() = reboots(RebootMode.POWERCYCLE, expectReset = true)

    /** The one disk `talos_vm.py` gives the machine. A node in docker has none, so LiveTalosTest never sees one decoded. */
    @Test
    fun aaTheDiskIsTheOneTheMachineWasGiven() = runBlocking<Unit> {
        client(port).first.use { talos ->
            settled(talos)
            val disk = talos.disks(VmWriteGuard.NODE).single { it.transport == "virtio" }
            say("disk $disk")
            assertEquals("vda", disk.id)
            assertEquals("/dev/vda", disk.devPath)
            assertEquals(12L * 1024 * 1024 * 1024, disk.sizeBytes)
            assertEquals(listOf(false, false), listOf(disk.readOnly, disk.cdrom))
        }
    }

    /**
     * Talos accepts a second reboot right after the first: it cancels the first sequence and starts the second, so the
     * machine reboots once. (A guard that cannot read etcd any more would refuse the second; right after the first it can.)
     */
    @Test
    fun cSecondRebootWhileTheFirstRuns() = runBlocking<Unit> {
        val (talos, endpoints) = client(port)
        talos.use {
            settled(talos)
            val before = bootId()
            for (n in 1..2) {
                var left: Instant? = null
                val result = outcome("reboot $n of 2", { left }) { guarded(talos, endpoints) { left = Instant.now() }.reboot() }
                result.getOrThrow()
            }
            backAs(talos, before)
            val after = bootId()
            settled(talos)
            assertEquals(after, bootId(), "one reboot for both")
        }
    }

    private fun cut(relay: Relay, before: suspend (TalosClient) -> Unit = {}, write: suspend (TalosClient, List<String>) -> Unit) =
        runBlocking<Unit> {
            relay.use {
                val (talos, endpoints) = client(relay.port)
                val (direct, _) = client(port)
                direct.use {
                    settled(direct)
                    talos.use {
                        before(talos)
                        write(talos, endpoints)
                    }
                }
            }
        }

    /** The machine got the request, and its answer is lost with the connection: the outcome is unknown, never "not sent". */
    @Test
    fun dCutAfterTheRequestAndBeforeTheAnswer() {
        val relay = Relay(port)
        cut(relay) { talos, endpoints ->
            val before = bootId()
            var left: Instant? = null
            val result = coroutineCut(relay) {
                outcome("reboot, answer cut", { left }) {
                    guarded(talos, endpoints) {
                        left = Instant.now()
                        relay.holdAnswers = true
                    }.reboot()
                }
            }
            assertIs<TalosException.UnknownOutcome>(result.exceptionOrNull())
            val (direct, _) = client(port)
            direct.use { backAs(direct, before) }
        }
    }

    /** The answer came, and the connection goes right after it. */
    @Test
    fun eCutAfterTheAnswer() {
        val relay = Relay(port)
        cut(relay) { talos, endpoints ->
            val before = bootId()
            var left: Instant? = null
            val result = outcome("reboot, cut after the answer", { left }) { guarded(talos, endpoints) { left = Instant.now() }.reboot() }
            relay.cut()
            say("cut")
            assertIs<WriteAccepted>(result.getOrThrow())
            backAs(talos, before)
        }
    }

    /** The request left this computer and never arrived: the library cannot know, and the machine stays up. */
    @Test
    fun fCutBeforeTheRequestArrives() {
        val relay = Relay(port)
        cut(relay) { talos, endpoints ->
            val before = bootId()
            var left: Instant? = null
            val result = coroutineCut(relay) {
                outcome("reboot, request lost", { left }) {
                    guarded(talos, endpoints) {
                        left = Instant.now()
                        relay.dropRequests = true
                    }.reboot()
                }
            }
            assertIs<TalosException.UnknownOutcome>(result.exceptionOrNull())
            delay(20.seconds)
            assertEquals(before, bootId(), "no reboot: the same kernel runs")
            say("the same kernel runs after 20 s")
        }
    }

    /** Runs [write] and cuts the relay one second after the first bytes it held back or dropped. */
    private suspend fun <T> coroutineCut(relay: Relay, write: suspend () -> T): T = kotlinx.coroutines.coroutineScope {
        val result = async(Dispatchers.IO) { write() }
        while (relay.firstHeld == null && !result.isCompleted) delay(5.milliseconds)
        val (last, kept) = listOf(relay.lastRequest, relay.firstHeld).map { it?.atZone(ZoneId.systemDefault())?.toLocalTime() }
        say("relay: last bytes to the machine at $last, first bytes kept back at $kept")
        delay(1.seconds)
        relay.cut()
        say("cut")
        result.await()
    }

    /** Last: the machine is off after it, and `talos_vm.py start` powers it on again. */
    @Test
    fun zShutdownPowersTheMachineOff() = runBlocking<Unit> {
        val (talos, endpoints) = client(port)
        talos.use {
            settled(talos)
            val run = VmRun.parse(directory.resolve("run.properties").readText())
            var left: Instant? = null
            outcome("shutdown", { left }) { guarded(talos, endpoints) { left = Instant.now() }.shutdown() }.getOrThrow()
            val started = TimeSource.Monotonic.markNow()
            watch(talos, 6.minutes) { VmWriteGuard.processRefusals(run, VmFacts.command(run.pid)).isNotEmpty() }
            say("QEMU ended ${started.elapsedNow()} after the answer")
            // A write to a machine that is off is refused by the guard, so nothing can reach what may answer there next.
            assertIs<VmRefused>(runCatching { guarded(talos, endpoints).reboot() }.exceptionOrNull())
        }
    }

    /** Copies bytes between this computer's loopback and the machine's port, and stops where it is told to. */
    private class Relay(private val target: Int) : AutoCloseable {
        private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        private val sockets = java.util.concurrent.CopyOnWriteArrayList<Socket>()
        val port: Int get() = server.localPort

        @Volatile var holdAnswers = false

        @Volatile var dropRequests = false

        /** When the first bytes were kept back, of an answer or of a request. */
        @Volatile var firstHeld: Instant? = null

        /** When bytes last went on to the machine: the request, or what came before it when the request is dropped. */
        @Volatile var lastRequest: Instant? = null

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val near = runCatching { server.accept() }.getOrNull() ?: break
                    val far = runCatching { Socket("127.0.0.1", target) }.getOrNull()
                    if (far == null) {
                        near.close()
                        continue
                    }
                    sockets += listOf(near, far)
                    copy(near.getInputStream(), far.getOutputStream(), { dropRequests }, near, far) { lastRequest = Instant.now() }
                    copy(far.getInputStream(), near.getOutputStream(), { holdAnswers }, near, far) {}
                }
            }
        }

        private fun copy(from: InputStream, to: OutputStream, held: () -> Boolean, near: Socket, far: Socket, passed: () -> Unit) =
            thread(isDaemon = true) {
                val buffer = ByteArray(1 shl 16)
                runCatching {
                    while (true) {
                        val n = from.read(buffer)
                        if (n < 0) break
                        if (held()) {
                            if (firstHeld == null) firstHeld = Instant.now()
                        } else {
                            to.write(buffer, 0, n)
                            to.flush()
                            passed()
                        }
                    }
                }
                near.close()
                far.close()
            }

        /** Cuts every connection. New ones go through again. */
        fun cut() {
            sockets.forEach { it.close() }
            sockets.clear()
            holdAnswers = false
            dropRequests = false
        }

        override fun close() {
            server.close()
            cut()
        }
    }
}
