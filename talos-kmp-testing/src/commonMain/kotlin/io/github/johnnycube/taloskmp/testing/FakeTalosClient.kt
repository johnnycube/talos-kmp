package io.github.johnnycube.taloskmp.testing

import io.github.johnnycube.taloskmp.client.ClusterMember
import io.github.johnnycube.taloskmp.client.Disk
import io.github.johnnycube.taloskmp.client.EtcdMember
import io.github.johnnycube.taloskmp.client.EtcdMemberStatus
import io.github.johnnycube.taloskmp.client.LoadAverage
import io.github.johnnycube.taloskmp.client.LogLimits
import io.github.johnnycube.taloskmp.client.LogLine
import io.github.johnnycube.taloskmp.client.MachineStatus
import io.github.johnnycube.taloskmp.client.MemoryUsage
import io.github.johnnycube.taloskmp.client.Mount
import io.github.johnnycube.taloskmp.client.NetworkAddress
import io.github.johnnycube.taloskmp.client.NetworkLink
import io.github.johnnycube.taloskmp.client.NotSentReason
import io.github.johnnycube.taloskmp.client.ServiceStatus
import io.github.johnnycube.taloskmp.client.TalosClient
import io.github.johnnycube.taloskmp.client.TalosClientImplementation
import io.github.johnnycube.taloskmp.client.TalosException
import io.github.johnnycube.taloskmp.client.TalosResource
import io.github.johnnycube.taloskmp.client.TalosVersion
import io.github.johnnycube.taloskmp.client.TalosWriterProvider
import io.github.johnnycube.taloskmp.writes.ConnectionTrust
import io.github.johnnycube.taloskmp.writes.OutgoingWrite
import io.github.johnnycube.taloskmp.writes.RebootMode
import io.github.johnnycube.taloskmp.writes.SendCheck
import io.github.johnnycube.taloskmp.writes.TalosWriteApi
import io.github.johnnycube.taloskmp.writes.TalosWriter
import io.github.johnnycube.taloskmp.writes.TalosWriterImplementation
import io.github.johnnycube.taloskmp.writes.TrustKind
import io.github.johnnycube.taloskmp.writes.WriteAccepted
import io.github.johnnycube.taloskmp.writes.WriteAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

/**
 * A [TalosClient] without a network, for tests of code that uses one. Override the reads a test needs; every other read
 * throws [UnsupportedOperationException] with its name:
 *
 * ```
 * val talos = object : FakeTalosClient() {
 *     override suspend fun hostname(node: String?) = "cp-1"
 * }
 * ```
 *
 * A subclass needs no opt-in and keeps compiling when [TalosClient] gets a member: the member is then one more read that
 * throws. The exception is a subclass that has a member of that name and those parameters already: Kotlin asks for an
 * `override` there, or for another name when the two do not fit.
 *
 * A read gets its node name as the caller gave it. The client refuses one that is not printable ASCII or has a comma,
 * with an [IllegalArgumentException] before the call; the fake does so for a write only.
 *
 * ## Writes
 *
 * `client.writer(check)` hands out a writer that treats its check as the client's own does; one set of tests holds both to
 * it. For every endpoint attempt, in this order: a caller that was cancelled gets its cancellation; a client that was
 * closed fails with [TalosException.ClientClosed], without asking; the check is asked with what would leave; an
 * endpoint of [unreachable] fails, and the next one is tried; anything else is sent: it is in [sent], and [onSent] says
 * how it ends.
 *
 * The properties below may be changed between two writes, or by a callback during one, and from any thread. What a write
 * finds when it starts an attempt counts; only the order of [endpoints] is the one at its start.
 *
 * @param endpoints the first value of [endpoints].
 */
