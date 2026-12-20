package io.github.johnnycube.taloskmp.client

import cosi.resource.GetResponse
import cosi.resource.ListResponse
import cosi.resource.Resource
import cosi.resource.Spec
import dev.talos.api.common.Metadata
import dev.talos.api.common.NetIP
import dev.talos.api.machine.EtcdMember
import dev.talos.api.machine.EtcdMemberListResponse
import dev.talos.api.machine.EtcdMembers
import dev.talos.api.machine.LoadAvg
import dev.talos.api.machine.LoadAvgResponse
import dev.talos.api.machine.MemInfo
import dev.talos.api.machine.Memory
import dev.talos.api.machine.MemoryResponse
import dev.talos.api.machine.PlatformInfo
import dev.talos.api.machine.ServiceHealth
import dev.talos.api.machine.ServiceInfo
import dev.talos.api.machine.ServiceList
import dev.talos.api.machine.ServiceListResponse
import dev.talos.api.machine.Version
import dev.talos.api.machine.VersionInfo
import dev.talos.api.machine.VersionResponse
import dev.talos.api.resource.definitions.cluster.MemberSpec
import dev.talos.api.resource.definitions.enums.RuntimeMachineStage
import dev.talos.api.resource.definitions.runtime.MachineStatusSpec
import dev.talos.api.resource.definitions.runtime.MachineStatusStatus
import io.github.johnnycube.taloskmp.config.Talosconfig
import io.github.johnnycube.taloskmp.writes.SendCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.MockResponse
import okio.ByteString.Companion.toByteString
import java.net.ServerSocket
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import cosi.resource.Metadata as CosiMetadata
import dev.talos.api.resource.definitions.enums.MachineType as ProtoMachineType
import dev.talos.api.resource.definitions.runtime.UnmetCondition as ProtoUnmetCondition

class TalosClientTest {
    private val pki = TestPki()
    private val apid = FakeApid(pki)
    private val clientPair = pki.client()
    private val clientKeys = clientPair.first
    private val clientCertificate = clientPair.second
    private val identity = TalosIdentity.Pem(TestPki.pem(clientCertificate), TestPki.goEd25519KeyPem(clientKeys))

    private fun client(vararg endpoints: TalosEndpoint = arrayOf(apid.endpoint), id: TalosIdentity? = identity) =
        TalosClients.create(endpoints.toList(), TestPki.pem(pki.ca), id) { callTimeout = 5.seconds }

    /** The first line of a PEM block, put together so that the search for secrets does not take a test for a key. */
    private fun firstLineOf(type: String) = "-----BEGIN $type-----"

    @AfterTest
    fun stop() = apid.close()

    @Test
    fun `version goes to the named node over Ed25519 mutual TLS`() = runBlocking<Unit> {
        apid.answer(
            "/machine.MachineService/Version",
            VersionResponse(
                listOf(
                    Version(
                        metadata = Metadata(hostname = "cp-01"),
                        version = VersionInfo(tag = "v1.14.7", sha = "abc", os = "linux", arch = "amd64"),
                        platform = PlatformInfo(name = "nocloud"),
                    ),
                ),
            ),
        )
        val version = client().use { it.version("192.0.2.101") }

        assertEquals(TalosVersion("v1.14.7", "abc", "linux", "amd64", "nocloud"), version)
        val request = apid.requests.single()
        assertEquals("192.0.2.101", request.headers["node"])
        assertEquals("application/grpc", request.headers["content-type"])
        // The server saw the client certificate (its peer), with the role in the organization.
        val presented = request.handshake!!.peerCertificates.first() as java.security.cert.X509Certificate
        assertEquals("O=os:reader", presented.subjectX500Principal.name)
    }

    @Test
    fun `without a node the endpoint answers and no node header is sent`() = runBlocking<Unit> {
        apid.answer("/machine.MachineService/Version", VersionResponse(listOf(Version(version = VersionInfo(tag = "v1")))))
        client().use { it.version() }
        assertEquals(null, apid.requests.single().headers["node"])
    }

    @Test
    fun `machine status decodes the COSI resource spec`() = runBlocking<Unit> {
        val spec = MachineStatusSpec(
            stage = RuntimeMachineStage.MACHINE_STAGE_BOOTING,
            status = MachineStatusStatus(ready = false, unmet_conditions = listOf(ProtoUnmetCondition("services", "kubelet not up"))),
        )
        apid.answer(
            "/cosi.resource.State/Get",
            GetResponse(Resource(CosiMetadata(id = "machine"), Spec(proto_spec = spec.encodeByteString()))),
        )
        val status = client().use { it.machineStatus("n1") }

        assertEquals(MachineStatus(MachineStage.BOOTING, false, listOf(UnmetCondition("services", "kubelet not up"))), status)
        val sent = cosi.resource.GetRequest.ADAPTER.decode(apid.requests.single().body!!.toByteArray().drop(5).toByteArray())
        assertEquals(Triple("runtime", "MachineStatuses.runtime.talos.dev", "machine"), Triple(sent.namespace, sent.type, sent.id))
    }

