package io.github.johnnycube.taloskmp.client

import com.squareup.wire.Message
import cosi.resource.GetRequest
import cosi.resource.GetResponse
import cosi.resource.ListRequest
import cosi.resource.ListResponse
import cosi.resource.Resource
import cosi.resource.Spec
import dev.talos.api.machine.Reboot
import dev.talos.api.machine.RebootRequest
import dev.talos.api.machine.RebootResponse
import dev.talos.api.machine.Shutdown
import dev.talos.api.machine.ShutdownRequest
import dev.talos.api.machine.ShutdownResponse
import dev.talos.api.machine.Upgrade
import dev.talos.api.machine.UpgradeRequest
import dev.talos.api.machine.UpgradeResponse
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketHandler
import okhttp3.Headers.Companion.headersOf
import okhttp3.Protocol
import okio.Buffer
import okio.IOException
import okio.buffer
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ServerSocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager

/**
 * A gRPC server over HTTP/2 and TLS with an Ed25519 key that requires a client certificate from the test CA, like
 * apid. Answers per full method name ("/machine.MachineService/Version"). [protocols] restricts the TLS versions it
 * speaks, for example to `TLSv1.2` alone; by default it speaks what Bouncy Castle's "TLSv1.3" context enables. Its
 * certificate names [serverIp] and the DNS names [serverDns], as apid's names the node's addresses and `certSANs`.
 */