@OptIn(TalosClientImplementation::class, TalosWriteApi::class)
public open class FakeTalosClient(endpoints: List<String> = listOf("fake-1:50000")) :
    TalosClient,
    TalosWriterProvider {
    private val dialled = MutableStateFlow(checked(endpoints))
    private val down = MutableStateFlow(emptySet<String>())
    private val trusted = MutableStateFlow(ConnectionTrust(TrustKind.CUSTOM_CA, listOf("5e".repeat(32))))
    private val rewriting = MutableStateFlow<(OutgoingWrite) -> OutgoingWrite>({ it })
    private val failing = MutableStateFlow<suspend (String) -> Unit>({})
    private val answering = MutableStateFlow<(suspend (OutgoingWrite) -> WriteAccepted)?>(null)
    private val left = MutableStateFlow(emptyList<OutgoingWrite>())
    private val writers = MutableStateFlow(0)
    private val closed = MutableStateFlow(false)

    /**
     * The endpoints a write tries, in order, as [OutgoingWrite.endpoint] names them: `host:port`. The fake does not
     * start with the one that answered last, as a client does.
     *
     * @throws IllegalArgumentException for an empty list.
     */
    public var endpoints: List<String>
        get() = dialled.value
        set(value) {
            dialled.value = checked(value)
        }

    /** Those of [endpoints] that cannot be reached: nothing is sent there, and the write tries the next one. */
    public var unreachable: Set<String>
        get() = down.value
        set(value) {
            down.value = value.mapTo(mutableSetOf()) { it.lowercase() }
        }

    /** What the attempts of a write report as [OutgoingWrite.trust]; unless set, one CA whose digest is all `5e`. */
    public var trust: ConnectionTrust
        get() = trusted.value
        set(value) {
            trusted.value = value
        }

    /**
     * Changes an attempt before the check is asked, as a faulty client would that sends another write than the one it
     * was asked for. What it returns is what the check sees and what is in [sent]. The endpoint tried stays the one of
     * [endpoints].
     */
    public var rewrite: (OutgoingWrite) -> OutgoingWrite
        get() = rewriting.value
        set(value) {
            rewriting.value = value
        }

    /**
     * Runs after an endpoint of [unreachable] failed, with its name and before the next one is tried: what happens while
     * a client waits for an endpoint that does not answer.
     */
    public var onUnreachable: suspend (endpoint: String) -> Unit
        get() = failing.value
        set(value) {
            failing.value = value
        }

    /**
     * Runs when a write has left, with the attempt. What it returns is the answer; what it throws ends the write as it is,
     * a [TalosException.UnknownOutcome] for example, and no further endpoint is tried. It may close the client or cancel
     * the caller: the fake adds nothing to that. Null, as long as it is not set, accepts every write with the actor ids
     * `fake-1`, `fake-2` and so on.
     */
    public var onSent: (suspend (OutgoingWrite) -> WriteAccepted)?
        get() = answering.value
        set(value) {
            answering.value = value
        }

    /** The writes that left, in order, as the check saw them. */
    public val sent: List<OutgoingWrite> get() = left.value

    /** How many writers were asked for. */
    public val writersBuilt: Int get() = writers.value

    /** Whether [close] was called. */
    public val isClosed: Boolean get() = closed.value

    /** Ends the writes, see "Writes" above. A read that is overridden answers as before. */
    override fun close() {
        closed.value = true
    }

    @TalosWriteApi
    final override fun writer(check: SendCheck): TalosWriter {
        writers.update { it + 1 }
        return Writer(check)
    }

    override suspend fun version(node: String?): TalosVersion = notOverridden("version")

    override suspend fun hostname(node: String?): String = notOverridden("hostname")

    override suspend fun machineStatus(node: String?): MachineStatus = notOverridden("machineStatus")

    override suspend fun services(node: String?): List<ServiceStatus> = notOverridden("services")

    override suspend fun memory(node: String?): MemoryUsage = notOverridden("memory")

    override suspend fun loadAverage(node: String?): LoadAverage = notOverridden("loadAverage")

    override suspend fun etcdMembers(node: String?): List<EtcdMember> = notOverridden("etcdMembers")

    override suspend fun etcdStatus(node: String?): EtcdMemberStatus = notOverridden("etcdStatus")

    override suspend fun clusterMembers(node: String?): List<ClusterMember> = notOverridden("clusterMembers")

    override suspend fun disks(node: String?): List<Disk> = notOverridden("disks")

    override suspend fun networkLinks(node: String?): List<NetworkLink> = notOverridden("networkLinks")

    override suspend fun networkAddresses(node: String?): List<NetworkAddress> = notOverridden("networkAddresses")

    override suspend fun mounts(node: String?): List<Mount> = notOverridden("mounts")

    override suspend fun resource(namespace: String, type: String, id: String, node: String?): TalosResource =
        notOverridden("resource")

    override suspend fun resources(namespace: String, type: String, node: String?): List<TalosResource> =
        notOverridden("resources")

    override suspend fun logIds(node: String?): List<String> = notOverridden("logIds")

    override fun logs(id: String, node: String?, follow: Boolean, tailLines: Int?, limits: LogLimits): Flow<LogLine> =
        notOverridden("logs")

    override fun dmesg(node: String?, follow: Boolean, onlyNew: Boolean, limits: LogLimits): Flow<LogLine> = notOverridden("dmesg")

    private fun notOverridden(read: String): Nothing =
        throw UnsupportedOperationException("FakeTalosClient.$read is not overridden in this test")

    @OptIn(TalosWriterImplementation::class)
    private inner class Writer(private val check: SendCheck) : TalosWriter {
        override suspend fun reboot(node: String, mode: RebootMode): WriteAccepted = write(WriteAction.REBOOT, node, mode, force = false)

        override suspend fun shutdown(node: String, force: Boolean): WriteAccepted =
            write(WriteAction.SHUTDOWN, node, rebootMode = null, force = force)

        private suspend fun write(action: WriteAction, node: String, rebootMode: RebootMode?, force: Boolean): WriteAccepted {
            require(node.isNotEmpty() && node.all { it in '!'..'~' && it != ',' }) { "invalid node name" }
            val failures = mutableListOf<TalosException.Unavailable>()
            for ((index, endpoint) in endpoints.withIndex()) {
                stopIfOver(failures)
                val outgoing = rewrite(OutgoingWrite(action, node, endpoint, trust, rebootMode, force, attempt = index + 1))
                ask(outgoing, failures)
                if (endpoint.lowercase() in down.value) {
                    failures += TalosException.Unavailable("cannot reach $endpoint")
                    onUnreachable(endpoint)
                    continue
                }
                val count = left.updateAndGet { it + outgoing }.size
                return onSent?.invoke(outgoing) ?: WriteAccepted("fake-$count")
            }
            stopIfOver(failures)
            // As the client reports it: the last failure, with the others as its suppressed exceptions.
            throw failures.last().suppressing(failures.dropLast(1))
        }

        private suspend fun stopIfOver(failures: List<TalosException.Unavailable>) {
            currentCoroutineContext().ensureActive()
            if (isClosed) throw TalosException.ClientClosed("the client was closed").suppressing(failures)
        }

        private fun ask(outgoing: OutgoingWrite, failures: List<TalosException.Unavailable>) {
            val allowed = try {
                check.allows(outgoing)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw TalosException.NotSent(NotSentReason.CHECK_FAILED, outgoing.attempt, e).suppressing(failures)
            }
            if (!allowed) throw TalosException.NotSent(NotSentReason.REFUSED, outgoing.attempt).suppressing(failures)
        }

        private fun <T : Throwable> T.suppressing(failures: List<Throwable>): T = apply { failures.forEach(::addSuppressed) }
    }

    private companion object {
        fun checked(endpoints: List<String>): List<String> {
            require(endpoints.isNotEmpty()) { "a client has at least one endpoint" }
            return endpoints.toList()
        }
    }
}
