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
    fun aNameHasLabelsOfTheLengthDnsAllows() {
        val label = "a".repeat(63)
        val longest = listOf(label, label, label, "a".repeat(61)).joinToString(".")
        assertEquals(253, longest.length)
        taken(
            "h", "a.b", "node_1.lab", "_x", "-a", "cp-1.Example.org", "xn--bcher-kva.example", "$label.example", longest,
            // One dot at the end is DNS, and is kept as written. It counts, as in OkHttp.
            "a.", "cp-1.example.org.", "$label.", longest.drop(1) + ".",
        )
        refused("a..b", ".a", ".", "..", "a..", ".a.b", "a.b..", "${label}a.example", "${longest}a", "$longest.")
    }

    @Test
    fun aNameOfNumbersAloneIsNoHostUnlessItIsAnIpv4Address() {
        taken("10.0.0.1", "0.0.0.0", "255.255.255.255", "127.0.0.1")
        // A label that is no number makes it a name.
        taken("1a", "cp.1", "1.cp", "10.0.0.1.example", "0x", "0xg", "0x.1", "10.0.0.a", "3com.example")
        // What the resolver reads as another address than is written, and a mistyped address.
        refused("10.0.0", "10.1", "1", "2130706433", "010.0.0.1", "10.0.0.01", "0x7f.1", "0X7F000001", "127.0x1")
        refused("10.0.0.256", "10.0.0.1.", "1.2.3.4.5", "10.0.0.1000", "4294967296", "10..0.1", "00.0.0.0")
    }

    /** OkHttp decodes and encodes these labels: it would dial the first as 127.0.0.1, and gives up on one that does not decode. */
    @Test
    fun aPunycodeLabelIsOneThatStaysAsWritten() {
        taken("xn--bcher-kva.example", "XN--BCHER-KVA", "xn--p1ai", "cp-1.xn--fiqs8s.", "xn--ls8h.example", "axn--127-", "xn-127-")
        refused(
            "xn--127-.0.0.1", "xn--evil-.example", "XN--localhost-", "xn--", "a.xn--", "xn---abc", "xn--c.lab", "xn--a_b-kva",
            "xn--99999999",
        )
        // A number beyond every code point, which would run over, and the halves of a surrogate pair, alone and after an "a".
        refused("xn--a-999999999999999999a", "xn--ib9b", "xn--a-qo7g")
        // "e" and a combining accent: not the composed form, which is xn--9ca.
        refused("xn--e-xbb")
        taken("xn--9ca")
    }

    @Test
    fun aHostWithAColonIsAnIpv6Address() {
        taken(
            "::", "::1", "1::", "fe80::1", "FD00::1", "0:0:0:0:0:0:0:1", "1:2:3:4:5:6:7:8", "2001:0db8::0001", "1:2:3:4:5:6:7::",
            "::2:3:4:5:6:7:8", "1::8", "::ffff:10.0.0.1", "::10.0.0.1", "64:ff9b::192.0.2.1", "1:2:3:4:5:6:192.0.2.1",
            "::2:3:4:5:6:192.0.2.1",
        )
        refused(
            "::::", ":::", "1::2::3", "1:::2", ":1:2", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8:9", "1:2:3:4:5:6:7:", ":1:2:3:4:5:6:7:8",
            "1:2:3:4::5:6:7:8", "1:2:3:4:5:6:7:8::", "1:2:3:4:5:6:7::1", "12345::1", "::g", "::1:", ":::1",
        )
        // An IPv4 tail: at the end alone, for two groups, with four parts from 0 to 255.
        refused(
            "::10.0.0.1:1", "10.0.0.1::", "10.0.0.1::1", "::10.0.0.256", "::10.0.0", "::10.0.0.1.1", "::10.0.0.1.", "::010.0.0.1", "::1.",
            "::.1", "1:2:3:4:5:6:7:192.0.2.1", "1:2:3:4:5:6::192.0.2.1", "1:2:3:4:5:192.0.2.1", "::a.0.0.1", "::10.0.0.0x1",
        )
    }

    /** Each of [hosts] is taken, as it is written, by the constructor and in each form [TalosEndpoint.parse] reads. */
    private fun taken(vararg hosts: String) {
        for (host in hosts) {
            assertEquals(host, TalosEndpoint(host).host)
            for (form in forms(host)) assertEquals(host, TalosEndpoint.parse(form).host, form)
        }
    }

    private fun refused(vararg hosts: String) {
        for (host in hosts) {
            assertFailsWith<IllegalArgumentException>(host) { TalosEndpoint(host) }
            for (form in forms(host)) assertFailsWith<IllegalArgumentException>(form) { TalosEndpoint.parse(form) }
        }
    }

    private fun forms(host: String): List<String> {
        val withPort = if (':' in host) "[$host]:50000" else "$host:50000"
        return listOf(host, "https://$host", withPort, "https://$withPort/")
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