internal class FakeApid(
    pki: TestPki,
    clientCa: TestPki = pki,
    protocols: List<String>? = null,
    serverIp: String? = "127.0.0.1",
    serverDns: List<String> = emptyList(),
) : AutoCloseable {
    private val handlers = mutableMapOf<String, (RecordedRequest) -> MockResponse>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val accepted = CopyOnWriteArrayList<Socket>()
    private val tlsSockets = CopyOnWriteArrayList<SSLSocket>()
    private val server = MockWebServer()

    init {
        // All Bouncy Castle on the server side, key and crypto: it stands in for Go's TLS in apid. The client under test
        // runs with the platform crypto, as in production.
        val jsse = BouncyCastleJsseProvider(org.bouncycastle.jce.provider.BouncyCastleProvider())
        val (keys, certificate) = pki.server(serverIp, serverDns)
        // The key object goes to the handshake as is: a key store would re-encode it and hand back the JDK's key.
        val keyManagers = arrayOf(ServerKeyManager(keys.private, arrayOf(certificate, pki.ca)))
        val trustStore = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("ca", clientCa.ca)
        }
        val trustManagers = TrustManagerFactory.getInstance("PKIX", jsse).apply { init(trustStore) }.trustManagers
        val context = SSLContext.getInstance("TLSv1.3", jsse).apply { init(keyManagers, trustManagers, SecureRandom()) }
        server.serverSocketFactory = object : ServerSocketFactory() {
            override fun createServerSocket(): ServerSocket = object : ServerSocket() {
                override fun accept(): Socket = super.accept().also { accepted += it }
            }

            override fun createServerSocket(port: Int): ServerSocket = throw UnsupportedOperationException()

            override fun createServerSocket(port: Int, backlog: Int): ServerSocket = throw UnsupportedOperationException()

            override fun createServerSocket(port: Int, backlog: Int, address: java.net.InetAddress?): ServerSocket =
                throw UnsupportedOperationException()
        }
        server.useHttps(ServerSockets(context.socketFactory, protocols, tlsSockets))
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

    /**
     * How many connections clients have open. The server closes its side when a client closes its own, so a
     * connection counts until the client has let go of it. A connection the server closed in TLS counts as closed:
     * Bouncy Castle's server leaves the socket underneath open when its answer to a client's close_notify cannot be
     * written any more, which is the case when the client closed at once, as it should.
     */
    fun openConnections(): Int = accepted.count { socket ->
        !socket.isClosed && tlsSockets.none { it.isClosed && it.inetAddress == socket.inetAddress && it.port == socket.port }
    }

    /** Whether every connection was closed within [millis]. */
    fun awaitNoConnections(millis: Long = 3000): Boolean {
        val deadline = System.nanoTime() + millis * 1_000_000
        while (openConnections() > 0) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(10)
        }
        return true
    }

    fun on(method: String, handler: (RecordedRequest) -> MockResponse) {
        handlers[method] = handler
    }

    fun answer(method: String, vararg messages: Message<*, *>) = on(method) { ok(*messages) }

    /**
     * Answers [method] with a stream the test drives. Every call gets its own [FakeStream], in the order of the
     * calls; [status] and [message] are the trailers each sends when it ends. apid sends the response headers of a
     * stream with its first message: [headersDelayMillis] holds them back like that.
     */
    fun stream(method: String, status: Int = 0, message: String? = null, headersDelayMillis: Long = 0): FakeStreams {
        val streams = FakeStreams()
        on(method) {
            val trailers = when (message) {
                null -> headersOf("grpc-status", "$status")
                else -> headersOf("grpc-status", "$status", "grpc-message", message)
            }
            MockResponse.Builder()
                .addHeader("content-type", "application/grpc")
                .socketHandler(streams.open())
                // A response without a body says "Content-Length: 0"; this one has a body of unknown length.
                .removeHeader("Content-Length")
                .headersDelay(headersDelayMillis, TimeUnit.MILLISECONDS)
                .trailers(trailers)
                .build()
        }
        return streams
    }

    /**
     * Answers the COSI `Get` and `List` calls from [state] as apid does: by namespace, type and id of the request, with
     * Talos's status for an unknown type, a missing resource and a type the role may not read.
     */
    fun cosi(state: FakeCosiState) {
        on("/cosi.resource.State/Get") { request ->
            val sent = GetRequest.ADAPTER.decode(grpcBody(request))
            state.refusal(sent.namespace, sent.type) ?: state.find(sent.namespace, sent.type, sent.id)
                ?.let { ok(GetResponse(it)) }
                ?: status(5, "resource ${sent.type}(${sent.namespace}/${sent.id}@undefined) doesn't exist")
        }
        on("/cosi.resource.State/List") { request ->
            val sent = ListRequest.ADAPTER.decode(grpcBody(request))
            state.refusal(sent.namespace, sent.type)
                ?: ok(*state.all(sent.namespace, sent.type).map { ListResponse(it) }.toTypedArray())
        }
    }

    /**
     * Answers the writes Reboot, Shutdown and Upgrade from [writes] as a Talos node does: by the role in the client
     * certificate, with `FAILED_PRECONDITION` in container mode, and otherwise with a new actor id.
     */
    fun writes(writes: FakeWrites) {
        on(FakeWrites.REBOOT) { writes.answer(it, FakeWrites.REBOOT, RebootRequest.ADAPTER.decode(grpcBody(it))) }
        on(FakeWrites.SHUTDOWN) { writes.answer(it, FakeWrites.SHUTDOWN, ShutdownRequest.ADAPTER.decode(grpcBody(it))) }
        on(FakeWrites.UPGRADE) { writes.answer(it, FakeWrites.UPGRADE, UpgradeRequest.ADAPTER.decode(grpcBody(it))) }
    }

    override fun close() {
        server.close()
        accepted.forEach { it.close() }
    }

    /** The server's TLS sockets: restricted to [protocols] when given, and remembered for [openConnections]. */
    private class ServerSockets(
        private val delegate: SSLSocketFactory,
        private val protocols: List<String>?,
        private val created: MutableList<SSLSocket>,
    ) : SSLSocketFactory() {
        override fun createSocket(socket: Socket, host: String?, port: Int, autoClose: Boolean): Socket =
            (delegate.createSocket(socket, host, port, autoClose) as SSLSocket).also { tls ->
                if (protocols != null) tls.enabledProtocols = protocols.toTypedArray()
                created += tls
            }

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(host: String?, port: Int): Socket = throw UnsupportedOperationException()

        override fun createSocket(host: String?, port: Int, localHost: java.net.InetAddress?, localPort: Int): Socket =
            throw UnsupportedOperationException()

        override fun createSocket(host: java.net.InetAddress?, port: Int): Socket = throw UnsupportedOperationException()

        override fun createSocket(address: java.net.InetAddress?, port: Int, localAddress: java.net.InetAddress?, localPort: Int): Socket =
            throw UnsupportedOperationException()
    }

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

        /** The message of a unary gRPC request: its body without the five bytes of the frame header. */
        fun grpcBody(request: RecordedRequest): ByteArray = request.body!!.toByteArray().drop(5).toByteArray()

        fun status(code: Int, message: String): MockResponse = MockResponse.Builder()
            .addHeader("content-type", "application/grpc")
            .body(Buffer())
            .trailers(headersOf("grpc-status", code.toString(), "grpc-message", message))
            .build()
    }
}

