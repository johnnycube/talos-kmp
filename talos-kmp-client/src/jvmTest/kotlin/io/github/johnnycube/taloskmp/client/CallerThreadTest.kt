package io.github.johnnycube.taloskmp.client

import com.sun.management.ThreadMXBean
import dev.talos.api.machine.LogsContainer
import dev.talos.api.machine.LogsContainersResponse
import dev.talos.api.resource.definitions.block.DiskSpec
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.lang.management.ManagementFactory
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A caller with one thread, as a UI has one, gets a large answer without doing the work on it. What a thread allocates
 * says whether it decoded or sorted the answer, and does not depend on how fast the machine is.
 */
class CallerThreadTest {
    private val pki = TestPki()
    private val apid = FakeApid(pki)
    private val ui = Executors.newSingleThreadExecutor()
    private val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean

    private fun client(): TalosClient {
        val (keys, certificate) = pki.client()
        val identity = TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
        return TalosClients.create(listOf(apid.endpoint), TestPki.pem(pki.ca), identity) { callTimeout = 20.seconds }
    }

    @AfterTest
    fun stop() {
        ui.shutdown()
        apid.close()
    }

    /** The bytes the caller's one thread allocates during the second [call]; the first loads the classes. */
    private fun allocatedByCaller(call: suspend () -> Unit): Long = runBlocking {
        withContext(ui.asCoroutineDispatcher()) {
            call()
            val thread = Thread.currentThread().id
            val before = threads.getThreadAllocatedBytes(thread)
            call()
            assertEquals(thread, Thread.currentThread().id, "resumes on the caller's dispatcher")
            threads.getThreadAllocatedBytes(thread) - before
        }
    }

    @Test
    fun `a list is decoded off the thread that asked for it`() {
        val model = "m".repeat(100_000)
        val disks = List(DISKS) { FakeCosiState.resource("runtime", "Disks.block.talos.dev", "sd$it", DiskSpec(model = model)) }
        apid.cosi(FakeCosiState(disks))
        client().use { talos ->
            val allocated = allocatedByCaller { assertEquals(DISKS, talos.disks().size) }
            val decoded = DISKS * 100_000L
            assertTrue(allocated < decoded / 4, "the caller's thread allocated $allocated bytes for $decoded bytes of models")
        }
    }

    @Test
    fun `a single answer is sorted off the thread that asked for it`() {
        val ids = List(IDS) { "${(it * 7919L) % IDS}" }
        apid.answer("/machine.MachineService/LogsContainers", LogsContainersResponse(listOf(LogsContainer(ids = ids))))
        client().use { talos ->
            val allocated = allocatedByCaller { assertEquals(IDS, talos.logIds().size) }
            // A sort copies the references, four bytes each at least, twice.
            assertTrue(allocated < IDS * 4L, "the caller's thread allocated $allocated bytes")
        }
    }

    private companion object {
        const val DISKS = 150
        const val IDS = 100_000
    }
}
