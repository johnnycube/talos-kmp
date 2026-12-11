package io.github.johnnycube.taloskmp.client

import java.io.IOException
import java.lang.reflect.Proxy
import java.net.ConnectException
import java.security.cert.CertPathValidatorException
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The hostname check of the JVM transport (`TalosTls.HOSTNAME_VERIFIER`) is OkHttp's own: DNS names, wildcards and
 * IP addresses are matched as OkHttp matches them, nothing is relaxed. A name the certificate lacks throws
 * [HostNotNamedException] with the names the certificate has. `TalosTls.hostNotNamed` reports that failure only when
 * no other TLS failure, a certificate of another CA above all, is in the same tree.
 */
class HostnameCheckTest {
    private val pki = TestPki()

    private fun certificate(vararg dns: String, ip: String? = null): X509Certificate = pki.server(ip, dns.toList()).second

    /** A session that has the peer certificate [certificate]: all OkHttp's check asks of it. */
    private fun session(certificate: X509Certificate): SSLSession =
        Proxy.newProxyInstance(SSLSession::class.java.classLoader, arrayOf(SSLSession::class.java)) { proxy, method, _ ->
            when (method.name) {
                "getPeerCertificates" -> arrayOf<Certificate>(certificate)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "session"
                else -> throw UnsupportedOperationException(method.name)
            }
        } as SSLSession

    private fun names(host: String, certificate: X509Certificate): Boolean =
        TalosTls.HOSTNAME_VERIFIER.verify(host, session(certificate))

    private fun refused(host: String, certificate: X509Certificate): HostNotNamedException =
        assertFailsWith<HostNotNamedException>(host) { TalosTls.HOSTNAME_VERIFIER.verify(host, session(certificate)) }

    @Test
    fun `a DNS name matches only itself`() {
        val certificate = certificate("apid.example")
        assertTrue(names("apid.example", certificate))
        assertTrue(names("APID.Example", certificate))
        for (other in listOf("localhost", "example", "x.apid.example", "apid.example.org", "127.0.0.1")) refused(other, certificate)
    }

    @Test
    fun `a wildcard matches one label, no more and no less`() {
        val certificate = certificate("*.example")
        assertTrue(names("a.example", certificate))
        refused("a.b.example", certificate)
        refused("example", certificate)
        refused(".example", certificate)
    }

    @Test
    fun `an IP address matches only itself, never a name`() {
        val v4 = certificate(ip = "127.0.0.1")
        assertTrue(names("127.0.0.1", v4))
        refused("127.0.0.2", v4)
        refused("localhost", v4)
        val v6 = certificate(ip = "::1")
        assertTrue(names("::1", v6))
        refused("::2", v6)
    }

    @Test
    fun `the refusal names the host and the names of the certificate`() {
        val refusal = refused("localhost", certificate("apid.example", "*.apid.example", ip = "fd00::1"))
        assertEquals("localhost", refusal.host)
        assertEquals(listOf("fd00::1", "apid.example", "*.apid.example"), refusal.certificateNames)
        assertEquals("the certificate does not name localhost", refusal.message)
        // A certificate with very many names: the first 16 of them.
        val many = refused("localhost", certificate(*Array(20) { "n$it.example" }))
        assertEquals(List(16) { "n$it.example" }, many.certificateNames)
    }

    @Test
    fun `an address of a certificate is read as a literal, never looked up`() {
        // As the JDK and Bouncy Castle write them.
        assertEquals("127.0.0.1", TalosTls.ipSanText("127.0.0.1"))
        assertEquals("::1", TalosTls.ipSanText("0:0:0:0:0:0:0:1"))
        assertEquals("fd00::1", TalosTls.ipSanText("FD00:0:0:0:0:0:0:1"))
        assertEquals("fd00::1", TalosTls.ipSanText("fd00::1"))
        assertEquals("::", TalosTls.ipSanText("::"))
        // Anything else is shown as it is, never resolved: an address with its mask, which the JDK's certificates
        // give for an 8-byte entry, and a name, which a lookup would turn into an address.
        val notLiterals = listOf(
            "10.0.0.0/255.0.0.0", "localhost", "apid.example", "256.1.1.1", "1.2.3",
            "1::2::3", ":1", "1:2:3:4:5:6:7:8:9", "12345::1", "::ffff:10.0.0.1",
        )
        for (text in notLiterals) assertEquals(text, TalosTls.ipSanText(text), text)
    }

    @Test
    fun `a mismatch is reported alone or beside an unreachable address`() {
        val refusal = HostNotNamedException("h", listOf("apid.example"))
        assertSame(refusal, TalosTls.hostNotNamed(refusal))
        // A host with several addresses: OkHttp throws the first failure and suppresses the others.
        val refused = ConnectException("Connection refused").apply { addSuppressed(refusal) }
        assertSame(refusal, TalosTls.hostNotNamed(IOException("wrapped", refused)))
        assertNull(TalosTls.hostNotNamed(ConnectException("Connection refused")))
    }

    @Test
    fun `a certificate of another CA in the same tree is no mismatch`() {
        // One address answered with a certificate the CA did not sign, another with one that does not name the host:
        // the trust failure must not hide behind the mismatch, in either order.
        fun untrusted() = SSLHandshakeException("untrusted").apply { initCause(CertPathValidatorException("no path")) }
        val first = untrusted().apply { addSuppressed(HostNotNamedException("h", emptyList())) }
        assertNull(TalosTls.hostNotNamed(first))
        val second = HostNotNamedException("h", emptyList()).apply { addSuppressed(untrusted()) }
        assertNull(TalosTls.hostNotNamed(second))
        val bare = HostNotNamedException("h", emptyList()).apply { addSuppressed(CertPathValidatorException("no path")) }
        assertNull(TalosTls.hostNotNamed(bare))
        // Any other TLS failure of another address makes it unclear as well.
        val other = HostNotNamedException("h", emptyList()).apply { addSuppressed(SSLHandshakeException("closed")) }
        assertNull(TalosTls.hostNotNamed(other))
        assertNotNull(TalosTls.hostNotNamed(HostNotNamedException("h", emptyList()).apply { addSuppressed(IOException("reset")) }))
    }
}
