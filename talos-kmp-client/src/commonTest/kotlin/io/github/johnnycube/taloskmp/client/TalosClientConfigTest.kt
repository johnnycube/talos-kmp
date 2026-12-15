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

    @Test
    fun aConnectTimeoutThatIsNotSetFollowsTheCallTimeout() {
        val config = TalosClientConfig()
        for ((call, connect) in listOf(
            1.days to 5.seconds,
            15.seconds to 5.seconds,
            14_999.milliseconds to 14_999.milliseconds / 3,
            9.seconds to 3.seconds,
            300.milliseconds to 100.milliseconds,
            // The transport counts whole milliseconds: never less than one.
            2.milliseconds to 1.milliseconds,
            1.milliseconds to 1.milliseconds,
        )) {
            config.callTimeout = call
            assertEquals(connect, config.complete().connectTimeout, "$call")
        }
    }

    @Test
    fun aConnectTimeoutThatIsSetStaysAsItIs() {
        val config = TalosClientConfig()
        config.connectTimeout = 8.seconds
        assertEquals(8.seconds, config.complete().connectTimeout)
        config.callTimeout = 60.seconds
        assertEquals(8.seconds, config.complete().connectTimeout)
    }

    @Test
    fun aConnectTimeoutNotBelowTheCallTimeoutIsRefusedInEitherOrderOfTheLines() {
        val orders = listOf<TalosClientConfig.(Duration, Duration) -> Unit>(
            { call, connect ->
                callTimeout = call
                connectTimeout = connect
            },
            { call, connect ->
                connectTimeout = connect
                callTimeout = call
            },
        )
        for (order in orders) {
            for ((call, connect) in listOf(4.seconds to 4.seconds, 4.seconds to 4001.milliseconds, 20.seconds to 1.days)) {
                val config = TalosClientConfig().apply { order(call, connect) }
                val error = assertFailsWith<IllegalArgumentException> { config.complete() }
                assertEquals("connectTimeout ($connect) must be below callTimeout ($call)", error.message)
            }
            for ((call, connect) in listOf(4.seconds to 3999.milliseconds, 30.seconds to 20.seconds)) {
                val config = TalosClientConfig().apply { order(call, connect) }.complete()
                assertEquals(listOf(call, connect), listOf(config.callTimeout, config.connectTimeout))
            }
        }
    }

    @Test
    fun onlyTheConnectTimeoutSetIsHeldToTheDefaultCallTimeout() {
        assertEquals(14.seconds, TalosClientConfig().apply { connectTimeout = 14.seconds }.complete().connectTimeout)
        val error = assertFailsWith<IllegalArgumentException> { TalosClientConfig().apply { connectTimeout = 15.seconds }.complete() }
        assertEquals("connectTimeout (15s) must be below callTimeout (15s)", error.message)
    }

    private fun everySettingHasItsDefaultIn(config: TalosClientConfig) {
        assertEquals(listOf<Any>(15.seconds, 5.seconds, 64), listOf(config.callTimeout, config.connectTimeout, config.maxLogStreams))
    }
}
