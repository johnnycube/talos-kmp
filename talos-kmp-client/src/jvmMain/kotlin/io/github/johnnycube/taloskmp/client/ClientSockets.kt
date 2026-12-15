package io.github.johnnycube.taloskmp.client

import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketOption
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The TLS socket factory of one client: it leaves TLS 1.3 alone ([TalosTls.restrict]), bounds the handshake and ends
 * the client's connections when the client is closed.
 *
 * The handshake has the connect timeout. OkHttp reads it under the read timeout of the call that opens the
 * connection. A followed log stream has none: an endpoint that accepts the connection and then stays silent would
 * hold the stream forever. Every other call has the call timeout, which is also its deadline: the deadline would end
 * the call first, and it would never move on to the next endpoint. OkHttp clears the socket timeout again once
 * HTTP/2 runs, where timeouts are per stream.
 *
 * Closing: OkHttp's pool closes only connections nothing uses (`evictAll`), and a call that was just cancelled still
 * holds its connection for a moment, so that connection would stay open until the pool's keep-alive runs out, five
 * minutes later. Every connection of the client is TLS over a socket that came through here, so the sockets are
 * known, and [close] ends them. How matters, because Bouncy Castle's TLS logs a warning for every way that looks like
 * a broken connection to it:
 * - Closing the socket underneath fails the read of OkHttp's reader thread, and the write of a cancelled call's
 *   reset, with "Socket closed". Bouncy Castle takes that for an internal error: it logs "raised fatal(2)
 *   internal_error(80) alert" at level WARNING. So did talos-kmp before.
 * - Shutting down the input alone ends the read with the end of the stream; when a record was half read, that is an
 *   `EOFException` and the same warning.
 * - Closing the TLS socket from here sends a close_notify from this thread while OkHttp may still write the reset of a
 *   cancelled call from another. Bouncy Castle does not serialize an alert with application data, and both encrypt
 *   with the connection's one cipher.
 *
 * So the socket underneath is wrapped ([EndableSocket]). [close] marks it ended and shuts its input down: the read
 * that waits returns, and the wrapper turns it into an [InterruptedIOException]. Bouncy Castle passes that on without
 * an alert and without failing the connection, as it does with a read timeout. OkHttp's reader thread then closes the
 * HTTP/2 connection the way it closes every failed one, all from that one thread and in this order: a GOAWAY frame
 * (with PROTOCOL_ERROR, which OkHttp sends for every connection whose read failed), its writer closed, the TLS socket
 * closed, which sends the close_notify and closes the socket underneath. A handshake that still runs fails instead;
 * Bouncy Castle may log that one. A socket that is still open after [closeGrace] is closed outright.
 *
 * OkHttp also gives up connections by itself, from another thread than the reader's: a ping without an answer, a
 * write that failed. Its TLS close then has to go through as well, which is why the wrapper never shuts the output
 * down ([EndableSocket.shutdownOutput]) and ends the reads when the socket is closed.
 *
 * Only the overload that layers TLS over a connected socket is there: it is the only one OkHttp calls. The others
 * refuse.
 */
