package io.github.johnnycube.taloskmp.client

import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class TalosExceptionTest {
    @Test
    fun notSentSaysWhyAndKeepsWhatTheCheckThrew() {
        val refused = TalosException.NotSent("the check refused the reboot of n1 at 10.5.0.2:50000")
        assertEquals("the check refused the reboot of n1 at 10.5.0.2:50000", refused.message)
        assertNull(refused.cause)
        val thrown = IllegalStateException("the ticket was spent")
        assertSame(thrown, TalosException.NotSent("the check threw", thrown).cause)
    }

    @Test
    fun notSentIsNoCancellation() {
        assertFailsWith<IllegalArgumentException> { TalosException.NotSent("cancelled", CancellationException("gone")) }
    }
}
