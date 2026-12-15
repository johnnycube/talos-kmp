package io.github.johnnycube.taloskmp.client

import io.github.johnnycube.taloskmp.writes.RebootMode
import io.github.johnnycube.taloskmp.writes.TalosWriter
import io.github.johnnycube.taloskmp.writes.WriteAccepted
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration

/** The writer's default upgrade timeout is a literal in talos-kmp-writes, which cannot see the client's constant. */
class UpgradeTimeoutTest {
    @Test
    fun theWriterWaitsAsLongAsTheClientUnlessToldOtherwise() = runTest {
        var asked: Duration? = null
        val writer = object : TalosWriter {
            override suspend fun reboot(node: String, mode: RebootMode): WriteAccepted = error("not called")

            override suspend fun shutdown(node: String, force: Boolean): WriteAccepted = error("not called")

            override suspend fun upgrade(
                node: String,
                image: String,
                stage: Boolean,
                force: Boolean,
                rebootMode: RebootMode,
                timeout: Duration,
            ): WriteAccepted {
                asked = timeout
                return WriteAccepted("", "")
            }
        }
        writer.upgrade("n1", "installer:v1")
        assertEquals(GrpcTalosClient.DEFAULT_UPGRADE_TIMEOUT, asked)
    }
}
