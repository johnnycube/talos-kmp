package io.github.johnnycube.taloskmp.client

import okio.ByteString.Companion.toByteString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TalosEndpointTest {
    @Test
    fun parsesTheFormsOfATalosconfig() {
        assertEquals(TalosEndpoint("192.0.2.101", 50000), TalosEndpoint.parse("192.0.2.101"))
        assertEquals(TalosEndpoint("talos.example", 50001), TalosEndpoint.parse("talos.example:50001"))
        assertEquals(TalosEndpoint("fd00::1", 50000), TalosEndpoint.parse("[fd00::1]"))
        assertEquals(TalosEndpoint("fd00::1", 443), TalosEndpoint.parse("[fd00::1]:443"))
        assertEquals(TalosEndpoint("fd00::1", 50000), TalosEndpoint.parse("fd00::1"))
        assertEquals(TalosEndpoint("h", 443), TalosEndpoint.parse("https://h/"))
        assertEquals("https://[fd00::1]:50000/", TalosEndpoint("fd00::1").baseUrl)
    }

    @Test
    fun keepsWhetherTheTextWasAUrl() {
        val url = TalosEndpoint.parse("https://talos.example")
        assertTrue(url.writtenAsUrl)
        assertTrue(TalosEndpoint.parse("https://[fd00::1]:443/").writtenAsUrl)
        assertEquals(TalosEndpoint("fd00::1", 443), TalosEndpoint.parse("https://[fd00::1]:443/"))
        assertTrue(TalosEndpoint.parse("  https://h:50001  ").writtenAsUrl)
        for (plain in listOf("talos.example", "talos.example:50001", "[fd00::1]", "fd00::1", "h/")) {
            assertFalse(TalosEndpoint.parse(plain).writtenAsUrl, plain)
        }
        assertFalse(TalosEndpoint("talos.example").writtenAsUrl)
    }

    @Test
    fun aUrlWithoutAPortIsDialledAt443AsTalosctlDoesIt() {
        val url = TalosEndpoint.parse("https://talos.example")
        assertEquals(443, url.port)
        // toString is the address dialled.
        assertEquals("talos.example:443", url.toString())
        assertEquals("https://talos.example:443/", url.baseUrl)
        // Equal to every endpoint that dials the same address, whichever way it was written.
        assertEquals(TalosEndpoint("talos.example", 443), url)
        assertEquals(TalosEndpoint("talos.example", 443).hashCode(), url.hashCode())
        assertEquals(TalosEndpoint.parse("talos.example:443"), url)
        assertNotEquals(TalosEndpoint.parse("talos.example"), url)
        assertEquals(TalosEndpoint("fd00::1", 443), TalosEndpoint.parse("https://[fd00::1]"))
        assertEquals("[fd00::1]:443", TalosEndpoint.parse("https://[fd00::1]/").toString())
        assertEquals(TalosEndpoint("fd00::1", 443), TalosEndpoint.parse("https://fd00::1"))
        assertEquals(TalosEndpoint("10.0.0.1", 443), TalosEndpoint.parse(" https://10.0.0.1/ "))
        // A port in the URL is the port dialled.
        assertEquals(TalosEndpoint("talos.example", 50000), TalosEndpoint.parse("https://talos.example:50000"))
        assertEquals(TalosEndpoint("talos.example", 8443), TalosEndpoint.parse("https://talos.example:8443/"))
        // Without the scheme nothing changes: 50000 unless given.
        assertEquals(50000, TalosEndpoint.parse("talos.example").port)
        assertEquals(50000, TalosEndpoint.parse("[fd00::1]").port)
        assertEquals(50000, TalosEndpoint.parse("fd00::1").port)
        assertEquals(50001, TalosEndpoint.parse("talos.example:50001").port)
    }

    @Test
    fun refusesWhatIsNoEndpoint() {
        for (bad in listOf("", "h:x", "h:0", "h:70000", "[fd00::1", "a b", "h/x", "user@h", "https://", "https://h:x", "https://h/x")) {
            assertFailsWith<IllegalArgumentException>(bad) { TalosEndpoint.parse(bad) }
        }
    }

    @Test
    fun aPortIsDigitsAfterAColon() {
        val refused = listOf(
            "[::1]443", "[::1]x", "[::1]]", "[::1]:", "[::1]::443", "[::1]:+443", "[::1]:-1",
            "h:", "h:+443", "h:-443", "h: 443", "h:\uff14\uff14\uff13", "h:\u0664\u0664\u0663", "h:99999999999",
        )
        for (bad in refused) {
            assertFailsWith<IllegalArgumentException>(bad) { TalosEndpoint.parse(bad) }
            assertFailsWith<IllegalArgumentException>(bad) { TalosEndpoint.parse("https://$bad") }
        }
        assertEquals(443, TalosEndpoint.parse("h:0443").port)
    }

    @Test
    fun aHostHasOnlyTheCharactersOfANameOrAnAddress() {
        // OkHttp ends a host at a backslash, decodes a percent escape and maps letters of other scripts: each would dial
        // another host than the one this endpoint, and the check of a write, name.
        val refused = listOf(
            "localhost\\good.example", "127.0.0.1%32", "fe80::1%eth0", "\u24d4vil.example", "127\u30020.0.1", "b\u00fccher.example",
            "a\u0000b", "a\u007fb", "a,b", "a[b", "a]b", "a b", "fd00::g", "fd00::1]", "a\"b", "a;b", "a$" + "b",
        )
        for (host in refused) {
            assertFailsWith<IllegalArgumentException>(host) { TalosEndpoint(host, 50000) }
            assertFailsWith<IllegalArgumentException>(host) { TalosEndpoint.parse(host) }
            assertFailsWith<IllegalArgumentException>(host) { TalosEndpoint.parse("https://$host:50000") }
        }
        for (host in listOf("cp-1.Example.org", "node_1", "xn--bcher-kva.example", "192.0.2.1", "FD00::1", "::ffff:192.0.2.1")) {
            assertEquals(host, TalosEndpoint(host).host)
        }
    }

    @Test
    fun ipTextFollowsRfc5952() {
        fun ip(vararg bytes: Int) = ipText(ByteArray(bytes.size) { bytes[it].toByte() }.toByteString())
        assertEquals("192.0.2.201", ip(192, 0, 2, 201))
        assertEquals("::1", ip(*IntArray(15) + 1))
        assertEquals("fd00::1", ip(0xfd, 0, *IntArray(13), 1))
        assertEquals("2001:db8::1:0:1", ip(0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 1))
        // Two equally long runs of zero groups: the first one is compressed.
        assertEquals("2001:db8::1:0:0:1", ip(0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 1))
        assertEquals("1:2:3:4:5:6:7:8", ip(0, 1, 0, 2, 0, 3, 0, 4, 0, 5, 0, 6, 0, 7, 0, 8))
        assertNull(ip(1, 2, 3))
    }
}
