package io.github.johnnycube.taloskmp.client

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class TalosClientConfigTest {
    @Test
    fun everySettingHasItsDefault() {
        val config = TalosClientConfig()
        assertEquals(15.seconds, config.callTimeout)
        assertEquals(5.seconds, config.connectTimeout)
        assertEquals(64, config.maxLogStreams)
    }

    @Test
    fun aSettingIsKeptFromTheSmallestToTheLargest() {
        val config = TalosClientConfig()
        for (timeout in listOf(1.milliseconds, 1.days)) {
            config.callTimeout = timeout
            config.connectTimeout = timeout
            assertEquals(listOf(timeout, timeout), listOf(config.callTimeout, config.connectTimeout))
        }
        config.maxLogStreams = 1
        assertEquals(1, config.maxLogStreams)
    }

    @Test
    fun aValueOutOfItsRangeIsRefusedWhereItIsSetAndChangesNothing() {
        val config = TalosClientConfig()
        for (timeout in listOf(Duration.ZERO, (-1).seconds, 999.microseconds, 1.days + 1.milliseconds, Duration.INFINITE)) {
            val call = assertFailsWith<IllegalArgumentException> { config.callTimeout = timeout }
            assertEquals("callTimeout must be from a millisecond to a day", call.message)
            val connect = assertFailsWith<IllegalArgumentException> { config.connectTimeout = timeout }
            assertEquals("connectTimeout must be from a millisecond to a day", connect.message)
        }
        assertFailsWith<IllegalArgumentException> { config.maxLogStreams = 0 }
        everySettingHasItsDefaultIn(config)
    }

    private fun everySettingHasItsDefaultIn(config: TalosClientConfig) {
        assertEquals(listOf<Any>(15.seconds, 5.seconds, 64), listOf(config.callTimeout, config.connectTimeout, config.maxLogStreams))
    }
}
