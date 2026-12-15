package io.github.johnnycube.taloskmp.client

import dev.talos.api.machine.Version
import dev.talos.api.machine.VersionInfo
import dev.talos.api.machine.VersionResponse
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.net.ProxySelector
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A client follows the system's proxy settings, Java's default [ProxySelector] (on Android the Wi-Fi proxy), as
 * `talosctl` follows `HTTPS_PROXY`: an HTTP proxy gets a CONNECT for the endpoint's host and port and carries the TLS
 * connection, which ends at apid. The proxy sees the host and the port, never the content.
 */
class SystemProxyTest {
    private val pki = TestPki()
    private val previous: ProxySelector? = ProxySelector.getDefault()
    private val closeables = mutableListOf<AutoCloseable>()

    private fun identity(): TalosIdentity {
        val (keys, certificate) = pki.client()
        return TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
    }

    private fun client(endpoint: TalosEndpoint) =
        TalosClients.create(listOf(endpoint), TestPki.pem(pki.ca), identity()) { callTimeout = 5.seconds }

    /** The system's proxy settings: [proxy] for [host], the settings before the test for every other host. */
    private fun systemProxy(host: String, proxy: ConnectProxy) = ProxySelector.setDefault(proxy.selectorFor(host, previous))

    @AfterTest
    fun restore() {
        ProxySelector.setDefault(previous)
        closeables.forEach { it.close() }
    }

    @Test
    fun `a call goes through the system proxy, which sees only the host and the port`() = runBlocking<Unit> {
        // The name exists nowhere but in the certificate: only the proxy could have reached the server by it.
        val host = "apid.proxied.invalid"
        val apid = FakeApid(pki, serverIp = null, serverDns = listOf(host)).also { closeables += it }
        apid.answer("/machine.MachineService/Version", VersionResponse(listOf(Version(version = VersionInfo(tag = "v1")))))
        val proxy = ConnectProxy(target = InetSocketAddress("127.0.0.1", apid.endpoint.port)).also { closeables += it }
        systemProxy(host, proxy)

        val endpoint = TalosEndpoint(host, apid.endpoint.port)
        assertEquals("v1", client(endpoint).use { it.version() }.tag)

        val connect = proxy.requests.single()
        assertEquals("CONNECT $host:${apid.endpoint.port} HTTP/1.1", connect.first())
        // Nothing but the target and OkHttp's own lines: no credential, no gRPC metadata such as the node.
        val headers = connect.drop(1).map { it.substringBefore(':').lowercase() }.toSet()
        assertTrue(headers.all { it in setOf("host", "proxy-connection", "user-agent") }, "$headers")
        assertEquals("/machine.MachineService/Version", apid.requests.single().url.encodedPath)
    }

    @Test
    fun `a proxy that refuses the tunnel makes the endpoint unavailable, with nothing sent`() = runBlocking<Unit> {
        val host = "apid.proxied.invalid"
        val apid = FakeApid(pki, serverIp = null, serverDns = listOf(host)).also { closeables += it }
        val proxy = ConnectProxy(target = null).also { closeables += it }
        systemProxy(host, proxy)

        assertFailsWith<TalosException.Unavailable> { client(TalosEndpoint(host, apid.endpoint.port)).use { it.version() } }
        assertEquals(1, proxy.requests.size)
        assertTrue(apid.requests.isEmpty())
    }
}