/** The streams of one method, in the order the calls arrived. */
internal class FakeStreams {
    private val opened = LinkedBlockingQueue<FakeStream>()

    fun open(): FakeStream = FakeStream().also { opened += it }

    /** The stream of the next call, waiting for the call to arrive. */
    fun next(): FakeStream = checkNotNull(opened.poll(10, TimeUnit.SECONDS)) { "no call arrived" }

    /** Whether a call arrives within [millis]. */
    fun arrives(millis: Long): Boolean = opened.poll(millis, TimeUnit.MILLISECONDS)?.also { opened += it } != null
}

/**
 * One response stream, as apid keeps one open for a followed log: the response headers are out, messages go out when
 * the test says so, and the test sees the client leave (it resets the HTTP/2 stream when its call is cancelled).
 */
internal class FakeStream : SocketHandler {
    private sealed interface Step {
        class Send(val frames: Buffer, val written: CountDownLatch) : Step

        data object End : Step

        data object Break : Step
    }

    private val steps = LinkedBlockingQueue<Step>()
    private val clientGone = CountDownLatch(1)

    @Volatile
    private var over = false

    /** Sends the messages in one write and returns when the server has written them. False when it could not. */
    fun send(vararg messages: Message<*, *>): Boolean {
        val frames = Buffer()
        for (message in messages) {
            val bytes = message.encode()
            frames.writeByte(0).writeInt(bytes.size).write(bytes)
        }
        val written = CountDownLatch(1)
        steps += Step.Send(frames, written)
        repeat(500) {
            if (written.await(20, TimeUnit.MILLISECONDS)) return true
            if (over) return false
        }
        return false
    }

    /** Ends the stream with its trailers. */
    fun end() {
        steps += Step.End
    }

    /** Resets the stream without trailers, as a connection that breaks does. */
    fun breakOff() {
        steps += Step.Break
    }

    /** Whether the client reset the stream within [seconds]. */
    fun awaitClientGone(seconds: Long = 5): Boolean = clientGone.await(seconds, TimeUnit.SECONDS)

    override fun handle(socket: okio.Socket) {
        val sink = socket.sink.buffer()
        try {
            while (true) {
                when (val step = steps.poll(20, TimeUnit.MILLISECONDS)) {
                    // Flushing fails once the client has reset the stream.
                    null -> sink.flush()
                    is Step.Send -> {
                        sink.write(step.frames, step.frames.size)
                        sink.flush()
                        step.written.countDown()
                    }
                    Step.End -> {
                        sink.close()
                        return
                    }
                    Step.Break -> {
                        socket.cancel()
                        return
                    }
                }
            }
        } catch (_: IOException) {
            clientGone.countDown()
        } finally {
            over = true
        }
    }
}

/**
 * The resources a [FakeApid] serves through COSI, and the types it knows: those of its resources, the resource
 * definitions, and [known]. A type of [sensitive] is refused as Talos refuses a secret to `os:reader`; an unknown
 * type as apid refuses one, with `PERMISSION_DENIED`.
 */
