package io.github.johnnycube.taloskmp.client

import com.squareup.wire.GrpcClient
import io.github.johnnycube.taloskmp.config.TalosContext
import okhttp3.ConnectionSpec
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.TlsVersion
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/** Builds [TalosClient]s on the JVM (desktop and Android). */
public object TalosClients {
    /**
     * A client for [endpoints] that trusts only [caPem] (the Talos OS CA, PEM) and presents [identity].
     *
     * Blocks the calling thread for a moment: it parses the certificates and the key and sets up TLS. Call it off the
     * UI thread. It opens no connection; the first call does.
     *
     * The client speaks TLS 1.3 alone, as apid does: an endpoint that does not fails the call with
     * [TalosException.TlsVersionUnsupported].
     *
     * Its transports send only the methods the client reads with, and the two writes only from its writer: any other
     * request is refused before it leaves, a fault of the library that a call reports as a [TalosFenceRefusedException]
     * (an `IllegalStateException`), with nothing sent. A write's `OutgoingWrite.trust` names [caPem]'s certificates.
     *
     * Closing the client ends its log streams and its connections: [AutoCloseable.close] returns at once, and every
     * connection is closed within moments, with a TLS close_notify. Bouncy Castle's TLS logs through
     * `java.util.logging` (on Android to logcat); on the JVM a close leaves nothing there, tested. It may log a warning
     * for a handshake still running at the close, and for a connection that has not closed itself two seconds after
     * the close and is closed outright. On Android this is not checked here: check it in the app, on a device.
     *
     * The client follows the system's proxy settings, as `talosctl` follows `HTTPS_PROXY`: Java's default
     * `ProxySelector` as it is when the client is built, which on Android is the proxy of the network (a Wi-Fi proxy,
     * or the local proxy Android runs for a PAC file). An HTTP proxy gets a CONNECT request with the endpoint's host
     * and port, OkHttp's `Host`, `Proxy-Connection` and `User-Agent` lines and nothing else, and resolves the host
     * itself; the TLS connection runs through the tunnel and ends at apid, so the proxy sees neither a request nor
     * the client certificate (TLS 1.3 encrypts it). A proxy that asks for credentials, or refuses the tunnel, makes the endpoint
     * [TalosException.Unavailable], with nothing sent; the client has no proxy credentials and asks for none. A SOCKS
     * proxy the selector names is followed too: OkHttp connects through it, and the TLS connection again ends at apid.
     *
     * The client pings every connection that lives that long every six minutes (HTTP/2 keepalive) and fails the calls
     * on one that does not answer: a connection that died without a word ends its followed streams within about 12
     * minutes, and its socket is closed with it.
     *
     * @param endpoints the addresses of the cluster's apid, tried in this order from the one that answered last.
     * @param identity the client certificate to present; null presents none, which Talos refuses. It is read here and
     *   not kept: a [TalosIdentity.Pem] made from bytes may be overwritten once this has returned.
     * @param configure the settings, see [TalosClientConfig]; without it each has its default.
     * @throws IllegalArgumentException when there is no endpoint, a setting is out of its range, a `connectTimeout`
     *   that was set is not below `callTimeout`, or the CA or the identity cannot be read.
     */
    public fun create(
        endpoints: List<TalosEndpoint>,
        caPem: String,
        identity: TalosIdentity?,
        configure: TalosClientConfig.() -> Unit = {},
    ): TalosClient {
        val config = TalosClientConfig().apply(configure).complete()
        return create(endpoints, caPem, identity, config.callTimeout, config.connectTimeout, config.maxLogStreams, KEEPALIVE)
    }