internal class ClientSockets(
    private val delegate: SSLSocketFactory,
    handshakeTimeout: Duration,
    private val closeGrace: Duration = CLOSE_GRACE,
) : SSLSocketFactory() {
    private val timeoutMillis = handshakeTimeout.inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    private val open = ConcurrentHashMap.newKeySet<EndableSocket>()

    @Volatile
    private var closed = false

    override fun createSocket(socket: Socket, host: String?, port: Int, autoClose: Boolean): Socket {
        open.removeIf { it.isClosed }
        val endable = EndableSocket(socket, host.orEmpty())
        open += endable
        // After the socket is known: a close that runs now either finds it or has set the flag.
        if (closed) {
            socket.close()
            throw IOException("the client is closed")
        }
        socket.soTimeout = timeoutMillis
        return (delegate.createSocket(endable, host, port, autoClose) as SSLSocket).also(TalosTls::restrict)
    }

    /** How many of the client's connections are open, counted by their sockets. */
    fun openSockets(): Int = open.count { !it.isClosed }

    /**
     * Ends every connection, see the class. Returns at once; the connections close within moments, and the calls on
     * them fail as on any connection that breaks. [settle] is asked again until it says that everything is let go of,
     * once every socket is closed, for at most [closeGrace].
     */
    fun close(settle: () -> Boolean = { true }) {
        closed = true
        val ending = open.filterNot { it.isClosed }
        ending.forEach(EndableSocket::end)
        if (ending.isEmpty() && settle()) return
        thread(isDaemon = true, name = "talos-kmp close") {
            val deadline = System.nanoTime() + closeGrace.inWholeNanoseconds
            while (System.nanoTime() < deadline) {
                if (ending.all { it.isClosed } && settle()) return@thread
                Thread.sleep(10)
            }
            for (socket in ending) {
                try {
                    socket.close()
                } catch (_: IOException) {
                    // Nothing to do about a socket that does not close.
                }
            }
            settle()
        }
    }

    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    // The overloads that connect a socket themselves: OkHttp never calls them, and a socket from them would be
    // neither restricted to TLS 1.3 nor ended by close.
    override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        throw UnsupportedOperationException()

    override fun createSocket(host: InetAddress?, port: Int): Socket = throw UnsupportedOperationException()

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        throw UnsupportedOperationException()

    companion object {
        /** How long a connection may take to close after [close], before its socket is closed outright. */
        val CLOSE_GRACE: Duration = 2.seconds
    }
}

/**
 * A connected socket as the TLS layer sees it, which [end] ends: every read from then on, and the one that waits,
 * fails with an [InterruptedIOException]. Its reads and writes take [host] out of the name of their thread, see
 * [ThreadNames]. Everything else is the socket's.
 */
internal class EndableSocket(private val socket: Socket, private val host: String) : Socket() {
    @Volatile
    private var ended = false

