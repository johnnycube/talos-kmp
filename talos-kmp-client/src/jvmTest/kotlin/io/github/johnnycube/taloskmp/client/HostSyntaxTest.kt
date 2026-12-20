package io.github.johnnycube.taloskmp.client

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.IDN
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
        val pieces = listOf(".", ".", "a", "B", "-", "_", "0", "9", "0x7f", "10", "x".repeat(62), "y".repeat(63), "xn--", "xn--bcher-kva")
        var names = 0
        repeat(ROUNDS) {
            val host = List(random.nextInt(1, 9)) { pieces.random(random) }.joinToString("")
            if (!taken(host)) return@repeat
            assertEquals(host.lowercase(), inOkHttp(host), host)
            names++
        }
        assertTrue(names > ROUNDS / 100, "only $names names among the texts")
    }

    /** Refused is exactly what OkHttp refuses or dials under another name: for `xn--` labels the rule is the same, both ways. */
    @Test
    fun `an xn label is taken when OkHttp dials it as written, and only then`() {
        val random = Random(SEED)
        val digits = ('a'..'z') + ('0'..'9')
        var same = 0
        fun compare(label: String) {
            val host = "$label.example"
            val asWritten = label.length <= 63 && inOkHttp(host) == host.lowercase()
            assertEquals(asWritten, taken(host), host)
            if (asWritten) same++
        }
        repeat(10 * ROUNDS) {
            // What somebody types, or a small change of it.
            val prefix = listOf("xn--", "XN--").random(random)
            compare(prefix + List(random.nextInt(0, 12)) { (digits + '-' + '-').random(random) }.joinToString(""))
            val real = REAL.random(random)
            val at = random.nextInt(4, real.length)
            compare(real.replaceRange(at, at + 1, (digits + '-' + '_' + 'Z').random(random).toString()))
            // A label of real characters, encoded by the JDK.
            val text = List(random.nextInt(1, 10)) { CHARACTERS.random(random).random(random) }.joinToString("") { Character.toString(it) }
            runCatching { IDN.toASCII(text, IDN.ALLOW_UNASSIGNED) }.getOrNull()?.takeIf { it.startsWith("xn--") }?.let(::compare)
        }
        assertTrue(same > ROUNDS, "only $same labels are dialled as written")
        for (label in REAL) assertTrue(taken("$label.example"), label)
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

        /** bücher, the top-level domains of Russia and China, Arabic, Chinese, Japanese, Thai, Hindi, an emoji, one of plane 1 with ASCII. */
        val REAL = listOf(
            "xn--bcher-kva", "xn--p1ai", "xn--fiqs8s", "xn--mgbaam7a8h", "xn--0zwm56d", "xn--wgv71a119e", "xn--o3cw4h", "xn--h2brj9c",
            "xn--ls8h", "xn--maana-pta", "XN--BCHER-KVA", "xn--a-zo6s",
        )
        val CHARACTERS = listOf(
            'a'.code..'z'.code, '0'.code..'9'.code, 0xe0..0xff, 0x300..0x36f, 0x430..0x44f, 0x5d0..0x5ea,
            0x621..0x652, 0x915..0x94d, 0xe01..0xe3a, 0x3041..0x3096, 0x4e00..0x9fa5, 0xac00..0xd7a3, 0x1f300..0x1f64f, 0x20000..0x2a6d6,
        )
    }
}
