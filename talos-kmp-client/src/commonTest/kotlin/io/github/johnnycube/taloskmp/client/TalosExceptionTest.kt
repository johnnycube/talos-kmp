package io.github.johnnycube.taloskmp.client

import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class TalosExceptionTest {
    @Test
    fun notSentNamesTheReasonAndTheAttemptOnly() {
        val refused = TalosException.NotSent(NotSentReason.REFUSED, 2)
        assertEquals("Not sent (refused, attempt 2)", refused.message)
        assertEquals(NotSentReason.REFUSED, refused.reason)
        assertEquals(2, refused.attempt)
        assertNull(refused.cause)
    }

    @Test
    fun notSentKeepsWhatTheCheckThrew() {
        val thrown = IllegalStateException("the ticket of reboot n1 was spent")
        val failed = TalosException.NotSent(NotSentReason.CHECK_FAILED, 1, thrown)
        assertEquals("Not sent (check_failed, attempt 1)", failed.message)
        assertSame(thrown, failed.cause)
    }

    @Test
    fun notSentCountsAttemptsFromOne() {
        assertFailsWith<IllegalArgumentException> { TalosException.NotSent(NotSentReason.REFUSED, 0) }
    }

    @Test
    fun notSentIsNoCancellation() {
        assertFailsWith<IllegalArgumentException> {
            TalosException.NotSent(NotSentReason.CHECK_FAILED, 1, CancellationException("gone"))
        }
    }
}