    private val input: InputStream = object : InputStream() {
        private val stream = socket.getInputStream()

        override fun read(): Int = guarded { stream.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = guarded { stream.read(b, off, len) }

        override fun available(): Int = stream.available()

        override fun close() = stream.close()
    }

    private val output: OutputStream = object : OutputStream() {
        private val stream = socket.getOutputStream()

        override fun write(b: Int) {
            hideHost()
            stream.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            hideHost()
            stream.write(b, off, len)
        }

        override fun flush() = stream.flush()

        override fun close() = stream.close()
    }

    /** Whether a sweep of the thread names is under way: one at a time is enough. */
    private val sweeping = AtomicBoolean()

    /** Takes the host out of this thread's name, and soon after out of the one OkHttp task we never run in. */
    @OptIn(DelicateCoroutinesApi::class)
    private fun hideHost() {
        if (host.isEmpty() || !ThreadNames.hide(host, ThreadNames.CONNECTION)) return
        if (!sweeping.compareAndSet(false, true)) return
        // Not tied to the client: it ends by itself within about a second, and touches nothing but names.
        GlobalScope.launch(Dispatchers.Default) {
            for (wait in SWEEPS) {
                delay(wait)
                ThreadNames.sweep(host)
            }
            sweeping.set(false)
        }
    }

    private inline fun guarded(read: () -> Int): Int {
        hideHost()
        val result = try {
            read()
        } catch (e: IOException) {
            if (ended) throw InterruptedIOException("the client is closed")
            throw e
        }
        if (ended) throw InterruptedIOException("the client is closed")
        return result
    }

    /** Ends the reads; the read that waits returns at once, because the input is shut down. */
    fun end() {
        ended = true
        try {
            socket.shutdownInput()
        } catch (_: IOException) {
            // Closed meanwhile: nothing left to end.
        }
    }

    override fun getInputStream(): InputStream = input

    override fun getOutputStream(): OutputStream = output

    override fun connect(endpoint: SocketAddress?) = throw IOException("already connected")

    override fun connect(endpoint: SocketAddress?, timeout: Int) = throw IOException("already connected")

    override fun bind(bindpoint: SocketAddress?) = throw IOException("already bound")

    override fun getInetAddress(): InetAddress? = socket.inetAddress

    override fun getLocalAddress(): InetAddress? = socket.localAddress

    override fun getPort(): Int = socket.port

    override fun getLocalPort(): Int = socket.localPort

    override fun getRemoteSocketAddress(): SocketAddress? = socket.remoteSocketAddress

    override fun getLocalSocketAddress(): SocketAddress? = socket.localSocketAddress

    /** None: reads through a channel would pass by the wrapper's input. */
    override fun getChannel(): SocketChannel? = null

    override fun setTcpNoDelay(on: Boolean) {
        socket.tcpNoDelay = on
    }

    override fun getTcpNoDelay(): Boolean = socket.tcpNoDelay

    override fun setSoLinger(on: Boolean, linger: Int) = socket.setSoLinger(on, linger)

    override fun getSoLinger(): Int = socket.soLinger

    override fun sendUrgentData(data: Int) = socket.sendUrgentData(data)

    override fun setOOBInline(on: Boolean) {
        socket.oobInline = on
    }

    override fun getOOBInline(): Boolean = socket.oobInline

    override fun setSoTimeout(timeout: Int) {
        socket.soTimeout = timeout
    }

    override fun getSoTimeout(): Int = socket.soTimeout

    override fun setSendBufferSize(size: Int) {
        socket.sendBufferSize = size
    }

    override fun getSendBufferSize(): Int = socket.sendBufferSize

    override fun setReceiveBufferSize(size: Int) {
        socket.receiveBufferSize = size
    }

    override fun getReceiveBufferSize(): Int = socket.receiveBufferSize

    override fun setKeepAlive(on: Boolean) {
        socket.keepAlive = on
    }

    override fun getKeepAlive(): Boolean = socket.keepAlive

    override fun setTrafficClass(tc: Int) {
        socket.trafficClass = tc
    }

    override fun getTrafficClass(): Int = socket.trafficClass

    override fun setReuseAddress(on: Boolean) {
        socket.reuseAddress = on
    }

    override fun getReuseAddress(): Boolean = socket.reuseAddress

    /** Ends the reads first: a read that the close fails is the end of the connection, not a broken one. */
    override fun close() {
        ended = true
        socket.close()
    }

    override fun shutdownInput() = socket.shutdownInput()

    /**
     * Nothing, ever. OkHttp shuts the output down when it closes an HTTP/2 connection (its writer's sink), and then
     * closes the TLS socket. Shut down here, the output would end TCP without a close_notify, the close_notify of that
     * close would fail, and with it the close itself: Bouncy Castle closes the socket only after the alert. The
     * socket and OkHttp's reader thread would stay until TCP gave up, and the reader would then log a warning. That
     * happens to every connection OkHttp gives up from another thread than the reader's, for example when a ping goes
     * unanswered. The TLS close that follows ends the output.
     */
    override fun shutdownOutput() = Unit

    override fun isConnected(): Boolean = socket.isConnected

    override fun isBound(): Boolean = socket.isBound

    override fun isClosed(): Boolean = socket.isClosed

    override fun isInputShutdown(): Boolean = socket.isInputShutdown

    override fun isOutputShutdown(): Boolean = socket.isOutputShutdown

    override fun setPerformancePreferences(connectionTime: Int, latency: Int, bandwidth: Int) =
        socket.setPerformancePreferences(connectionTime, latency, bandwidth)

    override fun <T : Any?> setOption(name: SocketOption<T>?, value: T): Socket {
        socket.setOption(name, value)
        return this
    }

    override fun <T : Any?> getOption(name: SocketOption<T>?): T = socket.getOption(name)

    override fun supportedOptions(): MutableSet<SocketOption<*>> = socket.supportedOptions()

    override fun toString(): String = socket.toString()

    private companion object {
        /** The waits before each sweep of the names: the task in question runs within moments, later on a busy machine. */
        val SWEEPS: List<Duration> = listOf(20.milliseconds, 200.milliseconds, 1.seconds)
    }
}
