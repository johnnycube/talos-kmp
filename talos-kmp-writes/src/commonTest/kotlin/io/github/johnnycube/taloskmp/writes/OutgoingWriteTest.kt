package io.github.johnnycube.taloskmp.writes

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OutgoingWriteTest {
    private companion object {
        val TRUST = ConnectionTrust(TrustKind.CUSTOM_CA, listOf("ab".repeat(32)))
    }

    private fun write(
        action: WriteAction,
        rebootMode: RebootMode? = null,
        force: Boolean = false,
        node: String = "10.5.0.2",
        endpoint: String = "10.5.0.2:50000",
        attempt: Int = 1,
    ) = OutgoingWrite(action, node, endpoint, TRUST, rebootMode, force, attempt)

    @Test
    fun eachWriteHasTheFieldsOfItsRequest() {
        write(WriteAction.REBOOT, rebootMode = RebootMode.DEFAULT)
        write(WriteAction.REBOOT, rebootMode = RebootMode.POWERCYCLE)
        write(WriteAction.SHUTDOWN)
        write(WriteAction.SHUTDOWN, force = true)
    }

    @Test
    fun aCombinationNoRequestHasIsRefused() {
        val wrong = listOf(
            { write(WriteAction.REBOOT) },
            { write(WriteAction.REBOOT, rebootMode = RebootMode.DEFAULT, force = true) },
            { write(WriteAction.SHUTDOWN, rebootMode = RebootMode.DEFAULT) },
            { write(WriteAction.SHUTDOWN, node = "") },
            { write(WriteAction.SHUTDOWN, endpoint = "") },
            { write(WriteAction.SHUTDOWN, attempt = 0) },
        )
        wrong.forEachIndexed { index, build -> assertFailsWith<IllegalArgumentException>("case $index") { build() } }
    }

    @Test
    fun itShowsWhatLeavesAndWhere() {
        val reboot = write(
            WriteAction.REBOOT,
            rebootMode = RebootMode.DEFAULT,
            endpoint = "[fd00::2]:50000",
            attempt = 2,
        )
        assertEquals(
            "OutgoingWrite(REBOOT of 10.5.0.2 at [fd00::2]:50000, CUSTOM_CA, rebootMode=DEFAULT, attempt 2)",
            reboot.toString(),
        )
        assertEquals(
            "OutgoingWrite(SHUTDOWN of 10.5.0.2 at 10.5.0.2:50000, CUSTOM_CA, force, attempt 1)",
            write(WriteAction.SHUTDOWN, force = true).toString(),
        )
    }

    @Test
    fun theEndpointHostIsLowercase() {
        assertEquals("node-1.lan:50000", write(WriteAction.SHUTDOWN, endpoint = "Node-1.LAN:50000").endpoint)
        assertEquals("[fd00::abcd]:50000", write(WriteAction.SHUTDOWN, endpoint = "[FD00::ABCD]:50000").endpoint)
        assertEquals("N1", write(WriteAction.SHUTDOWN, node = "N1").node, "the node is metadata, sent as given")
    }

    @Test
    fun twoThatSendTheSameAreEqual() {
        fun base() = write(WriteAction.REBOOT, rebootMode = RebootMode.DEFAULT)
        assertEquals(base(), base())
        assertEquals(base().hashCode(), base().hashCode())
        assertEquals(write(WriteAction.SHUTDOWN, endpoint = "A.LAN:1"), write(WriteAction.SHUTDOWN, endpoint = "a.lan:1"))
        val unknown = ConnectionTrust(TrustKind.UNKNOWN)
        val others = listOf(
            write(WriteAction.REBOOT, rebootMode = RebootMode.POWERCYCLE),
            write(WriteAction.REBOOT, rebootMode = RebootMode.DEFAULT, node = "10.5.0.3"),
            write(WriteAction.REBOOT, rebootMode = RebootMode.DEFAULT, endpoint = "10.5.0.3:50000"),
            write(WriteAction.REBOOT, rebootMode = RebootMode.DEFAULT, attempt = 2),
            OutgoingWrite(WriteAction.REBOOT, "10.5.0.2", "10.5.0.2:50000", unknown, RebootMode.DEFAULT, false, 1),
            write(WriteAction.SHUTDOWN),
            write(WriteAction.SHUTDOWN, force = true),
        )
        val all = others + base()
        assertEquals(all.size, all.toSet().size, "each property counts")
        assertEquals(all.size, all.map { it.hashCode() }.toSet().size, "in the hash too")
    }

    @Test
    fun alwaysAllowsEveryWrite() {
        val writes = listOf(
            write(WriteAction.REBOOT, rebootMode = RebootMode.POWERCYCLE),
            write(WriteAction.SHUTDOWN, force = true, attempt = 3),
        )
        assertTrue(writes.all(SendCheck.Always::allows))
    }

    @Test
    fun aCheckSeesTheAttemptItIsAskedAbout() {
        val seen = mutableListOf<OutgoingWrite>()
        val onlyTheFirstEndpoint = SendCheck {
            seen += it
            it.endpoint == "10.5.0.2:50000"
        }
        val first = write(WriteAction.SHUTDOWN)
        val second = write(WriteAction.SHUTDOWN, endpoint = "10.5.0.3:50000", attempt = 2)
        assertTrue(onlyTheFirstEndpoint.allows(first))
        assertTrue(!onlyTheFirstEndpoint.allows(second))
        assertEquals(listOf(first, second), seen)
    }
}
