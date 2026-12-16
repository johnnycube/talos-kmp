package io.github.johnnycube.taloskmp.testing

import io.github.johnnycube.taloskmp.client.FakeApid
import io.github.johnnycube.taloskmp.client.FakeWrites
import io.github.johnnycube.taloskmp.client.TalosClients
import io.github.johnnycube.taloskmp.client.TalosEndpoint
import io.github.johnnycube.taloskmp.client.TalosException
import io.github.johnnycube.taloskmp.client.TalosIdentity
import io.github.johnnycube.taloskmp.client.TestPki
import io.github.johnnycube.taloskmp.client.writer
import io.github.johnnycube.taloskmp.writes.ConnectionTrust
import io.github.johnnycube.taloskmp.writes.TrustKind
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/** The contract of the writer for the client's own writer over FakeApid. */
class GrpcWriterContractTest : TalosWriterContract() {
    override fun subject(endpoints: Int, unreachable: Int, closeAfterFirstFails: Boolean): Subject {
        val pki = TestPki()
        val servers = List(endpoints - unreachable) { FakeApid(pki).also { it.writes(FakeWrites()) } }
        // A closed port, or with closeAfterFirstFails a port that takes the connection and never answers: the client
        // is closed while that attempt waits for its handshake.
        val silent = if (closeAfterFirstFails) ServerSocket(0) else null
        val dead = List(unreachable) { index ->
            if (index == 0 &&
                silent != null
            ) {
                TalosEndpoint("127.0.0.1", silent.localPort)
            } else {
                ServerSocket(0).use { TalosEndpoint("127.0.0.1", it.localPort) }
            }
        }
        val all = dead + servers.map { it.endpoint }
        val (keys, certificate) = pki.client("os:admin")
        val identity = TalosIdentity.Pem(TestPki.pem(certificate), TestPki.goEd25519KeyPem(keys))
        val client = TalosClients.create(all, TestPki.pem(pki.ca), identity) {
            callTimeout = 5.seconds
            connectTimeout = 4.seconds
        }
        val held = CopyOnWriteArrayList<Socket>()
        if (silent != null) {
            thread(isDaemon = true) {
                runCatching {
                    held += silent.accept()
                    client.close()
                }
            }
        }
        return object : Subject {
            override val client = client
            override val endpoints = all.map { it.toString() }

            // The SHA-256 of the CA certificate's DER: what openssl prints, and what an app may store at import.
            override val trust = ConnectionTrust(TrustKind.CUSTOM_CA, listOf(sha256Hex(pki.ca.encoded)))

            override fun reached(): List<String> = servers.flatMap { it.requests }.map { request ->
                val path = request.url.encodedPath
                if (path in WRITES) "${path.substringAfterLast('/').uppercase()} ${request.headers["node"]}" else path
            }

            override fun close() {
                client.close()
                servers.forEach(FakeApid::close)
                held.forEach(Socket::close)
                silent?.close()
            }
        }
    }

    /** Beyond the contract, which lets a writer ask more than once: talos-kmp's client asks once per attempt. */
    @Test
    fun `the client asks once per attempt`() = runBlocking<Unit> {
        subject(endpoints = 2, unreachable = 1).use { s ->
            val asked = CopyOnWriteArrayList<Int>()
            s.client.writer {
                asked += it.attempt
                true
            }.reboot("n1")
            assertEquals(listOf(1, 2), asked)
            val refused = CopyOnWriteArrayList<Int>()
            assertFailsWith<TalosException.NotSent> {
                s.client.writer {
                    refused += it.attempt
                    false
                }.reboot("n1")
            }
            assertEquals(listOf(1), refused)
        }
    }

    private companion object {
        fun sha256Hex(der: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }

        val WRITES = setOf(FakeWrites.REBOOT, FakeWrites.SHUTDOWN)
    }
}
