package io.github.johnnycube.taloskmp.client

import io.github.johnnycube.taloskmp.writes.ConnectionTrust
import io.github.johnnycube.taloskmp.writes.OutgoingWrite
import io.github.johnnycube.taloskmp.writes.RebootMode
import io.github.johnnycube.taloskmp.writes.SendCheck
import io.github.johnnycube.taloskmp.writes.TalosWriter
import io.github.johnnycube.taloskmp.writes.TrustKind
import io.github.johnnycube.taloskmp.writes.WriteAccepted
import io.github.johnnycube.taloskmp.writes.WriteAction
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration

/**
 * A writer without nodes for tests of code that writes: it honours the check exactly as the client's writer does and
 * records what it would have sent. It tries [endpoints] in order; one in [unreachable] fails as an endpoint that
 * received nothing, after which [onUnreachable] runs. It validates and asks the check with the client's own code
 * (`nodeMetadata`, `requireUpgrade`, `ask`), so the two cannot differ there; TalosWriterContract holds them to the same
 * cases.
 */
internal class FakeTalosWriter(
    private val check: SendCheck,
    private val endpoints: List<String>,
    private val unreachable: Set<String>,
    private val isClosed: () -> Boolean,
    private val sent: MutableList<OutgoingWrite>,
    private val trust: ConnectionTrust,
    private val onUnreachable: () -> Unit = {},
) : TalosWriter {
    override suspend fun reboot(node: String, mode: RebootMode): WriteAccepted =
        write(WriteAction.REBOOT, node, mode, force = false, image = null, stage = false)

    override suspend fun shutdown(node: String, force: Boolean): WriteAccepted =
        write(WriteAction.SHUTDOWN, node, rebootMode = null, force = force, image = null, stage = false)

    override suspend fun upgrade(
        node: String,
        image: String,
        stage: Boolean,
        force: Boolean,
        rebootMode: RebootMode,
        timeout: Duration,
    ): WriteAccepted {
        requireUpgrade(image, timeout)
        return write(WriteAction.UPGRADE, node, rebootMode, force, image, stage)
    }

    private fun write(
        action: WriteAction,
        node: String,
        rebootMode: RebootMode?,
        force: Boolean,
        image: String?,
        stage: Boolean,
    ): WriteAccepted {
        nodeMetadata(node)
        val failures = mutableListOf<TalosException.Unavailable>()
        for ((index, endpoint) in endpoints.withIndex()) {
            if (isClosed()) throw clientClosed(failures)
            val outgoing = OutgoingWrite(action, node, endpoint, trust, rebootMode, force, image, stage, attempt = index + 1)
            check.ask(outgoing, failures)
            if (endpoint in unreachable) {
                failures += TalosException.Unavailable("cannot reach $endpoint")
                onUnreachable()
                continue
            }
            sent += outgoing
            return WriteAccepted("fake-${sent.size}", if (action == WriteAction.UPGRADE) "Upgrade request received" else "")
        }
        throw if (isClosed()) clientClosed(failures) else failures.report()
    }
}

/**
 * A client for tests of code that writes: it hands out [FakeTalosWriter]s through [TalosWriterProvider], as a client
 * of a consumer's own would, and records in [sent] what they sent. Its reads are not offered.
 */
internal class FakeTalosClient(
    private val endpoints: List<String> = listOf("fake-1:50000"),
    private val unreachable: Set<String> = emptySet(),
    /** What its writers report as `OutgoingWrite.trust`, as a client of `TalosClients` reports its CA. */
    val trust: ConnectionTrust = ConnectionTrust(TrustKind.CUSTOM_CA, listOf("5e".repeat(32))),
    private val onUnreachable: (FakeTalosClient) -> Unit = {},
) : TalosClient by noReads(),
    TalosWriterProvider {
    val sent = CopyOnWriteArrayList<OutgoingWrite>()

    @Volatile
    private var closed = false

    override fun writer(check: SendCheck): TalosWriter =
        FakeTalosWriter(check, endpoints, unreachable, { closed }, sent, trust) { onUnreachable(this) }

    override fun close() {
        closed = true
    }
}

private fun noReads(): TalosClient = Proxy.newProxyInstance(TalosClient::class.java.classLoader, arrayOf(TalosClient::class.java)) {
        _,
        method,
        _,
    ->
    throw UnsupportedOperationException("FakeTalosClient does not read (${method.name})")
} as TalosClient