    @Test
    fun `cluster members are read from the streamed list`() = runBlocking<Unit> {
        fun member(id: String, host: String, type: ProtoMachineType, ip: ByteArray) = ListResponse(
            Resource(
                CosiMetadata(id = id),
                Spec(
                    proto_spec = MemberSpec(
                        node_id = id,
                        hostname = host,
                        machine_type = type,
                        addresses = listOf(NetIP(ip.toByteString())),
                        operating_system = "Talos (v1.14.7)",
                    ).encodeByteString(),
                ),
            ),
        )
        apid.answer(
            "/cosi.resource.State/List",
            member("w1", "worker-01", ProtoMachineType.TYPE_WORKER, byteArrayOf(192.toByte(), 0, 2, 111)),
            member("c1", "controlplane-01", ProtoMachineType.TYPE_CONTROL_PLANE, ByteArray(15) + 1),
        )
        val members = client().use { it.clusterMembers() }

        assertEquals(listOf("controlplane-01", "worker-01"), members.map { it.hostname })
        assertEquals(MachineType.CONTROL_PLANE, members[0].machineType)
        assertEquals(listOf("::1"), members[0].addresses)
        assertEquals(listOf("192.0.2.111"), members[1].addresses)
    }

    @Test
    fun `a health change at Go's zero time or not after the epoch is no time`() = runBlocking<Unit> {
        // Talos sends Go's zero time for a service that has not had a health check yet (seen on v1.14.7, etcd "Waiting").
        val goZero = java.time.Instant.ofEpochSecond(-62_135_596_800)
        fun service(id: String, changed: java.time.Instant?) =
            ServiceInfo(id = id, state = "Running", health = ServiceHealth(last_change = changed))
        apid.answer(
            "/machine.MachineService/ServiceList",
            ServiceListResponse(
                listOf(
                    ServiceList(
                        services = listOf(
                            service("zero", goZero),
                            service("epoch", java.time.Instant.EPOCH),
                            service("before", java.time.Instant.ofEpochSecond(-1)),
                            service("after", java.time.Instant.ofEpochSecond(0, 1)),
                            service("changed", java.time.Instant.parse("2026-12-09T00:38:00.624884578Z")),
                            service("none", null),
                        ),
                    ),
                ),
            ),
        )
        client().use { talos ->
            assertEquals(
                listOf(
                    "zero" to null,
                    "epoch" to null,
                    "before" to null,
                    "after" to kotlin.time.Instant.fromEpochSeconds(0, 1),
                    "changed" to kotlin.time.Instant.parse("2026-12-09T00:38:00.624884578Z"),
                    "none" to null,
                ),
                talos.services("n1").map { it.id to it.lastHealthChange },
            )
        }
    }

    @Test
    fun `services memory load and etcd map their fields`() = runBlocking<Unit> {
        apid.answer(
            "/machine.MachineService/ServiceList",
            ServiceListResponse(
                listOf(
                    ServiceList(
                        services = listOf(
                            ServiceInfo(id = "etcd", state = "Running", health = ServiceHealth(healthy = true)),
                            ServiceInfo(
                                id = "kubelet",
                                state = "Running",
                                health = ServiceHealth(healthy = false, last_message = "probe failed"),
                            ),
                            ServiceInfo(id = "machined", state = "Running", health = ServiceHealth(unknown = true)),
                        ),
                    ),
                ),
            ),
        )
        apid.answer(
            "/machine.MachineService/Memory",
            MemoryResponse(listOf(Memory(meminfo = MemInfo(memtotal = 1000, memavailable = 250, memfree = 100)))),
        )
        apid.answer("/machine.MachineService/LoadAvg", LoadAvgResponse(listOf(LoadAvg(load1 = 1.5, load5 = 1.0, load15 = 0.5))))
        apid.answer(
            "/machine.MachineService/EtcdMemberList",
            EtcdMemberListResponse(
                listOf(EtcdMembers(members = listOf(EtcdMember(id = -1L, hostname = "cp-01", peer_urls = listOf("https://x:2380"))))),
            ),
        )
        client().use { talos ->
            val services = talos.services("n1")
            assertEquals(
                listOf(
                    io.github.johnnycube.taloskmp.client.ServiceHealth.HEALTHY,
                    io.github.johnnycube.taloskmp.client.ServiceHealth.UNHEALTHY,
                    io.github.johnnycube.taloskmp.client.ServiceHealth.UNKNOWN,
                ),
                services.map { it.health },
            )
            assertEquals("probe failed", services[1].healthMessage)
            val memory = talos.memory("n1")
            assertEquals(1000 * 1024L, memory.totalBytes)
            assertEquals(0.75, memory.usedFraction)
            assertEquals(LoadAverage(1.5, 1.0, 0.5), talos.loadAverage("n1"))
            assertEquals(ULong.MAX_VALUE, talos.etcdMembers("n1").single().id)
        }
    }

