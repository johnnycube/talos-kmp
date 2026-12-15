package io.github.johnnycube.taloskmp.writes

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(TalosWriteApi::class, TalosWriterImplementation::class)
class TalosWriterTest {
    /** Records the arguments each write gets, so the defaults of the interface can be seen. */
    private class Recorder : TalosWriter {
        val calls = mutableListOf<String>()

        override suspend fun reboot(node: String, mode: RebootMode): WriteAccepted {
            calls += "reboot $node $mode"
            return WriteAccepted("")
        }

        override suspend fun shutdown(node: String, force: Boolean): WriteAccepted {
            calls += "shutdown $node force=$force"
            return WriteAccepted("")
        }
    }

    @Test
    fun theDefaultsAreTheGentleOnes() = runTest {
        val writer = Recorder()
        writer.reboot("n1")
        writer.shutdown("n1")
        assertEquals(
            listOf("reboot n1 DEFAULT", "shutdown n1 force=false"),
            writer.calls,
        )
    }
}
