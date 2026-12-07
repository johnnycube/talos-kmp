package io.github.johnnycube.taloskmp.client

import com.squareup.wire.GrpcClient
import io.github.johnnycube.taloskmp.config.TalosContext
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocketFactory
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/** Builds [TalosClient]s on the JVM (desktop and Android). */
public object TalosClients {
    /**
     * A client for [endpoints] that trusts only [caPem] (the Talos OS CA, PEM) and presents [identity].
     *
     * Closing the client closes its connections and ends its log streams.
     *
     * @param callTimeout the deadline of every call but a followed log stream, which has none.
     * @param connectTimeout how long connecting to an endpoint and its TLS handshake may each take before the call
     *   moves on to the next endpoint.
     * @param maxLogStreams how many log streams the client runs at a time, see [GrpcTalosClient]. Each holds one
     *   thread while it runs. They share the connections of the other calls but not OkHttp's limit of five
     *   concurrent calls per endpoint, so streams never hold up the other calls.
     * @throws IllegalArgumentException when the CA or the identity cannot be read.
     */
    public fun create(
        endpoints: List<TalosEndpoint>,
        caPem: String,
        identity: TalosIdentity?,
        callTimeout: Duration = GrpcTalosClient.DEFAULT_CALL_TIMEOUT,
        connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
        maxLogStreams: Int = GrpcTalosClient.DEFAULT_MAX_LOG_STREAMS,
    ): TalosClient {
        require(endpoints.isNotEmpty()) { "at least one Talos endpoint is required" }
        val tls = TalosTls(caPem, identity)
        val sockets = ClientSockets(tls.socketFactory, handshakeTimeout = connectTimeout)
        val http = OkHttpClient.Builder()
            .sslSocketFactory(sockets, tls.trustManager)
            // gRPC needs HTTP/2; OkHttp requires HTTP/1.1 in the list, ALPN picks h2 with Talos.
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(connectTimeout.toJavaDuration())
            .readTimeout(callTimeout.toJavaDuration())
            .writeTimeout(callTimeout.toJavaDuration())
            .callTimeout(callTimeout.inWholeMilliseconds + connectTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
        // A followed log may be quiet for hours, and the node sends the response headers only with the first
        // message: neither a read timeout nor OkHttp's call timeout (which runs until the headers) fits. A stream
        // also keeps its place in the dispatcher for as long as it runs, so the streams get a dispatcher of their
        // own: with the shared one, five of them to one endpoint would hold up every other call.
        //
        // No HTTP/2 keepalive pings either (OkHttp's pingInterval): apid runs gRPC's default policy and closes a
        // connection that pings a quiet stream more often than every five minutes.
        // The client itself lets only maxLogStreams run; a limit here would queue calls where a collector that
        // leaves cannot take them out again.
        val streamDispatcher = Dispatcher().apply {
            maxRequests = Int.MAX_VALUE
            maxRequestsPerHost = Int.MAX_VALUE
        }
        val streamHttp = http.newBuilder()
            .dispatcher(streamDispatcher)
            .readTimeout(Duration.ZERO.toJavaDuration())
            .callTimeout(Duration.ZERO.toJavaDuration())
            .build()

        fun grpc(client: OkHttpClient, endpoint: TalosEndpoint) =
            GrpcClient.Builder().client(client).baseUrl(endpoint.baseUrl).minMessageToCompress(Long.MAX_VALUE).build()
        val transports = endpoints.map { TalosTransport(it, calls = grpc(http, it), streams = grpc(streamHttp, it)) }
        return GrpcTalosClient(transports, callTimeout, maxLogStreams) {
            sockets.close()
            http.dispatcher.executorService.shutdown()
            streamDispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    /**
     * A client for a talosconfig context: its endpoints, CA and key and certificate.
     *
     * @throws IllegalArgumentException when the context lacks endpoints, the CA or the credentials.
     */
    public fun fromContext(context: TalosContext, callTimeout: Duration = GrpcTalosClient.DEFAULT_CALL_TIMEOUT): TalosClient {
        require(context.endpoints.isNotEmpty()) { "talosconfig context \"${context.name}\" has no endpoints" }
        val ca = requireNotNull(context.caPem) { "talosconfig context \"${context.name}\" has no CA" }
        val certificate = requireNotNull(context.certificatePem) { "talosconfig context \"${context.name}\" has no client certificate" }
        val key = requireNotNull(context.privateKeyPem) { "talosconfig context \"${context.name}\" has no client key" }
        return create(context.endpoints.map(TalosEndpoint::parse), ca, TalosIdentity.Pem(certificate, key), callTimeout)
    }

    private val DEFAULT_CONNECT_TIMEOUT: Duration = Duration.parse("5s")
}

/**
 * The TLS socket factory of one client: it bounds the handshake and closes the client's connections when the client
 * is closed.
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
 * known, and it is the socket underneath that is closed: closing the TLS socket while the cancelled call still
 * writes its reset was seen to leave the connection open now and then.
 *
 * Only the overload that layers TLS over a connected socket does all this: it is the only one OkHttp calls.
 * Everything else is the wrapped factory's.
 */
private class ClientSockets(private val delegate: SSLSocketFactory, handshakeTimeout: Duration) : SSLSocketFactory() {
    private val timeoutMillis = handshakeTimeout.inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    private val open = ConcurrentHashMap.newKeySet<Socket>()

    @Volatile
    private var closed = false

    override fun createSocket(socket: Socket, host: String?, port: Int, autoClose: Boolean): Socket {
        open.removeIf { it.isClosed }
        open += socket
        // After the socket is known: a close that runs now either finds it or has set the flag.
        if (closed) {
            socket.close()
            throw IOException("the client is closed")
        }
        socket.soTimeout = timeoutMillis
        return delegate.createSocket(socket, host, port, autoClose)
    }

    /** Closes every connection. The calls on them fail as on any connection that breaks. */
    fun close() {
        closed = true
        for (socket in open) {
            try {
                socket.close()
            } catch (_: IOException) {
                // Nothing to do about a socket that does not close.
            }
        }
        open.clear()
    }

    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(host: String?, port: Int): Socket = delegate.createSocket(host, port)

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        delegate.createSocket(host, port, localHost, localPort)

    override fun createSocket(host: InetAddress?, port: Int): Socket = delegate.createSocket(host, port)

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        delegate.createSocket(address, port, localAddress, localPort)
}