internal class FakeCosiState(
    private val resources: List<Resource>,
    private val known: Set<String> = emptySet(),
    private val sensitive: Set<String> = emptySet(),
) {
    private fun types(): Set<String> = resources.mapNotNull { it.metadata?.type }.toSet() + known

    private val definitions: List<Resource>
        get() = types().map { type -> resource("meta", DEFINITION_TYPE, type.lowercase(), ByteArray(0), "type: $type\n") }

    fun refusal(namespace: String, type: String): MockResponse? = when {
        type in sensitive -> FakeApid.status(7, "not authorized")
        // apid's answer to a type it does not know, for Get and List.
        // apid's access policy finds the definition by the type in lower case; the state below matches the exact case.
        type != DEFINITION_TYPE && types().none { it.lowercase() == type.lowercase() } ->
            FakeApid.status(7, "resource type \"$type\" is not supported")
        else -> null
    }

    fun find(namespace: String, type: String, id: String): Resource? = all(namespace, type).firstOrNull { it.metadata?.id == id }

    fun all(namespace: String, type: String): List<Resource> =
        (resources + definitions).filter { it.metadata?.namespace == namespace && it.metadata?.type == type }

    companion object {
        const val DEFINITION_TYPE = "ResourceDefinitions.meta.cosi.dev"

        /** A resource as apid sends it: the spec in protobuf and in YAML. */
        fun resource(namespace: String, type: String, id: String, spec: ByteArray, yaml: String = "") = Resource(
            cosi.resource.Metadata(namespace = namespace, type = type, id = id, version = "1", owner = "test", phase = "running"),
            Spec(proto_spec = okio.ByteString.of(*spec), yaml_spec = yaml),
        )

        fun resource(namespace: String, type: String, id: String, spec: Message<*, *>, yaml: String = "") =
            resource(namespace, type, id, spec.encode(), yaml)
    }
}

/**
 * The writes a [FakeApid] answers, as a Talos node of 1.12 to 1.14 and v1.15.0-rc.0 does
 * (`internal/app/machined/pkg/system/services/machined.go` and the handlers in
 * `internal/app/machined/internal/server/v1alpha1/v1alpha1_server.go`):
 *
 * - by the roles in the organizations of the client certificate: Reboot and Shutdown for `os:admin` and `os:operator`,
 *   Upgrade for `os:admin` alone; any other role is `PERMISSION_DENIED` "not authorized", before anything happens;
 * - with [containerMode], as a node in docker: `FAILED_PRECONDITION` "method is not supported in container mode";
 * - otherwise accepted, with a new actor id, and for Upgrade the ack "Upgrade request received".
 *
 * [received] holds each request that passed the role check, with the node it named.
 */
internal class FakeWrites(private val containerMode: Boolean = false) {
    data class Received(val method: String, val node: String?, val request: Message<*, *>, val actorId: String?)

    val received = CopyOnWriteArrayList<Received>()

    fun answer(call: RecordedRequest, method: String, request: Message<*, *>): MockResponse {
        if (roles(call).none { it in ALLOWED.getValue(method) }) return FakeApid.status(7, "not authorized")
        if (containerMode) {
            received += Received(method, call.headers["node"], request, null)
            return FakeApid.status(9, "method is not supported in container mode")
        }
        val actorId = java.util.UUID.randomUUID().toString()
        received += Received(method, call.headers["node"], request, actorId)
        return when (method) {
            REBOOT -> FakeApid.ok(RebootResponse(listOf(Reboot(actor_id = actorId))))
            SHUTDOWN -> FakeApid.ok(ShutdownResponse(listOf(Shutdown(actor_id = actorId))))
            else -> FakeApid.ok(UpgradeResponse(listOf(Upgrade(ack = "Upgrade request received", actor_id = actorId))))
        }
    }

    /** The organizations of the client certificate: Talos's roles. */
    private fun roles(call: RecordedRequest): Set<String> {
        val certificate = call.handshake!!.peerCertificates.first() as X509Certificate
        return org.bouncycastle.asn1.x500.X500Name(certificate.subjectX500Principal.name)
            .getRDNs(org.bouncycastle.asn1.x500.style.BCStyle.O)
            .flatMap { rdn -> rdn.typesAndValues.map { it.value.toString() } }
            .toSet()
    }

    companion object {
        const val REBOOT = "/machine.MachineService/Reboot"
        const val SHUTDOWN = "/machine.MachineService/Shutdown"
        const val UPGRADE = "/machine.MachineService/Upgrade"

        private val ALLOWED = mapOf(
            REBOOT to setOf("os:admin", "os:operator"),
            SHUTDOWN to setOf("os:admin", "os:operator"),
            UPGRADE to setOf("os:admin"),
        )
    }
}
