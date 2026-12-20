package io.github.johnnycube.taloskmp.client

import dev.talos.api.machine.Version
import dev.talos.api.machine.VersionInfo
import dev.talos.api.machine.VersionResponse
import io.github.johnnycube.taloskmp.config.TalosContext
import io.github.johnnycube.taloskmp.config.Talosconfig
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.security.cert.X509Certificate
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * An endpoint written as a URL without a port is dialled at 443, as `talosctl` dials it, with the same mutual TLS
 * against the context's CA as any endpoint. Port 443 cannot be bound by a test, so the system proxy carries the
 * connection: the proxy is told the address the client dials and tunnels it to the fake apid, which is how the test
 * sees the port.
 */
class UrlEndpointTest {
    private val pki = TestPki()
    private val previous: ProxySelector? = ProxySelector.getDefault()
    private val closeables = mutableListOf<AutoCloseable>()
    private val host = "apid.url.invalid"

    /** A talosconfig context with [endpoint], the CA of [pki] and an `os:reader` certificate of it. */
    private fun context(endpoint: String): TalosContext {
        val (keys, certificate) = pki.client()
        fun b64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
        val yaml = """
            context: url
            contexts:
              url:
                endpoints:
                  - $endpoint
                ca: ${b64(TestPki.pem(pki.ca))}
                crt: ${b64(TestPki.pem(certificate))}
                key: ${b64(TestPki.goEd25519KeyPem(keys))}
        """.trimIndent()
        return Talosconfig.parse(yaml).context()
    }

    /** A fake apid whose certificate names [host], reached through a CONNECT proxy for [host]. */
    private fun apidBehindProxy(server: TestPki = pki): Pair<FakeApid, ConnectProxy> {
        val apid = FakeApid(server, clientCa = pki, serverIp = null, serverDns = listOf(host)).also { closeables += it }
        apid.answer("/machine.MachineService/Version", VersionResponse(listOf(Version(version = VersionInfo(tag = "v1")))))
        val proxy = ConnectProxy(target = InetSocketAddress("127.0.0.1", apid.endpoint.port)).also { closeables += it }
        ProxySelector.setDefault(proxy.selectorFor(host, previous))
        return apid to proxy
    }

    @AfterTest
    fun restore() {
        ProxySelector.setDefault(previous)
        closeables.forEach { it.close() }
    }

    @Test
    fun `a URL without a port is dialled at 443 with mutual TLS against the context's CA`() = runBlocking<Unit> {
        val (apid, proxy) = apidBehindProxy()
        val tag = TalosClients.fromContext(context("https://$host")) { callTimeout = 5.seconds }.use { it.version() }.tag

        assertEquals("v1", tag)
        assertEquals("CONNECT $host:443 HTTP/1.1", proxy.requests.single().first())
        // apid required a client certificate and got the context's, which its CA verified.
        val presented = apid.requests.single().handshake!!.peerCertificates.first() as X509Certificate
        assertEquals("O=os:reader", presented.subjectX500Principal.name)
    }

    @Test
    fun `a URL with a port is dialled at that port`() = runBlocking<Unit> {
        val (_, proxy) = apidBehindProxy()
        TalosClients.fromContext(context("https://$host:8443/")) { callTimeout = 5.seconds }.use { it.version() }
        assertEquals("CONNECT $host:8443 HTTP/1.1", proxy.requests.single().first())
    }

    @Test
    fun `a plain host is still dialled at 50000`() = runBlocking<Unit> {
        val (_, proxy) = apidBehindProxy()
        TalosClients.fromContext(context(host)) { callTimeout = 5.seconds }.use { it.version() }
        assertEquals("CONNECT $host:50000 HTTP/1.1", proxy.requests.single().first())
    }

    @Test
    fun `a name that ends with a dot is dialled as written, and the certificate names it without the dot`() = runBlocking<Unit> {
        val (_, proxy) = apidBehindProxy()
        ProxySelector.setDefault(proxy.selectorFor("$host.", previous))
        TalosClients.fromContext(context("$host.")) { callTimeout = 5.seconds }.use { it.version() }
        assertEquals("CONNECT $host.:50000 HTTP/1.1", proxy.requests.single().first())
    }

    @Test
    fun `a URL endpoint trusts the context's CA alone, never the system's`() = runBlocking<Unit> {
        // A server of another CA at the URL: refused in the handshake, as at any endpoint.
        val (apid, proxy) = apidBehindProxy(server = TestPki())
        val error = assertFailsWith<TalosException.Unavailable> {
            TalosClients.fromContext(context("https://$host")) { callTimeout = 5.seconds }.use { it.version() }
        }
        assertFalse(error is TalosException.ServerNameMismatch, "$error")
        assertEquals("CONNECT $host:443 HTTP/1.1", proxy.requests.single().first())
        assertTrue(apid.requests.isEmpty())
    }
}
