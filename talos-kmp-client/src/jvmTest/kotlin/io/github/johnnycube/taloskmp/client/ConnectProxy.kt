package io.github.johnnycube.taloskmp.client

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

/**
 * An HTTP proxy that takes one CONNECT per connection and tunnels it to [target] whatever it names, or refuses it
 * with [refusal] when [target] is null. [requests] holds the lines of each CONNECT request.
 */
internal class ConnectProxy(
    private val target: InetSocketAddress?,
    private val refusal: String = "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n",
) : AutoCloseable {
    private val server = ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()
    val requests = CopyOnWriteArrayList<List<String>>()
    val port: Int get() = server.localPort

    /** A [ProxySelector] that sends [host] through this proxy and every other host where [fallback] sends it. */
    fun selectorFor(host: String, fallback: ProxySelector?): ProxySelector = object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> = if (uri.host == host) {
            listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)))
        } else {
            fallback?.select(uri) ?: listOf(Proxy.NO_PROXY)
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }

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
                output.write(refusal.toByteArray())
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
