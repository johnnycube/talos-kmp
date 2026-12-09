package io.github.johnnycube.taloskmp.client

import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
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
        val client = TalosClients.create(all, TestPki.pem(pki.ca), identity, callTimeout = 5.seconds, connectTimeout = 5.seconds)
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

    private companion object {
        val WRITES = setOf(FakeWrites.REBOOT, FakeWrites.SHUTDOWN, FakeWrites.UPGRADE)
    }
}
