package io.github.johnnycube.taloskmp.writes

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class ConnectionTrustTest {
    private val a = "0f".repeat(32)
    private val b = "e1".repeat(32)

    @Test
    fun aCustomCaNamesItsCertificatesInOrder() {
        assertEquals(listOf(a, b), ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a.uppercase(), b)).caCertificatesSha256)
        assertFailsWith<IllegalArgumentException> { ConnectionTrust(TrustKind.CUSTOM_CA) }
        assertFailsWith<IllegalArgumentException> { ConnectionTrust(TrustKind.UNKNOWN, listOf(a)) }
        assertEquals(emptyList(), ConnectionTrust(TrustKind.UNKNOWN).caCertificatesSha256)
    }

    @Test
    fun aDigestIsSha256InHex() {
        val everyDigit = "0123456789abcdef".repeat(4)
        assertEquals(listOf(everyDigit), ConnectionTrust(TrustKind.CUSTOM_CA, listOf(everyDigit)).caCertificatesSha256)
        for (bad in listOf("", "ab", "0f".repeat(31), "0g".repeat(32), "sha256:" + a, a.chunked(2).joinToString(":"))) {
            assertFailsWith<IllegalArgumentException>(bad) { ConnectionTrust(TrustKind.CUSTOM_CA, listOf(bad)) }
        }
    }

    @Test
    fun equalByValueWithTheOrderOfThePem() {
        assertEquals(ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a, b)), ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a.uppercase(), b)))
        assertEquals(
            ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a, b)).hashCode(),
            ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a.uppercase(), b)).hashCode(),
        )
        assertNotEquals(ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a, b)), ConnectionTrust(TrustKind.CUSTOM_CA, listOf(b, a)))
        assertEquals("ConnectionTrust(CUSTOM_CA, ca=[$a])", ConnectionTrust(TrustKind.CUSTOM_CA, listOf(a)).toString())
        assertEquals("ConnectionTrust(UNKNOWN)", ConnectionTrust(TrustKind.UNKNOWN).toString())
    }
}
