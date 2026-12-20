package io.github.johnnycube.taloskmp.client

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Which hosts [TalosEndpoint] takes, held to OkHttp, which dials them: what it takes OkHttp reads as that host, and of the
 * IPv6 addresses it refuses none that OkHttp takes. OkHttp hands a name of numbers to the platform's resolver: those that
 * Java reads as an address, [TalosEndpoint] refuses or Java reads them as written.
 */
class HostSyntaxTest {
    private fun taken(host: String): Boolean = runCatching { TalosEndpoint(host) }.isSuccess

    /** The host OkHttp reads, or null where it refuses; its parser runs over its buffer at seven groups, `::` and one more. */
    private fun inOkHttp(host: String): String? = try {
        "https://${if (':' in host) "[$host]" else host}:50000/".toHttpUrlOrNull()?.host
    } catch (_: IndexOutOfBoundsException) {
        null
    }

    @Test
    fun `an IPv6 address is one for OkHttp too, and the other way round`() {
        val random = Random(SEED)
        val pieces = listOf(":", ":", ":", "::", "0", "1", "ab", "ffff", "12345", "10.0.0.1", "10.0.0.256", "01.2.3.4", "1.2.3", ".")
        var both = 0
        repeat(ROUNDS) {
            val host = when (it % 2) {
                0 -> List(random.nextInt(2, 18)) { pieces.random(random) }.joinToString("")
                else -> List(random.nextInt(2, 10)) { listOf("0", "1", "ab", "ffff", "", "1.2.3.4").random(random) }.joinToString(":")
            }
            if (':' !in host) return@repeat
            assertEquals(inOkHttp(host) != null, taken(host), host)
            if (taken(host)) both++
        }
        assertTrue(both > ROUNDS / 100, "only $both addresses among the texts")
    }

    @Test
    fun `a name is the same one in OkHttp, but for its case`() {
        val random = Random(SEED)
        val pieces = listOf(".", ".", "a", "B", "-", "_", "0", "9", "0x7f", "10", "x".repeat(62), "y".repeat(63))
        var names = 0
        repeat(ROUNDS) {
            val host = List(random.nextInt(1, 9)) { pieces.random(random) }.joinToString("")
            if (!taken(host)) return@repeat
            assertEquals(host.lowercase(), inOkHttp(host), host)
            names++
        }
        assertTrue(names > ROUNDS / 100, "only $names names among the texts")
    }

    @Test
    fun `a name of numbers never reaches Java's resolver as another address`() {
        // Literals all of them: Java answers without a lookup.
        for (host in listOf("10.0.0", "10.1", "127.1", "2130706433", "010.0.0.1", "10.0.0.01", "0177.0.0.1", "256")) {
            assertTrue(InetAddress.getByName(inOkHttp(host)).hostAddress != host, host)
            assertTrue(!taken(host), host)
        }
        for (host in listOf("10.0.0.1", "0.0.0.0", "255.255.255.255")) {
            assertEquals(host, InetAddress.getByName(inOkHttp(host)).hostAddress)
            assertTrue(taken(host), host)
        }
    }

    private companion object {
        const val SEED = 20261220
        const val ROUNDS = 20_000
    }
}
