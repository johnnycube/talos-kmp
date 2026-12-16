package io.github.johnnycube.taloskmp.client

import com.squareup.wire.GrpcClient
import io.github.johnnycube.taloskmp.writes.ConnectionTrust
import io.github.johnnycube.taloskmp.writes.OutgoingWrite
import io.github.johnnycube.taloskmp.writes.TrustKind
import kotlinx.coroutines.runBlocking
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.openssl.PEMParser
import java.io.StringReader
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/**
 * `OutgoingWrite.trust` names the CA the client's transports trust, from the PEM `TalosClients` was given: the SHA-256
 * of the DER of each certificate, in order, the first being the fingerprint an app may store when it imports a
 * talosconfig. Over a transport a consumer built, talos-kmp cannot know, and says so.
 */
class WriteTrustTest {
    private val pki = TestPki()
    private val apid = FakeApid(pki)

    @AfterTest
    fun stop() = apid.close()

    @Test
    fun aWriteNamesEveryCertificateOfTheCaPemInOrder() = runBlocking<Unit> {
        FakeWrites().also(apid::writes)
        val previous = TestPki("talos-previous").ca
        val caPem = "# rotated\n" + TestPki.pem(pki.ca, previous)
        val (keys, certificate) = pki.client("os:admin")
        val identity = TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
        val asked = CopyOnWriteArrayList<OutgoingWrite>()
        TalosClients.create(listOf(apid.endpoint), caPem, identity) { callTimeout = 5.seconds }.use { talos ->
            talos.writer {
                asked += it
                true
            }.reboot("n1")
        }
        val expected = listOf(sha256Hex(pki.ca.encoded), sha256Hex(previous.encoded))
        assertEquals(ConnectionTrust(TrustKind.CUSTOM_CA, expected), asked.single().trust)
        assertEquals(importFingerprint(caPem), asked.single().trust.caCertificatesSha256.first(), "an app's import fingerprint")
    }

    @Test
    fun overATransportThatDoesNotSayTheTrustIsUnknown() = runBlocking<Unit> {
        val grpc = GrpcClient.Builder().client(okhttp3.OkHttpClient()).baseUrl(apid.endpoint.baseUrl).build()
        val asked = CopyOnWriteArrayList<OutgoingWrite>()
        GrpcTalosClient(listOf(TalosTransport(apid.endpoint, grpc)), 5.seconds).use { talos ->
            assertFailsWith<TalosException.NotSent> {
                talos.writer {
                    asked += it
                    false
                }.reboot("n1")
            }
        }
        assertEquals(ConnectionTrust(TrustKind.UNKNOWN), asked.single().trust)
    }

    private fun sha256Hex(der: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }

    /** What an app computes at import, apart from the library: the PEM's first certificate by Bouncy Castle, SHA-256 of its DER. */
    private fun importFingerprint(pem: String): String {
        val first = PEMParser(StringReader(pem)).use { parser ->
            generateSequence { parser.readObject() }.filterIsInstance<X509CertificateHolder>().first()
        }
        return sha256Hex(first.encoded)
    }
}
