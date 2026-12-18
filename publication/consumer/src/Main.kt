import io.github.johnnycube.taloskmp.client.TalosClients
import io.github.johnnycube.taloskmp.client.TalosEndpoint
import io.github.johnnycube.taloskmp.client.TalosException
import io.github.johnnycube.taloskmp.client.writer
import io.github.johnnycube.taloskmp.config.Talosconfig
import io.github.johnnycube.taloskmp.testing.FakeTalosClient
import io.github.johnnycube.taloskmp.writes.SendCheck
import io.github.johnnycube.taloskmp.writes.TalosWriteApi
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.concurrent.thread

/**
 * Takes every artifact into use once, for what only a run shows: a class that a POM or Gradle's metadata does not bring along.
 * The call goes as far as the first bytes of a TLS handshake, so it has loaded Wire, OkHttp and Bouncy Castle.
 */
@OptIn(TalosWriteApi::class)
fun main() = runBlocking {
    bouncyCastle.level = Level.OFF
    val context = Talosconfig.parse("context: c\ncontexts:\n  c:\n    endpoints: [192.0.2.1]\n").context()
    check(TalosEndpoint.parse(context.endpoints.single()).port == TalosEndpoint.DEFAULT_PORT)

    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
        var first = -1
        // A client that lacks a class never connects: nothing here may wait for it for ever.
        val listener = thread(isDaemon = true) { server.accept().use { first = it.getInputStream().read() } }
        val endpoint = TalosEndpoint(server.inetAddress.hostAddress, server.localPort)
        val failure = runCatching { TalosClients.create(listOf(endpoint), CA, identity = null).use { it.version() } }.exceptionOrNull()
        if (failure !is TalosException.Unavailable) throw IllegalStateException("not the failure of a server that hangs up", failure)
        listener.join(TEN_SECONDS)
        check(first == TLS_HANDSHAKE) { "the client sent $first, no handshake" }
    }

    val fake = object : FakeTalosClient() {}
    fake.writer(SendCheck.Always).reboot("n1")
    check(fake.sent.single().node == "n1")
    println("talos-kmp works as a dependency, on Java ${System.getProperty("java.version")}")
}

private const val TLS_HANDSHAKE = 0x16
private const val TEN_SECONDS = 10_000L

/** Bouncy Castle logs the failed handshake, stack trace and all. Held here, because the JDK forgets a logger nobody has. */
private val bouncyCastle = Logger.getLogger("org.bouncycastle")

/** A certificate made for this file. Nobody has its key. */
private val CA = """
    -----BEGIN CERTIFICATE-----
    MIIBlzCCAT6gAwIBAgIUH1XiwTNAg/iaIxfNQRpMnZlbw0cwCgYIKoZIzj0EAwIw
    MTEvMC0GA1UECgwmdGFsb3Mta21wIHRlc3QsIGl0cyBrZXkgd2FzIG5ldmVyIGtl
    cHQwIBcNMjYxMjE4MjAxNjI0WhgPMjEyNjExMjQyMDE2MjRaMDExLzAtBgNVBAoM
    JnRhbG9zLWttcCB0ZXN0LCBpdHMga2V5IHdhcyBuZXZlciBrZXB0MFkwEwYHKoZI
    zj0CAQYIKoZIzj0DAQcDQgAEf19fHlx1gOdsIqK7Tw7+Kpcy88tBcecI/QlB4rGC
    z4KlodYGGe+BSXvJaoMv9vsvI7v8COqVCUQqrZeG/yvX6qMyMDAwHQYDVR0OBBYE
    FCouQl1JKSvJj7LxzSbRTxld6D5NMA8GA1UdEwEB/wQFMAMBAf8wCgYIKoZIzj0E
    AwIDRwAwRAIgVFU4ixNCCH/yfgmcyaSaLDeFAz5TG5gjqtpJ0bAM9DoCIDXVOUox
    NdKsFb+ZBWaAcwzu3IwI4dKQ1T+5wWkRC16s
    -----END CERTIFICATE-----
""".trimIndent()