    /**
     * [create] with another interval for the keepalive pings, null for none, another time before a socket that did
     * not close is closed outright, a network interceptor after the one that marks a request as reached, and a look at
     * the connections: what the tests need.
     */
    internal fun create(
        endpoints: List<TalosEndpoint>,
        caPem: String,
        identity: TalosIdentity?,
        callTimeout: Duration,
        connectTimeout: Duration,
        maxLogStreams: Int,
        keepalive: Duration?,
        closeGrace: Duration = ClientSockets.CLOSE_GRACE,
        afterReached: Interceptor? = null,
        inspect: (OkHttpClient, ClientSockets) -> Unit = { _, _ -> },
    ): TalosClient {
        require(endpoints.isNotEmpty()) { "at least one Talos endpoint is required" }
        val tls = TalosTls(caPem, identity)
        val sockets = ClientSockets(tls.socketFactory, handshakeTimeout = connectTimeout, closeGrace = closeGrace)
        val http = OkHttpClient.Builder()
            .sslSocketFactory(sockets, tls.trustManager)
            // OkHttp's hostname check, which throws a failure of its own for a name the certificate lacks.
            .hostnameVerifier(TalosTls.HOSTNAME_VERIFIER)
            // TLS 1.3 only, as the sockets already are: OkHttp's default spec would also allow TLS 1.2.
            .connectionSpecs(listOf(TLS_13))
            .eventListener(NeutralConnects)
            // As many reads of one endpoint at a time as OkHttp runs for all of them, 64, not five: every read of every node
            // goes to one endpoint, and the time a call waits in OkHttp's queue is part of its timeout, so a few nodes that do
            // not answer would let the calls for the others fail. HTTP/2 carries them on one connection.
            .dispatcher(Dispatcher().apply { maxRequestsPerHost = maxRequests })
            // The path allow-list, first of all interceptors so a refused request goes nowhere: a read method of the
            // client, or a write method with the write gate that only GrpcTalosClient's write attaches. The gate is
            // taken off here and never leaves. The streams' client below is built from this one and keeps it. A gRPC
            // request has neither a query nor a fragment: one with either is refused whatever its path, so nothing
            // rides along behind a read method.
            .addInterceptor { chain ->
                val request = chain.request()
                ThreadNames.hide(request.url.host, ThreadNames.CALL)
                val gate = request.header(WRITE_GATE_HEADER)
                val url = request.url
                if (url.encodedQuery != null || url.encodedFragment != null || !admits(url.encodedPath, gate)) {
                    val target =
                        url.encodedPath + url.encodedQuery?.let { "?$it" }.orEmpty() + url.encodedFragment?.let { "#$it" }.orEmpty()
                    throw PathRefusedException(target)
                }
                chain.proceed(if (gate == null) request else request.newBuilder().removeHeader(WRITE_GATE_HEADER).build())
            }
            .addInterceptor(CheckedAnswers)
            // A handshake refused for its version becomes a failure of its own, see TalosException.TlsVersionUnsupported,
            // and so does a certificate that does not name the host, see TalosException.ServerNameMismatch: both only
            // for a call that did not reach its request.
            // A call that failed before its request could go out says so: only then may a write move on to the next
            // endpoint. OkHttp runs the network interceptors once the connection and its TLS handshake are up, right
            // before it writes the request; a call that never got there sent nothing.
            // A request goes out once at most, for every call: OkHttp sends one again on its own for a redirect, an
            // HTTP 503 with "Retry-After: 0", a 421 or a connection it may retry on. Redirects and retries are off
            // below, and the network interceptor fails a second pass of the same call before it reaches the wire, so
            // a write is never sent twice and a call that tried is a failure, never a second answer.
            .addInterceptor { chain ->
                val reached = RequestReached()
                try {
                    chain.proceed(chain.request().newBuilder().tag(RequestReached::class.java, reached).build())
                } catch (e: IOException) {
                    // Each of the three says that nothing was sent, so each holds only before the request was reached.
                    // A version alert after it (one the peer sends at any time, or a cause wrapped in another failure)
                    // is what any failure after sending is: for a write an unknown outcome, never a move to the next
                    // endpoint.
                    if (!reached.value) {
                        if (TalosTls.isVersionRefused(e)) throw TlsVersionRefusedException(e)
                        // Checked after the handshake, before the request: nothing was sent.
                        TalosTls.hostNotNamed(e)?.let { throw ServerNameRefusedException(it.certificateNames, e) }
                        throw RequestNotSentException(e)
                    }
                    throw e
                }
            }
            .addNetworkInterceptor { chain ->
                val reached = chain.request().tag(RequestReached::class.java)
                if (reached != null) {
                    if (reached.value) throw IOException("the request would go out a second time; it was not sent again")
                    // Before the request is written, never after: a failure while writing it may have sent part or all.
                    reached.value = true
                }
                chain.proceed(chain.request())
            }
            .apply { afterReached?.let { addNetworkInterceptor(it) } }
            // No proxySelector: OkHttp's default, the system's proxy settings (see the KDoc of create), is deliberate.
            // gRPC needs HTTP/2; OkHttp requires HTTP/1.1 in the list, ALPN picks h2 with Talos.
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(connectTimeout.toJavaDuration())
            .readTimeout(callTimeout.toJavaDuration())
            .writeTimeout(callTimeout.toJavaDuration())
            .callTimeout(callTimeout.inWholeMilliseconds + connectTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            // gRPC has no redirects; one followed would send the request again, to wherever it points.
            .followRedirects(false)
            .followSslRedirects(false)
            // An HTTP/2 ping on every connection that lives that long, which in practice is one with a followed
            // stream. A ping without an answer by the time the next one is due fails the connection and with it
            // the streams on it: that is how a connection that died without a word is noticed at all.
            .pingInterval((keepalive ?: Duration.ZERO).toJavaDuration())
            .build()
        inspect(http, sockets)
        // A followed log may be quiet for hours, and the node sends the response headers only with the first
        // message: neither a read timeout nor OkHttp's call timeout (which runs until the headers) fits. A stream
        // also keeps its place in the dispatcher for as long as it runs, so the streams get a dispatcher of their
        // own: with the shared one, 64 of them would hold up every other call.
        // The client itself lets only maxLogStreams run; a limit here would queue calls where a collector that
        // leaves cannot take them out again.
        // The writes run here too, for the same reason and one more: a write's SendCheck is asked right before the
        // call is handed over, and a write queued behind the reads on the shared dispatcher would leave seconds
        // after its check said yes. Here no call waits for a place.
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
            CheckedGrpcClient(GrpcClient.Builder().client(client).baseUrl(endpoint.baseUrl).minMessageToCompress(Long.MAX_VALUE).build())
        val transports = endpoints.map {
            TalosTransport(it, calls = grpc(http, it), streams = grpc(streamHttp, it)).apply {
                guarded = true
                trust = tls.trust
            }
        }
        return GrpcTalosClient(transports, callTimeout, maxLogStreams) {
            // The streams are cancelled by now. Every connection, idle or still held by a cancelled call, ends from
            // its own reader thread, see ClientSockets; once they are closed and their calls let go of them, the pool
            // lets go of them too. (The pool's evictAll alone closes only idle connections, and from this thread.)
            sockets.close(settle = {
                http.connectionPool.evictAll()
                http.connectionPool.connectionCount() == 0
            })
            http.dispatcher.executorService.shutdown()
            streamDispatcher.executorService.shutdown()
        }
    }

    /**
     * A client for a talosconfig context: [create] with its endpoints, CA and key and certificate.
     *
     * @param configure the settings, as for [create].
     * @throws IllegalArgumentException when the context lacks endpoints, the CA or the credentials, and as [create].
     */
    public fun fromContext(context: TalosContext, configure: TalosClientConfig.() -> Unit = {}): TalosClient {
        require(context.endpoints.isNotEmpty()) { "talosconfig context \"${context.name}\" has no endpoints" }
        val ca = requireNotNull(context.caPem) { "talosconfig context \"${context.name}\" has no CA" }
        val certificate = requireNotNull(context.certificatePem) { "talosconfig context \"${context.name}\" has no client certificate" }
        val key = requireNotNull(context.privateKeyPem) { "talosconfig context \"${context.name}\" has no client key" }
        return create(context.endpoints.map(TalosEndpoint::parse), ca, TalosIdentity.Pem(certificate, key), configure)
    }

    private val TLS_13: ConnectionSpec = ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS)
        .tlsVersions(TlsVersion.TLS_1_3)
        .cipherSuites(*TalosTls.CIPHER_SUITES.toTypedArray())
        .build()

    /**
     * Six minutes between keepalive pings, and not less: apid runs gRPC's default policy, which takes pings that
     * come more often than every five minutes for an attack and closes the connection. Measured against Talos
     * v1.14.7: with a ping every 10 seconds a quiet followed stream was reset after 42 seconds; with one every six
     * minutes quiet streams stayed open for the 26 minutes of the test and the other calls went on working. When
     * the node was then frozen, the streams failed 570 seconds later, where a client without pings still waited
     * after 13 minutes. A dead connection is noticed between one and two intervals after it died.
     */
    private val KEEPALIVE: Duration = Duration.parse("6m")
}

/** Set when a call reached the point where OkHttp writes its request. */
private class RequestReached {
    @Volatile
    var value: Boolean = false
}