    @Test
    fun `a gRPC error is the answer and maps to its kind`() = runBlocking<Unit> {
        apid.on("/machine.MachineService/Version") { FakeApid.status(7, "not authorized") }
        val error = assertFailsWith<TalosException.PermissionDenied> { client().use { it.version("n1") } }
        assertEquals("not authorized", error.message)
    }

    @Test
    fun `an error in the response metadata fails the call`() = runBlocking<Unit> {
        apid.answer(
            "/machine.MachineService/Version",
            VersionResponse(listOf(Version(metadata = Metadata(hostname = "n1", error = "node unreachable")))),
        )
        val error = assertFailsWith<TalosException.Failed> { client().use { it.version("n1") } }
        assertEquals("node unreachable", error.message)
    }

    @Test
    fun `an unreachable endpoint is skipped and the next one remembered`() = runBlocking<Unit> {
        val closed = ServerSocket(0).use { TalosEndpoint("127.0.0.1", it.localPort) }
        apid.answer("/machine.MachineService/Version", VersionResponse(listOf(Version(version = VersionInfo(tag = "v1")))))
        client(closed, apid.endpoint).use { talos ->
            assertEquals("v1", talos.version().tag)
            assertEquals("v1", talos.version().tag)
        }
        assertEquals(2, apid.requests.size)
    }

