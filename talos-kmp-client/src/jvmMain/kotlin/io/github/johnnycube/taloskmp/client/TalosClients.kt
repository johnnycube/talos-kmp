package io.github.johnnycube.taloskmp.client

import com.squareup.wire.GrpcClient
import io.github.johnnycube.taloskmp.config.TalosContext
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/** Builds [TalosClient]s on the JVM (desktop and Android). */
public object TalosClients {
    /**
     * A client for [endpoints] that trusts only [caPem] (the Talos OS CA, PEM) and presents [identity].
     *
     * @throws IllegalArgumentException when the CA or the identity cannot be read.
     */
    public fun create(
        endpoints: List<TalosEndpoint>,
        caPem: String,
        identity: TalosIdentity?,
        callTimeout: Duration = GrpcTalosClient.DEFAULT_CALL_TIMEOUT,
        connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
    ): TalosClient {
        require(endpoints.isNotEmpty()) { "at least one Talos endpoint is required" }
        val tls = TalosTls(caPem, identity)
        val http = OkHttpClient.Builder()
            .sslSocketFactory(tls.socketFactory, tls.trustManager)
            // gRPC needs HTTP/2; OkHttp requires HTTP/1.1 in the list, ALPN picks h2 with Talos.
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(connectTimeout.toJavaDuration())
            .readTimeout(callTimeout.toJavaDuration())
            .writeTimeout(callTimeout.toJavaDuration())
            .callTimeout(callTimeout.inWholeMilliseconds + connectTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
        val clients = endpoints.map { endpoint ->
            endpoint to GrpcClient.Builder().client(http).baseUrl(endpoint.baseUrl).minMessageToCompress(Long.MAX_VALUE).build()
        }
        return GrpcTalosClient(clients, callTimeout) {
            http.dispatcher.executorService.shutdown()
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
