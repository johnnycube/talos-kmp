package io.github.johnnycube.taloskmp.client

import dev.talos.api.machine.Version
import dev.talos.api.machine.VersionInfo
import dev.talos.api.machine.VersionResponse
import io.github.johnnycube.taloskmp.config.TalosContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The settings of `TalosClients.create` and `fromContext` reach the client that is built. */
class ClientSettingsTest {
    private val pki = TestPki()
    private val apid = FakeApid(pki)
    private val certificate = pki.client().let { (keys, certificate) -> TestPki.pem(certificate) to TestPki.goEd25519KeyPem(keys) }
    private val identity = TalosIdentity.Pem(certificate.first, certificate.second)

    private fun context(vararg endpoints: TalosEndpoint) =
        TalosContext("c", endpoints.map { it.toString() }, emptyList(), TestPki.pem(pki.ca), certificate.first, certificate.second)

    @AfterTest
    fun stop() = apid.close()

    /** A version that answers after [millis]. */
    private fun slowVersion(millis: Long) = apid.on(VERSION) {
        FakeApid.ok(VersionResponse(listOf(Version(version = VersionInfo(tag = "v1"))))).newBuilder()
            .headersDelay(millis, TimeUnit.MILLISECONDS).build()
    }

    @Test
    fun `the call timeout set in the block is the client's, from create and from a context`() = runBlocking<Unit> {
        slowVersion(2000)
        val clients = listOf(
            TalosClients.create(listOf(apid.endpoint), TestPki.pem(pki.ca), identity) { callTimeout = 300.milliseconds },
            TalosClients.fromContext(context(apid.endpoint)) { callTimeout = 300.milliseconds },
        )
        for (client in clients) {
            val error = assertFailsWith<TalosException.DeadlineExceeded> { client.use { it.version() } }
            assertTrue("within 300ms" in error.message!!, error.message)
        }
    }

    @Test
    fun `the call timeout bounds each endpoint attempt, not the call`() = runBlocking<Unit> {
        // The first endpoint takes the connection and is silent in TLS: it costs its connect timeout, which together
        // with the slow answer of the second is more than the call timeout.
        slowVersion(700)
        ServerSocket(0).use { silent ->
            val client = TalosClients.fromContext(context(TalosEndpoint("127.0.0.1", silent.localPort), apid.endpoint)) {
                callTimeout = 1500.milliseconds
                connectTimeout = 1.seconds
            }
            assertEquals("v1", client.use { it.version() }.tag)
        }
    }

    @Test
    fun `the number of log streams set in the block is the client's`() = runBlocking<Unit> {
        val streams = apid.stream("/machine.MachineService/Logs")
        TalosClients.fromContext(context(apid.endpoint)) {
            callTimeout = 300.milliseconds
            maxLogStreams = 1
        }.use { talos ->
            val followed = launch(Dispatchers.Default) { talos.logs("kubelet", follow = true).collect() }
            streams.next()
            val error = assertFailsWith<TalosException.DeadlineExceeded> { talos.logs("etcd").first() }
            assertTrue("1 are running" in error.message!!, error.message)
            followed.cancel()
        }
    }

    @Test
    fun `a setting out of its range builds no client`() {
        val error = assertFailsWith<IllegalArgumentException> {
            TalosClients.create(listOf(apid.endpoint), TestPki.pem(pki.ca), identity) { callTimeout = 2.days }
        }
        assertEquals("callTimeout must be from a millisecond to a day", error.message)
    }

    private companion object {
        const val VERSION = "/machine.MachineService/Version"
    }
}