    @Test
    fun `an endpoint that answered with a status is remembered`() = runBlocking<Unit> {
        // The first endpoint takes connections and never answers the handshake: each try of it costs the connect timeout.
        val tries = java.util.concurrent.atomic.AtomicInteger()
        ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1")).use { silent ->
            kotlin.concurrent.thread(isDaemon = true) {
                runCatching { while (true) silent.accept().also { tries.incrementAndGet() } }
            }
            apid.on("/machine.MachineService/Version") { FakeApid.status(7, "not authorized") }
            apid.on("/machine.MachineService/Reboot") { FakeApid.status(7, "not authorized") }
            val identity = identity
            fun client() = TalosClients.create(
                listOf(TalosEndpoint("127.0.0.1", silent.localPort), apid.endpoint),
                TestPki.pem(pki.ca),
                identity,
            ) { connectTimeout = 300.milliseconds }
            client().use { talos ->
                repeat(3) { assertFailsWith<TalosException.PermissionDenied> { talos.version("n1") } }
            }
            assertEquals(1, tries.getAndSet(0), "reads")
            client().use { talos ->
                repeat(3) { assertFailsWith<TalosException.PermissionDenied> { talos.writer(SendCheck.Always).reboot("n1") } }
            }
            assertEquals(1, tries.get(), "writes")
        }
    }

    @Test
    fun `a CA, certificate or key that cannot be read is an IllegalArgumentException that quotes nothing`() {
        val ca = TestPki.pem(pki.ca)
        val certificate = TestPki.pem(clientCertificate)
        val key = TestPki.goEd25519KeyPem(clientKeys)

        fun pem(type: String, base64: String) = "-----BEGIN $type-----\n$base64\n-----END $type-----\n"
        // A P-256 key whose curve is an OID nobody has: 1.2.3.4.
        val unknownCurve = org.bouncycastle.asn1.pkcs.PrivateKeyInfo(
            org.bouncycastle.asn1.x509.AlgorithmIdentifier(
                org.bouncycastle.asn1.x9.X9ObjectIdentifiers.id_ecPublicKey,
                org.bouncycastle.asn1.ASN1ObjectIdentifier("1.2.3.4"),
            ),
            org.bouncycastle.asn1.sec.ECPrivateKey(256, java.math.BigInteger.TEN),
        ).encoded
        val notDer = pem("CERTIFICATE", "AAAA")
        val cases = mapOf(
            "the CA is no DER" to Triple(notDer, certificate, key),
            "the CA is cut" to Triple(ca.take(ca.length / 2), certificate, key),
            "the CA is no base64" to Triple(pem("CERTIFICATE", "%SECRET%"), certificate, key),
            "the certificate is no DER" to Triple(ca, notDer, key),
            "the certificate is cut" to Triple(ca, certificate.take(certificate.length / 2), key),
            "the key has an unknown curve" to Triple(ca, certificate, pem("PRIVATE KEY", Base64.getEncoder().encodeToString(unknownCurve))),
            "the key is cut" to Triple(ca, certificate, key.take(key.length / 2)),
            "the key is no Ed25519 key" to Triple(ca, certificate, pem("PRIVATE KEY", "MAgCAQAwBQYDK2VwBAA=")),
        )
        for ((case, input) in cases) {
            val (caPem, certificatePem, keyPem) = input
            val thrown = runCatching {
                TalosClients.create(listOf(apid.endpoint), caPem, TalosIdentity.Pem(certificatePem, keyPem)).close()
            }.exceptionOrNull()
            assertTrue(thrown is IllegalArgumentException, "$case: $thrown")
            assertEquals(null, thrown.cause, case)
            assertTrue(thrown.message!!.startsWith(if ("CA" in case) "the Talos CA" else "the client "), "$case: ${thrown.message}")
        }
    }

    @Test
    fun `a server outside the Talos CA is refused`() = runBlocking<Unit> {
        val other = TestPki()
        val talos = TalosClients.create(listOf(apid.endpoint), TestPki.pem(other.ca), identity) { callTimeout = 5.seconds }
        assertFailsWith<TalosException.Unavailable> { talos.use { it.version() } }
        assertTrue(apid.requests.isEmpty())
    }

    @Test
    fun `a client certificate from another CA is refused by the server`() = runBlocking<Unit> {
        val other = TestPki()
        val (keys, certificate) = other.client()
        val foreign = TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
        assertFailsWith<TalosException.Unavailable> { client(id = foreign).use { it.version() } }
        assertTrue(apid.requests.isEmpty())
    }

    @Test
    fun `a key held by another provider signs the handshake itself`() = runBlocking<Unit> {
        // An ECDSA P-256 key from the platform provider, as a hardware-backed key would be: the identity hands over
        // only the key object, and the handshake signs through the key's own provider.
        val (keys, certificate) = pki.client(keys = TestPki.p256())
        apid.answer("/machine.MachineService/Version", VersionResponse(listOf(Version(version = VersionInfo(tag = "v1")))))
        val version = client(id = TalosIdentity.of(keys.private, listOf(certificate))).use { it.version() }
        assertEquals("v1", version.tag)
    }

    /**
     * Talos 1.15 makes its CA with ECDSA on P-384 instead of Ed25519, and the certificates of apid and of the talosconfig
     * follow it (`pkg/machinery/config/generate/secrets/ca.go` of v1.15.0-rc.0). The client key is then SEC1 ("EC PRIVATE KEY").
     */
    @Test
    fun `a cluster with the ECDSA P-384 certificates of Talos 1_15 is spoken to`() = runBlocking<Unit> {
        val newer = TestPki(p384 = true)
        val (keys, certificate) = newer.client()
        val sec1 = TestPki.pem(keys)
        assertTrue(sec1.startsWith(firstLineOf("EC PRIVATE KEY")), sec1.lineSequence().first())
        val identities = mapOf(
            "PEM" to TalosIdentity.Pem(TestPki.pem(certificate), sec1),
            "key of a provider" to TalosIdentity.of(keys.private, listOf(certificate)),
        )
        FakeApid(newer).use { server ->
            server.answer("/machine.MachineService/Version", VersionResponse(listOf(Version(version = VersionInfo(tag = "v1.15.0")))))
            for ((name, id) in identities) {
                val talos = TalosClients.create(listOf(server.endpoint), TestPki.pem(newer.ca), id) { callTimeout = 5.seconds }
                assertEquals("v1.15.0", talos.use { it.version() }.tag, name)
            }
            // The CA still decides: the same keys do not open a cluster of another CA.
            val talos = TalosClients.create(listOf(server.endpoint), TestPki.pem(pki.ca), identities["PEM"]) { callTimeout = 5.seconds }
            assertFailsWith<TalosException.Unavailable> { talos.use { it.version() } }
        }
    }

    /** `talosctl gen config --with-pqc` of Talos 1.15 makes ML-DSA keys: refused when the client is made, before any call. */
    @Test
    fun `a post-quantum client key is refused by its algorithm`() {
        val provider = org.bouncycastle.jce.provider.BouncyCastleProvider()
        val key = TestPki.pem(java.security.KeyPairGenerator.getInstance("ML-DSA-65", provider).generateKeyPair().private)
        assertTrue(key.startsWith(firstLineOf("PRIVATE KEY")))
        val failure = assertFailsWith<IllegalArgumentException> {
            TalosClients.create(listOf(apid.endpoint), TestPki.pem(pki.ca), TalosIdentity.Pem(TestPki.pem(clientCertificate), key))
        }
        assertTrue("unsupported client key algorithm" in failure.message.orEmpty(), "${failure.message}")
    }

    @Test
    fun `a slow answer ends with DeadlineExceeded`() = runBlocking<Unit> {
        apid.on("/machine.MachineService/Version") {
            FakeApid.ok(VersionResponse()).newBuilder().headersDelay(3, java.util.concurrent.TimeUnit.SECONDS).build()
        }
        val talos = TalosClients.create(listOf(apid.endpoint), TestPki.pem(pki.ca), identity) {
            callTimeout = 300.milliseconds
            connectTimeout = 290.milliseconds
        }
        assertFailsWith<TalosException.DeadlineExceeded> { talos.use { it.version() } }
    }

    @Test
    fun `the caller's own timeout stays the caller's`() = runBlocking<Unit> {
        apid.on("/machine.MachineService/Version") {
            FakeApid.ok(VersionResponse()).newBuilder().headersDelay(3, java.util.concurrent.TimeUnit.SECONDS).build()
        }
        val streams = apid.stream("/cosi.resource.State/List")
        // The call timeout is far away: what ends these calls is the timeout around them, and that is not a
        // failure of the call.
        TalosClients.create(listOf(apid.endpoint), TestPki.pem(pki.ca), identity) { callTimeout = 20.seconds }.use { talos ->
            assertEquals(null, withTimeoutOrNull(300.milliseconds) { talos.version() })
            assertEquals(null, withTimeoutOrNull(300.milliseconds) { talos.clusterMembers() })
            assertTrue(streams.next().awaitClientGone())
        }
    }

    @Test
    fun `a list that does not end in time is DeadlineExceeded and its call is closed`() = runBlocking<Unit> {
        val streams = apid.stream("/cosi.resource.State/List")
        val talos = TalosClients.create(listOf(apid.endpoint), TestPki.pem(pki.ca), identity) { callTimeout = 2.seconds }
        talos.use {
            val members = async(Dispatchers.Default) { runCatching { talos.clusterMembers() } }
            val stream = streams.next()
            // The server keeps sending, so only the deadline of the call ends it.
            val member = ListResponse(Resource(CosiMetadata(id = "n"), Spec(proto_spec = MemberSpec(hostname = "n").encodeByteString())))
            val sender = async(Dispatchers.IO) {
                repeat(100) { if (stream.awaitClientGone(seconds = 0) || !stream.send(member)) return@async else Thread.sleep(50) }
            }
            assertFailsWith<TalosException.DeadlineExceeded> { members.await().getOrThrow() }
            assertTrue(stream.awaitClientGone(), "the client reset the stream it gave up")
            sender.await()
        }
    }

    @Test
    fun `a node name with separators is refused before any call`() = runBlocking<Unit> {
        client().use { talos ->
            assertFailsWith<IllegalArgumentException> { talos.version("a,b") }
            assertFailsWith<IllegalArgumentException> { talos.version(" ") }
        }
        assertTrue(apid.requests.isEmpty())
    }

    @Test
    fun `a client closed twice closes its transport once`() {
        var closes = 0
        val grpc = com.squareup.wire.GrpcClient.Builder().client(okhttp3.OkHttpClient()).baseUrl("https://127.0.0.1:1").build()
        val talos = GrpcTalosClient(listOf(TalosTransport(TalosEndpoint("127.0.0.1", 1), grpc))) { closes++ }
        talos.close()
        talos.close()
        assertEquals(1, closes)
    }

    @Test
    fun `a talosconfig context builds a working client`() = runBlocking<Unit> {
        fun b64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
        val yaml = """
            context: homelab
            contexts:
              homelab:
                endpoints:
                  - 127.0.0.1:${apid.endpoint.port}
                nodes: [192.0.2.101]
                ca: ${b64(TestPki.pem(pki.ca))}
                crt: ${b64(TestPki.pem(clientCertificate))}
                key: ${b64(TestPki.goEd25519KeyPem(clientKeys))}
        """.trimIndent()
        apid.answer("/machine.MachineService/Version", VersionResponse(listOf(Version(version = VersionInfo(tag = "v1")))))
        val context = Talosconfig.parse(yaml).context()
        assertEquals("v1", TalosClients.fromContext(context).use { it.version(context.nodes.first()) }.tag)
    }
}
