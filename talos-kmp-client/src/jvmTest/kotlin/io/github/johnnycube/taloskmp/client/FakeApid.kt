package io.github.johnnycube.taloskmp.client

import com.squareup.wire.Message
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers.Companion.headersOf
import okhttp3.Protocol
import okio.Buffer
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider
import java.net.Socket
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager

/**
 * A gRPC server over HTTP/2 and TLS with an Ed25519 key that requires a client certificate from the test CA, like
 * apid. Answers per full method name ("/machine.MachineService/Version").
 */
internal class FakeApid(pki: TestPki, clientCa: TestPki = pki) : AutoCloseable {
    private val handlers = mutableMapOf<String, (RecordedRequest) -> MockResponse>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val server = MockWebServer()

    init {
        // All Bouncy Castle on the server side, key and crypto: it stands in for Go's TLS in apid. The client under test
        // runs with the platform crypto, as in production.
        val jsse = BouncyCastleJsseProvider(org.bouncycastle.jce.provider.BouncyCastleProvider())
        val (keys, certificate) = pki.server()
        // The key object goes to the handshake as is: a key store would re-encode it and hand back the JDK's key.
        val keyManagers = arrayOf(ServerKeyManager(keys.private, arrayOf(certificate, pki.ca)))
        val trustStore = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("ca", clientCa.ca)
        }
        val trustManagers = TrustManagerFactory.getInstance("PKIX", jsse).apply { init(trustStore) }.trustManagers
        val context = SSLContext.getInstance("TLSv1.3", jsse).apply { init(keyManagers, trustManagers, SecureRandom()) }
        server.useHttps(context.socketFactory)
        server.requireClientAuth()
        server.protocols = listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val handler = handlers[request.url.encodedPath] ?: return status(12, "unimplemented")
                return handler(request)
            }
        }
        server.start()
    }

    val endpoint: TalosEndpoint get() = TalosEndpoint("127.0.0.1", server.port)

    fun on(method: String, handler: (RecordedRequest) -> MockResponse) {
        handlers[method] = handler
    }

    fun answer(method: String, vararg messages: Message<*, *>) = on(method) { ok(*messages) }

    override fun close() = server.close()

    private class ServerKeyManager(
        private val key: PrivateKey,
        private val chain: Array<X509Certificate>,
    ) : X509ExtendedKeyManager() {
        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = "server"

        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = "server"

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf("server")

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null

        override fun getCertificateChain(alias: String?) = chain.clone()

        override fun getPrivateKey(alias: String?) = key
    }

    companion object {
        fun ok(vararg messages: Message<*, *>): MockResponse {
            val body = Buffer()
            for (message in messages) {
                val bytes = message.encode()
                body.writeByte(0).writeInt(bytes.size).write(bytes)
            }
            return MockResponse.Builder()
                .addHeader("content-type", "application/grpc")
                .body(body)
                .trailers(headersOf("grpc-status", "0"))
                .build()
        }

        fun status(code: Int, message: String): MockResponse = MockResponse.Builder()
            .addHeader("content-type", "application/grpc")
            .body(Buffer())
            .trailers(headersOf("grpc-status", code.toString(), "grpc-message", message))
            .build()
    }
}
