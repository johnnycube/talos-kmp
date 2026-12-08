package io.github.johnnycube.taloskmp.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class LiveWriteGuardTest {
    private fun version(tag: String, platform: String) = TalosVersion(tag, "sha", "linux", "amd64", platform)

    @Test
    fun `writes go only to a cluster whose every node is in docker and on Talos 1_12 or newer`() {
        assertEquals(
            null,
            LiveWriteGuard.refusal(
                mapOf(
                    "10.5.0.2" to version("v1.12.12", "container"),
                    "10.5.0.3" to version("v1.14.7", "container"),
                ),
            ),
        )
        assertEquals(null, LiveWriteGuard.refusal(mapOf("10.5.0.2" to version("v2.0.0", "container"))))
    }

    @Test
    fun `one node outside docker stops every write whatever the role`() {
        val refusal = LiveWriteGuard.refusal(
            mapOf("10.5.0.2" to version("v1.14.7", "container"), "10.5.0.3" to version("v1.14.7", "metal")),
        )
        assertNotNull(refusal)
        assertEquals(true, "10.5.0.3: metal" in refusal, refusal)
        assertNotNull(LiveWriteGuard.refusal(mapOf("10.5.0.2" to version("v1.14.7", ""))))
    }

    @Test
    fun `a node older than Talos 1_12 or with a tag that cannot be read stops every write`() {
        for (tag in listOf("v1.11.6", "v1.6.0", "v0.14.0", "1.14.7", "", "vX.Y.Z")) {
            assertNotNull(LiveWriteGuard.refusal(mapOf("10.5.0.2" to version(tag, "container"))), tag)
        }
    }

    @Test
    fun `no node at all stops every write`() {
        assertNotNull(LiveWriteGuard.refusal(emptyMap()))
    }
}
