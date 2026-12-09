package io.github.johnnycube.taloskmp.writes

import io.github.johnnycube.taloskmp.client.RebootMode
import io.github.johnnycube.taloskmp.client.WriteAccepted
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

@OptIn(TalosWriteApi::class)
class TalosWriterTest {
    /** Records the arguments each write gets, so the defaults of the interface can be seen. */
    private class Recorder : TalosWriter {
        val calls = mutableListOf<String>()

        override suspend fun reboot(node: String, mode: RebootMode): WriteAccepted {
            calls += "reboot $node $mode"
            return WriteAccepted("", "")
        }

        override suspend fun shutdown(node: String, force: Boolean): WriteAccepted {
            calls += "shutdown $node force=$force"
            return WriteAccepted("", "")
        }

        override suspend fun upgrade(
            node: String,
            image: String,
            stage: Boolean,
            force: Boolean,
            rebootMode: RebootMode,
            timeout: Duration,
        ): WriteAccepted {
            calls += "upgrade $node $image stage=$stage force=$force $rebootMode $timeout"
            return WriteAccepted("", "Upgrade request received")
        }
    }

    @Test
    fun theDefaultsAreTheGentleOnes() = runTest {
        val writer = Recorder()
        writer.reboot("n1")
        writer.shutdown("n1")
        writer.upgrade("n1", "installer:v1")
        assertEquals(
            listOf("reboot n1 DEFAULT", "shutdown n1 force=false", "upgrade n1 installer:v1 stage=false force=false DEFAULT 5m"),
            writer.calls,
        )
    }

    @Test
    fun anUpgradeWaitsFiveMinutesUnlessToldOtherwise() {
        assertEquals(5.minutes, TalosWriter.DEFAULT_UPGRADE_TIMEOUT)
    }
}
