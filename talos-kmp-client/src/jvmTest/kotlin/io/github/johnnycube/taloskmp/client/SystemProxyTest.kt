package io.github.johnnycube.taloskmp.client

import dev.talos.api.machine.Version
import dev.talos.api.machine.VersionInfo
import dev.talos.api.machine.VersionResponse
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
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
        TalosClients.create(listOf(endpoint), TestPki.pem(pki.ca), identity(), callTimeout = 5.seconds)

    /** The system's proxy settings: [proxy] for [host], the settings before the test for every other host. */
    private fun systemProxy(host: String, proxy: ConnectProxy) {
        ProxySelector.setDefault(
            object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> = if (uri.host == host) {
                    listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port)))
                } else {
                    previous?.select(uri) ?: listOf(Proxy.NO_PROXY)
                }

                override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
            },
        )
    }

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

    /**
     * An HTTP proxy that takes one CONNECT per connection and tunnels it to [target] whatever it names, or refuses it
     * with 403 when [target] is null. [requests] holds the lines of each CONNECT request.
     */
    private class ConnectProxy(private val target: InetSocketAddress?) : AutoCloseable {
        private val server = ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        val requests = CopyOnWriteArrayList<List<String>>()
        val port: Int get() = server.localPort

        init {
            thread(isDaemon = true, name = "connect-proxy") {
                while (!server.isClosed) {
                    val client = try {
                        server.accept()
                    } catch (_: IOException) {
                        break
                    }
                    sockets += client
                    thread(isDaemon = true) { serve(client) }
                }
            }
        }

        private fun serve(client: Socket) {
            try {
                val input = client.getInputStream()
                val lines = generateSequence { readLine(input) }.takeWhile { it.isNotEmpty() }.toList()
                requests += lines
                val output = client.getOutputStream()
                if (target == null) {
                    output.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    output.flush()
                    client.close()
                    return
                }
                val upstream = Socket(target.address, target.port).also { sockets += it }
                output.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                output.flush()
                thread(isDaemon = true) { pipe(upstream.getInputStream(), output) }
                pipe(input, upstream.getOutputStream())
            } catch (_: IOException) {
                // The test ends the connections.
            }
        }

        /** One line of the request, without its CRLF, read byte by byte: nothing of the TLS after it is consumed. */
        private fun readLine(input: InputStream): String? {
            val line = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) return null
                if (b == '\n'.code) return line.toString().removeSuffix("\r")
                line.append(b.toChar())
            }
        }

        private fun pipe(from: InputStream, to: OutputStream) {
            try {
                from.copyTo(to)
            } catch (_: IOException) {
                // Either side closed.
            } finally {
                try {
                    to.close()
                } catch (_: IOException) {
                    // Closed already.
                }
            }
        }

        override fun close() {
            server.close()
            sockets.forEach { it.close() }
        }
    }
}
