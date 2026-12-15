package io.github.johnnycube.taloskmp.client

import com.squareup.wire.GrpcCall
import com.squareup.wire.GrpcClient
import com.squareup.wire.GrpcException
import com.squareup.wire.GrpcMethod
import com.squareup.wire.GrpcStatus
import com.squareup.wire.GrpcStreamingCall
import cosi.resource.GetRequest
import cosi.resource.GrpcStateClient
import cosi.resource.ListRequest
import cosi.resource.ListResponse
import cosi.resource.Resource
import dev.talos.api.common.ContainerDriver
import dev.talos.api.common.Data
import dev.talos.api.common.Metadata
import dev.talos.api.machine.DmesgRequest
import dev.talos.api.machine.EtcdMemberListRequest
import dev.talos.api.machine.GrpcMachineServiceClient
import dev.talos.api.machine.LogsRequest
import dev.talos.api.machine.RebootRequest
import dev.talos.api.machine.RebootResponse
import dev.talos.api.machine.ShutdownRequest
import dev.talos.api.machine.ShutdownResponse
import dev.talos.api.machine.UpgradeRequest
import dev.talos.api.machine.UpgradeResponse
import dev.talos.api.resource.definitions.block.DiskSpec
import dev.talos.api.resource.definitions.cluster.MemberSpec
import dev.talos.api.resource.definitions.enums.RuntimeMachineStage
import dev.talos.api.resource.definitions.network.AddressStatusSpec
import dev.talos.api.resource.definitions.network.LinkStatusSpec
import dev.talos.api.resource.definitions.runtime.MachineStatusSpec
import io.github.johnnycube.taloskmp.writes.ConnectionTrust
import io.github.johnnycube.taloskmp.writes.OutgoingWrite
import io.github.johnnycube.taloskmp.writes.RebootMode
import io.github.johnnycube.taloskmp.writes.SendCheck
import io.github.johnnycube.taloskmp.writes.TalosWriteApi
import io.github.johnnycube.taloskmp.writes.TalosWriter
import io.github.johnnycube.taloskmp.writes.TrustKind
import io.github.johnnycube.taloskmp.writes.WriteAccepted
import io.github.johnnycube.taloskmp.writes.WriteAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString
import okio.IOException
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import dev.talos.api.resource.definitions.block.MountStatusSpec as BlockMountStatusSpec
import dev.talos.api.resource.definitions.enums.MachineType as ProtoMachineType

/**
 * How one endpoint is reached.
 *
 * @property calls the [GrpcClient] for every read but a log stream.
 * @property streams the [GrpcClient] for the log streams ([TalosClient.logs], [TalosClient.dmesg]) and for every
 *   write of the client's writer. A followed log may be quiet for hours and the node sends the response headers only
 *   with the first message; an upgrade is answered only after the node pulled its image. So this one must not time
 *   out a read or a whole call: the client puts its own deadline around a write. A stream also occupies its
 *   transport for as long as it runs: it should not share a limit on concurrent calls with [calls], and its own limit
 *   should not be below the client's `maxLogStreams`. A write is asked about by its `SendCheck` right before it is
 *   handed to this client, so this one should not queue a call at all: a write that waited here would leave after
 *   its check said yes, however long the wait. The same connections may serve both.
 */
internal class TalosTransport(
    val endpoint: TalosEndpoint,
    val calls: GrpcClient,
    val streams: GrpcClient = calls,
) {
    /**
     * Whether this transport's clients refuse what is not on the client's allow-list, as those of `TalosClients` do:
     * then a write carries the write gate in its metadata, and the transport takes it off before the request leaves.
     * Over a transport that does not say so, as a test builds one, no write gate is sent.
     */
    var guarded: Boolean = false

    /**
     * `OutgoingWrite.trust` of a write over this transport: the trust its clients were built with, which `TalosClients`
     * describes from its CA; unknown for a transport that does not say.
     */
    var trust: ConnectionTrust = ConnectionTrust(TrustKind.UNKNOWN)

    override fun toString(): String = "TalosTransport($endpoint)"
}

/**
 * [TalosClient] over gRPC. One [TalosTransport] per endpoint: a call goes to the endpoint that answered last and
 * moves on to the next one only when the endpoint itself cannot be reached (connection or TLS failure). A gRPC
 * error is the answer and is not retried elsewhere. A write moves on only when its transport says that the request
 * did not leave (the JVM transport of `TalosClients` does); any other transport failure of a write is
 * [TalosException.UnknownOutcome], see "Writes" in [TalosWriter]. The writes are on the client's [writer].
 *
 * The platform factories (`TalosClients` on the JVM) build the [GrpcClient]s with the TLS setup and a guard that lets
 * out only this client's read methods, and its write methods only from its writer; this class is the protocol logic.
 * Neither it nor [TalosTransport] is public: a transport somebody else builds would have no such guard, might send a
 * write twice and could not say whether a request left, and Wire's types would be part of the API.
 *
 * Wire sets no maximum size for a gRPC message, and neither does this class: an answer is read into memory whole,
 * whatever its size. The endpoint is trusted by its CA; nothing here protects against one that sends too much in
 * one message. (A log comes in messages of at most 1024 bytes and its lines are bounded, see [LogLimits].)
 *
 * @param callTimeout the deadline of every call but a followed log stream.
 * @param maxLogStreams how many log streams run at a time. A further one waits for a place: a followed one for as
 *   long as it takes, one that is not followed for [callTimeout] at most, then it fails with
 *   [TalosException.DeadlineExceeded]. The limit is there because a stream may hold a thread of its transport for
 *   as long as it runs (it does with OkHttp), and a client is not meant to hold hundreds of them.
 * @param onClose called by the first [close] after the log streams were told to end; a further close does nothing.
 */
internal class GrpcTalosClient(
    transports: List<TalosTransport>,
    private val callTimeout: Duration = DEFAULT_CALL_TIMEOUT,
    private val maxLogStreams: Int = DEFAULT_MAX_LOG_STREAMS,
    private val onClose: () -> Unit = {},
) : TalosClient {
    private val transports = transports.toList()

    @Volatile
    private var preferred = 0

    /** Completes when the client is closed: every running log stream cancels its call then. */
    private val closed = Job()

    /** The places for log streams, [maxLogStreams] of them. */
    private val streamPlaces: Semaphore

    init {
        require(this.transports.isNotEmpty()) { "at least one Talos endpoint is required" }
        require(callTimeout.isPositive()) { "the call timeout must be positive" }
        require(maxLogStreams > 0) { "maxLogStreams must be positive" }
        streamPlaces = Semaphore(maxLogStreams)
    }

    override suspend fun version(node: String?): TalosVersion = unary(node, { GrpcMachineServiceClient(it).Version() }, Unit) {
        val message = single(it.messages, node) { m -> m.metadata }
        val info = message.version ?: throw TalosException.Protocol("the version response has no version")
        TalosVersion(info.tag, info.sha, info.os, info.arch, message.platform?.name.orEmpty())
    }

    override suspend fun hostname(node: String?): String = unary(node, { GrpcMachineServiceClient(it).Hostname() }, Unit) {
        single(it.messages, node) { m -> m.metadata }.hostname
    }

    override suspend fun machineStatus(node: String?): MachineStatus {
        // The resource's id is "machine" (Talos runtime.MachineStatusID), as `talosctl get machinestatus` shows.
        val request = GetRequest(namespace = "runtime", type = "MachineStatuses.runtime.talos.dev", id = "machine")
        return unary(node, { GrpcStateClient(it).Get() }, request) { response ->
            val spec = decode(response.resource, MachineStatusSpec.ADAPTER)
            MachineStatus(
                stage = spec.stage.toStage(),
                ready = spec.status?.ready ?: false,
                unmetConditions = spec.status?.unmet_conditions.orEmpty().map { UnmetCondition(it.name, it.reason) },
            )
        }
    }

    override suspend fun services(node: String?): List<ServiceStatus> =
        unary(node, { GrpcMachineServiceClient(it).ServiceList() }, Unit) { response ->
            single(response.messages, node) { it.metadata }.services.map { info ->
                val health = info.health
                ServiceStatus(
                    id = info.id,
                    state = info.state,
                    health = when {
                        health == null || health.unknown -> ServiceHealth.UNKNOWN
                        health.healthy -> ServiceHealth.HEALTHY
                        else -> ServiceHealth.UNHEALTHY
                    },
                    healthMessage = health?.last_message.orEmpty(),
                    lastHealthChange = health?.last_change?.toTimeOrNull(),
                )
            }
        }

    override suspend fun memory(node: String?): MemoryUsage = unary(node, { GrpcMachineServiceClient(it).Memory() }, Unit) { response ->
        val info = single(response.messages, node) { it.metadata }.meminfo
            ?: throw TalosException.Protocol("the memory response has no meminfo")
        // /proc/meminfo counts kibibytes.
        MemoryUsage(info.memtotal * KIB, info.memavailable * KIB, info.memfree * KIB)
    }

    override suspend fun loadAverage(node: String?): LoadAverage = unary(node, { GrpcMachineServiceClient(it).LoadAvg() }, Unit) {
        val message = single(it.messages, node) { m -> m.metadata }
        LoadAverage(message.load1, message.load5, message.load15)
    }

    override suspend fun etcdMembers(node: String?): List<EtcdMember> =
        unary(node, { GrpcMachineServiceClient(it).EtcdMemberList() }, EtcdMemberListRequest()) { response ->
            single(response.messages, node) { it.metadata }.members.map {
                EtcdMember(it.id.toULong(), it.hostname, it.is_learner, it.peer_urls, it.client_urls)
            }
        }

    override suspend fun etcdStatus(node: String?): EtcdMemberStatus =
        unary(node, { GrpcMachineServiceClient(it).EtcdStatus() }, Unit) { response ->
            val status = single(response.messages, node) { it.metadata }.member_status
                ?: throw TalosException.Protocol("the etcd status response has no member status")
            EtcdMemberStatus(
                memberId = status.member_id.toULong(),
                leaderId = status.leader.toULong(),
                dbSizeBytes = status.db_size,
                dbSizeInUseBytes = status.db_size_in_use,
                raftIndex = status.raft_index,
                raftTerm = status.raft_term,
                isLearner = status.is_learner,
                errors = status.errors,
            )
        }

    override suspend fun clusterMembers(node: String?): List<ClusterMember> {
        val request = ListRequest(namespace = "cluster", type = "Members.cluster.talos.dev")
        return streaming(node, { GrpcStateClient(it).List() }, request) { responses ->
            responses.mapNotNull { it.resource }.map { resource ->
                val spec = decode(resource, MemberSpec.ADAPTER)
                ClusterMember(
                    id = resource.metadata?.id.orEmpty(),
                    hostname = spec.hostname,
                    machineType = spec.machine_type.toMachineType(),
                    addresses = spec.addresses.mapNotNull { ipText(it.ip) },
                    operatingSystem = spec.operating_system,
                )
            }.sortedBy { it.hostname }
        }
    }

    override suspend fun disks(node: String?): List<Disk> =
        typedList(node, RUNTIME_NAMESPACE, "Disks.block.talos.dev") { toDisk(it.metadata?.id.orEmpty(), decode(it, DiskSpec.ADAPTER)) }

    override suspend fun networkLinks(node: String?): List<NetworkLink> =
        typedList(node, NETWORK_NAMESPACE, "LinkStatuses.net.talos.dev") {
            toNetworkLink(it.metadata?.id.orEmpty(), decode(it, LinkStatusSpec.ADAPTER))
        }

    override suspend fun networkAddresses(node: String?): List<NetworkAddress> =
        typedList(node, NETWORK_NAMESPACE, "AddressStatuses.net.talos.dev") {
            toNetworkAddress(it.metadata?.id.orEmpty(), decode(it, AddressStatusSpec.ADAPTER))
        }

    override suspend fun mounts(node: String?): List<Mount> =
        // The block mounts, which `talosctl get mountstatus` shows; MountStatuses.runtime.talos.dev (`talosctl get
        // mounts`) is a copy of some of them that Talos keeps for older consumers.
        typedList(node, RUNTIME_NAMESPACE, "MountStatuses.block.talos.dev") {
            toMount(it.metadata?.id.orEmpty(), decode(it, BlockMountStatusSpec.ADAPTER))
        }

    override suspend fun resource(namespace: String, type: String, id: String, node: String?): TalosResource {
        require(namespace.isNotBlank() && type.isNotBlank() && id.isNotBlank()) { "namespace, type and id must not be blank" }
        val request = GetRequest(namespace = namespace, type = type, id = id)
        return withKnownType(node, type) {
            unary(node, { GrpcStateClient(it).Get() }, request) { response ->
                (response.resource ?: throw TalosException.Protocol("the response has no resource")).toTalosResource()
            }
        }
    }

    override suspend fun resources(namespace: String, type: String, node: String?): List<TalosResource> {
        require(namespace.isNotBlank() && type.isNotBlank()) { "namespace and type must not be blank" }
        return typedList(node, namespace, type) { it.toTalosResource() }
    }

    /** Every resource of [type] in [namespace], sorted by id and then decoded by [map]. */
    private suspend fun <T> typedList(node: String?, namespace: String, type: String, map: (Resource) -> T): List<T> {
        val request = ListRequest(namespace = namespace, type = type)
        return withKnownType(node, type) {
            // The specs, in protobuf and YAML, and the labels and annotations are what makes a list of resources large.
            streaming(
                node,
                { GrpcStateClient(it).List() },
                request,
                weigh = { it.weight() },
                maxWeight = MAX_LISTED_BYTES,
            ) { responses ->
                responses.mapNotNull { it.resource }.sortedBy { it.metadata?.id.orEmpty() }.map(map)
            }
        }
    }

    /**
     * Runs [block], a call for a resource of [type], and turns its [TalosException.PermissionDenied] into
     * [TalosException.UnknownResourceType] when the node has no definition of [type]. apid's access policy
     * (`internal/app/resources/access.go` of Talos 1.12 to 1.14 and v1.15.0-rc.0) looks the definition up before anything else and
     * answers a type it does not know with `PERMISSION_DENIED` ("not supported"), as it answers a type the role may
     * not read and a namespace it does not have; the definition tells them apart. A `NOT_FOUND` comes only after
     * the definition was found, so it is left as it is.
     */
    private suspend fun <T> withKnownType(node: String?, type: String, block: suspend () -> T): T = try {
        block()
    } catch (e: TalosException.PermissionDenied) {
        if (hasDefinition(node, type) != false) throw e
        throw TalosException.UnknownResourceType(type, e.message ?: "unknown resource type")
    }

    /** Whether [node] has a definition of [type]; null when that cannot be told. */
    private suspend fun hasDefinition(node: String?, type: String): Boolean? {
        // The id of a definition is its type in lower case, as `talosctl get rd` lists them.
        val request = GetRequest(namespace = "meta", type = "ResourceDefinitions.meta.cosi.dev", id = type.lowercase())
        return try {
            unary(node, { GrpcStateClient(it).Get() }, request) { true }
        } catch (e: TalosException.NotFound) {
            false
        } catch (e: TalosException) {
            null
        }
    }

    override suspend fun logIds(node: String?): List<String> =
        unary(node, { GrpcMachineServiceClient(it).LogsContainers() }, Unit) { response ->
            single(response.messages, node) { it.metadata }.ids.sorted()
        }

    override fun logs(id: String, node: String?, follow: Boolean, tailLines: Int?, limits: LogLimits): Flow<LogLine> =
        logs(id, node, follow, tailLines, LogNamespace.SYSTEM, limits)

    /** [logs] of any [namespace]. */
    fun logs(
        id: String,
        node: String?,
        follow: Boolean,
        tailLines: Int?,
        namespace: LogNamespace,
        limits: LogLimits,
    ): Flow<LogLine> {
        require(id.isNotBlank()) { "the log id must not be blank" }
        require(tailLines == null || tailLines >= 0) { "tailLines must not be negative" }
        val request = LogsRequest(
            namespace = when (namespace) {
                LogNamespace.SYSTEM -> "system"
                LogNamespace.KUBERNETES -> "k8s.io"
            },
            id = id,
            driver = when (namespace) {
                LogNamespace.SYSTEM -> ContainerDriver.CONTAINERD
                LogNamespace.KUBERNETES -> ContainerDriver.CRI
            },
            follow = follow,
            // Talos reads a negative number as "from the beginning" and 0, the protobuf default, as "no old line".
            tail_lines = tailLines ?: -1,
        )
        return lines(node, follow, limits, { GrpcMachineServiceClient(it).Logs() }, request)
    }

    override fun dmesg(node: String?, follow: Boolean, onlyNew: Boolean, limits: LogLimits): Flow<LogLine> =
        // Talos calls it "tail": skip to the end of the kernel buffer.
        lines(node, follow, limits, { GrpcMachineServiceClient(it).Dmesg() }, DmesgRequest(follow = follow, tail = onlyNew))

    /**
     * The writer of this client, see [writer]: an inner object over this client's own transports, endpoints and
     * identity, which asks [check] before each endpoint attempt.
     *
     * The only opt-in to [TalosWriteApi] in the client's main code. The Writer below carries the marker itself, so
     * building one anywhere else does not compile without an opt-in of its own; ClientWritesApiTest holds the code to
     * that.
     */
    @OptIn(TalosWriteApi::class)
    internal fun newWriter(check: SendCheck): TalosWriter = Writer(check)

    // Marked, not opted in: a construction of it anywhere but newWriter does not compile without an opt-in of its own.
    @TalosWriteApi
    private inner class Writer(private val check: SendCheck) : TalosWriter {
        override suspend fun reboot(node: String, mode: RebootMode): WriteAccepted {
            val request = RebootRequest(
                mode = when (mode) {
                    RebootMode.DEFAULT -> RebootRequest.Mode.DEFAULT
                    RebootMode.POWERCYCLE -> RebootRequest.Mode.POWERCYCLE
                },
            )
            val described = Described(WriteAction.REBOOT, node, mode, force = false, image = null, stage = false)
            return write(described, check, callTimeout, unknownIsRefusal = true, REBOOT, request) { response ->
                WriteAccepted(only(response.messages, node) { it.metadata }.actor_id, "")
            }
        }

        override suspend fun shutdown(node: String, force: Boolean): WriteAccepted {
            val described = Described(WriteAction.SHUTDOWN, node, rebootMode = null, force = force, image = null, stage = false)
            return write(
                described,
                check,
                callTimeout,
                unknownIsRefusal = true,
                SHUTDOWN,
                ShutdownRequest(force = force),
            ) {
                WriteAccepted(only(it.messages, node) { m -> m.metadata }.actor_id, "")
            }
        }

        override suspend fun upgrade(
            node: String,
            image: String,
            stage: Boolean,
            force: Boolean,
            rebootMode: RebootMode,
            timeout: Duration,
        ): WriteAccepted {
            requireUpgrade(image, timeout)
            val request = UpgradeRequest(
                image = image,
                // Talos skips the etcd checks for "preserve" too; it is never set, so only force skips them.
                preserve = false,
                stage = stage,
                force = force,
                reboot_mode = when (rebootMode) {
                    RebootMode.DEFAULT -> UpgradeRequest.RebootMode.DEFAULT
                    RebootMode.POWERCYCLE -> UpgradeRequest.RebootMode.POWERCYCLE
                },
            )
            val described = Described(WriteAction.UPGRADE, node, rebootMode, force, image, stage)
            // A staged upgrade writes its image to the node's META before it can fail: an UNKNOWN then may have left
            // that behind, and the next reboot installs it.
            return write(described, check, timeout, unknownIsRefusal = !stage, UPGRADE, request) { response ->
                val message = only(response.messages, node) { it.metadata }
                WriteAccepted(message.actor_id, message.ack)
            }
        }
    }

    /** What a write sends, but for the endpoint and the attempt: [outgoing] adds them for one endpoint attempt. */
    private class Described(
        val action: WriteAction,
        val node: String,
        val rebootMode: RebootMode?,
        val force: Boolean,
        val image: String?,
        val stage: Boolean,
    ) {
        fun outgoing(transport: TalosTransport, attempt: Int) =
            OutgoingWrite(action, node, transport.endpoint.toString(), transport.trust, rebootMode, force, image, stage, attempt)
    }

    override fun close() {
        // First of all, so that whatever the close breaks finds the client closed and says so. Once: a second close finds the job complete.
        if (closed.complete()) onClose()
    }

    // ---- calls ------------------------------------------------------------------------------------------------

    private suspend fun <S : Any, R : Any, T> unary(
        node: String?,
        call: (GrpcClient) -> GrpcCall<S, R>,
        request: S,
        map: (R) -> T,
    ): T {
        val metadata = metadataFor(node)
        return onEndpoints(map) { client ->
            val grpcCall = call(client)
            grpcCall.requestMetadata = metadata
            grpcCall.execute(request)
        }
    }

    /**
     * A server stream read to its end, at most [MAX_STREAMED_MESSAGES] messages. With [weigh], the messages also
     * weigh at most [maxWeight] together: what a message weighs is counted as it arrives.
     */
    private suspend fun <S : Any, R : Any, T> streaming(
        node: String?,
        call: (GrpcClient) -> GrpcStreamingCall<S, R>,
        request: S,
        weigh: ((R) -> Long)? = null,
        maxWeight: Long = Long.MAX_VALUE,
        map: (List<R>) -> T,
    ): T {
        val metadata = metadataFor(node)
        // Read off the caller's dispatcher too: a list may be 10,000 messages.
        return onEndpoints(map) { client -> offCaller { receiveAll(call(client), metadata, request, weigh, maxWeight) } }
    }

    private suspend fun <S : Any, R : Any> receiveAll(
        grpcCall: GrpcStreamingCall<S, R>,
        metadata: Map<String, String>,
        request: S,
        weigh: ((R) -> Long)?,
        maxWeight: Long,
    ): List<R> {
        val responses = mutableListOf<R>()
        var weight = 0L
        readStream(grpcCall, metadata, request, idleTimeout = null) { response ->
            responses += response
            if (responses.size > MAX_STREAMED_MESSAGES) {
                throw TalosException.Protocol("the server streamed more than $MAX_STREAMED_MESSAGES messages")
            }
            if (weigh != null) {
                weight += weigh(response)
                if (weight > maxWeight) throw TalosException.Protocol("the resources listed exceed $maxWeight bytes")
            }
        }
        return responses
    }

    /**
     * Runs [block] on [Dispatchers.Default], not on the caller's dispatcher, which may be a UI thread: an answer may be
     * 32 MiB. A failure comes back as a value and is thrown in the caller's context as it is. Thrown across
     * `withContext` it would arrive as a copy on the JVM (the stack trace recovery of kotlinx.coroutines), without its
     * suppressed exceptions.
     */
    private suspend fun <T> offCaller(block: suspend () -> T): T = withContext(Dispatchers.Default) {
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }.getOrThrow()

    /**
     * A stream of [Data] as a cold flow of lines. A coroutine reads the call into a [LineBuffer] at the pace of the
     * node; the collector takes from the buffer at its own.
     */
    private fun <S : Any> lines(
        node: String?,
        follow: Boolean,
        limits: LogLimits,
        call: (GrpcClient) -> GrpcStreamingCall<S, Data>,
        request: S,
    ): Flow<LogLine> {
        val metadata = metadataFor(node)
        return flow {
            coroutineScope {
                val buffer = LineBuffer(limits.maxBufferedBytes)
                // Splitting and decoding stay off the collector's thread, which may be a UI thread.
                launch(Dispatchers.Default) { readLines(metadata, follow, limits, call, request, buffer) }
                while (true) emit(buffer.take() ?: break)
            }
        }
    }

    /**
     * Reads the stream from the first endpoint that answers into [buffer] and ends the buffer, with the failure if
     * there is one. Returns normally in every case but cancellation.
     */
    private suspend fun <S : Any> readLines(
        metadata: Map<String, String>,
        follow: Boolean,
        limits: LogLimits,
        call: (GrpcClient) -> GrpcStreamingCall<S, Data>,
        request: S,
        buffer: LineBuffer,
    ) {
        // The call goes out only with a place: one that waits is not in anybody's queue and leaves at once when its
        // collector does.
        takeStreamPlace(wait = if (follow) null else callTimeout)?.let {
            buffer.end(it)
            return
        }
        try {
            buffer.end(readFromEndpoints(metadata, follow, limits, call, request, buffer))
        } finally {
            streamPlaces.release()
        }
    }

    /**
     * Takes one of the places for log streams, waiting for [wait] at most, without end when that is null. Null when
     * the caller has a place and has to release it, else why it has none.
     */
    private suspend fun takeStreamPlace(wait: Duration?): TalosException? {
        if (streamPlaces.tryAcquire()) return null
        // The semaphore keeps its word under cancellation (no place without a normal return), a scope that ends
        // does not: it may throw although its block went through. So the block says what it got.
        var taken = false
        try {
            coroutineScope {
                val onClientClosed = closed.invokeOnCompletion { cancel() }
                try {
                    if (wait == null) {
                        streamPlaces.acquire()
                        taken = true
                    } else {
                        withTimeout(wait) {
                            streamPlaces.acquire()
                            taken = true
                        }
                    }
                } finally {
                    onClientClosed.dispose()
                }
            }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) {
                // The collector left.
                if (taken) streamPlaces.release()
                throw e
            }
            if (taken) return null
            return when {
                closed.isCompleted -> clientClosed()
                else -> TalosException.DeadlineExceeded("no log stream became free within $wait: $maxLogStreams are running")
            }
        }
        return null
    }

    /** The stream from the first endpoint that answers, into [buffer]. Returns how it failed, null when it ended. */
    private suspend fun <S : Any> readFromEndpoints(
        metadata: Map<String, String>,
        follow: Boolean,
        limits: LogLimits,
        call: (GrpcClient) -> GrpcStreamingCall<S, Data>,
        request: S,
        buffer: LineBuffer,
    ): TalosException? {
        val start = preferred
        val unreachable = mutableListOf<TalosException.Unavailable>()
        for (offset in transports.indices) {
            val index = (start + offset) % transports.size
            val endpoint = transports[index].endpoint
            val splitter = LineSplitter(limits.maxLineBytes)
            // Whether a message arrived, and whether the endpoint answered at all (a gRPC status is an answer too).
            var delivered = false
            var answered = false
            currentCoroutineContext().ensureActive()
            if (closed.isCompleted) return clientClosed(unreachable)
            val failure: TalosException? = try {
                readStream(call(transports[index].streams), metadata, request, idleTimeout = if (follow) null else callTimeout) { data ->
                    delivered = true
                    answered = true
                    @Suppress("DEPRECATION")
                    val error = data.metadata?.error.orEmpty()
                    if (error.isNotEmpty()) throw TalosException.Failed("UNKNOWN", error)
                    buffer.add(splitter.feed(data.common_bytes))
                }
                buffer.add(listOfNotNull(splitter.finish()))
                answered = true
                null
            } catch (e: CancellationException) {
                // The collector left. A cancellation that is not ours is the call's: it must not look like the end.
                currentCoroutineContext().ensureActive()
                if (closed.isCompleted) clientClosed(unreachable) else TalosException.Unavailable("the stream from $endpoint was cancelled")
            } catch (e: TalosException) {
                e
            } catch (e: GrpcException) {
                answered = true
                e.toTalosException(endpoint)
            } catch (e: IOException) {
                e.refusedPath()?.let { throw notAllowed(it, e) }
                currentCoroutineContext().ensureActive()
                val why = e.message ?: e::class.simpleName
                val unavailable = when {
                    closed.isCompleted -> clientClosed(unreachable, e)
                    delivered -> TalosException.Unavailable("the stream from $endpoint broke: $why", e)
                    e.isTlsVersionRefused() -> tlsVersionUnsupported(endpoint, e)
                    e.isServerNameRefused() -> serverNameMismatch(endpoint, e)
                    // The node sends nothing, not even response headers, before the first message: an endpoint
                    // that is out of reach and a quiet stream that broke look the same from here.
                    else -> TalosException.Unavailable("cannot reach $endpoint, or its stream broke before the first message: $why", e)
                }
                if (!delivered && !closed.isCompleted) {
                    // Nothing was delivered, so nothing is repeated: the next endpoint may answer.
                    unreachable += unavailable
                    continue
                }
                unavailable
            } catch (e: Exception) {
                TalosException.Protocol("unexpected answer from $endpoint: ${e::class.simpleName}", e)
            }
            if (answered) preferred = index
            return failure
        }
        currentCoroutineContext().ensureActive()
        return if (closed.isCompleted) clientClosed(unreachable) else unreachable.report()
    }

    /**
     * Runs one streaming call and hands every message to [onMessage]. The call is cancelled on every way out, so a
     * collector that leaves closes the HTTP/2 stream, and when the client is closed.
     *
     * @param idleTimeout how long the server may send nothing; null for a followed stream.
     * @throws TalosException.DeadlineExceeded when the server sent nothing for [idleTimeout].
     */
    private suspend fun <S : Any, R : Any> readStream(
        grpcCall: GrpcStreamingCall<S, R>,
        metadata: Map<String, String>,
        request: S,
        idleTimeout: Duration?,
        onMessage: suspend (R) -> Unit,
    ) {
        grpcCall.requestMetadata = metadata
        val onClientClosed = closed.invokeOnCompletion { grpcCall.cancel() }
        try {
            coroutineScope {
                val (send, receive) = grpcCall.executeIn(this)
                // A close that came between the two lines above found no call to cancel.
                if (closed.isCompleted) grpcCall.cancel()
                try {
                    send.send(request)
                    send.close()
                    while (true) {
                        val result = if (idleTimeout == null) {
                            receive.receiveCatching()
                        } else {
                            withTimeoutOrNull(idleTimeout) { receive.receiveCatching() }
                                ?: throw TalosException.DeadlineExceeded("the stream sent nothing for $idleTimeout")
                        }
                        if (result.isClosed) {
                            result.exceptionOrNull()?.let { throw it }
                            break
                        }
                        onMessage(result.getOrThrow())
                    }
                } finally {
                    // Wire cancels the HTTP call when the response channel is cancelled, and frees the thread that
                    // waits to hand over the next message.
                    receive.cancel()
                    grpcCall.cancel()
                }
            }
        } finally {
            onClientClosed.dispose()
        }
    }

    /**
     * Runs [ask] on one endpoint after the other until one answers, each for [callTimeout] at most, and decodes the answer
     * with [map]. An answer that has arrived whole is decoded whatever the time says: the endpoint did answer.
     */
    private suspend fun <A, T> onEndpoints(map: (A) -> T, ask: suspend (GrpcClient) -> A): T {
        val start = preferred
        val unreachable = mutableListOf<TalosException.Unavailable>()
        for (offset in transports.indices) {
            val index = (start + offset) % transports.size
            val endpoint = transports[index].endpoint
            val client = transports[index].calls
            stopIfOver(unreachable)
            try {
                val answer = withTimeout(callTimeout) { ask(client) }
                val result = offCaller { map(answer) }
                preferred = index
                return result
            } catch (e: TimeoutCancellationException) {
                // A timeout the caller put around the call cancels this coroutine and arrives as the same exception.
                // It is the caller's, not a deadline of the call.
                stopIfOver(unreachable)
                throw TalosException.DeadlineExceeded("$endpoint did not answer within $callTimeout")
            } catch (e: CancellationException) {
                // The caller's, unless the close cancelled the call: that must not look like the caller leaving.
                stopIfOver(unreachable)
                throw e
            } catch (e: TalosException) {
                throw e
            } catch (e: GrpcException) {
                throw e.toTalosException(endpoint)
            } catch (e: IOException) {
                e.refusedPath()?.let { throw notAllowed(it, e) }
                // The endpoint itself is out of reach: the next one may not be.
                unreachable += when {
                    e.isTlsVersionRefused() -> tlsVersionUnsupported(endpoint, e)
                    e.isServerNameRefused() -> serverNameMismatch(endpoint, e)
                    else -> TalosException.Unavailable("cannot reach $endpoint: ${e.message ?: e::class.simpleName}", e)
                }
            } catch (e: Exception) {
                throw TalosException.Protocol("unexpected answer from $endpoint: ${e::class.simpleName}", e)
            }
        }
        throw failed(unreachable)
    }

    /**
     * Throws when there is nothing to go on for: first the cancellation of a caller that left, which passes through
     * whatever else happened, then [TalosException.ClientClosed] for a closed client.
     */
    private suspend fun stopIfOver(unreachable: List<TalosException.Unavailable>) {
        currentCoroutineContext().ensureActive()
        if (closed.isCompleted) throw clientClosed(unreachable)
    }

    /** How a call ends that no endpoint took, each with a failure of its own, see [stopIfOver]. */
    private suspend fun failed(unreachable: List<TalosException.Unavailable>): TalosException.Unavailable {
        stopIfOver(unreachable)
        return unreachable.report()
    }

    /**
     * A write: sent at most once. It moves on to the next endpoint only when the transport says that the request did
     * not leave ([RequestNotSentException], a TLS version refused in the handshake, or a certificate that does not
     * name the host). A status is a refusal only
     * when it is one of [REFUSAL_STATUSES], or `UNKNOWN` with [unknownIsRefusal]; every other status, every other
     * way the call can fail and an answer that cannot be read are [TalosException.UnknownOutcome].
     *
     * Every write goes over the transport's [TalosTransport.streams], which queues no call behind others: once [check]
     * has allowed an attempt, nothing but the connect and the TLS handshake comes before the request leaves. Over
     * [TalosTransport.calls], whose dispatcher runs five calls per endpoint at a time, a write could wait behind
     * reads after the check said yes. That client also has no read or call timeout of its own, which an upgrade,
     * answered only after minutes, needs; [timeout] bounds every write.
     *
     * @param unknownIsRefusal whether `UNKNOWN`, the status of a plain error of a Talos handler, means that nothing
     *   happened: true for a call whose handler fails only before it acts.
     */
    private suspend fun <S : Any, R : Any> write(
        write: Described,
        check: SendCheck,
        timeout: Duration,
        unknownIsRefusal: Boolean,
        method: GrpcMethod<S, R>,
        request: S,
        map: (R) -> WriteAccepted,
    ): WriteAccepted {
        val node = write.node
        // The node is checked before anything else, the check included.
        val metadata = metadataFor(node)
        val start = preferred
        val unreachable = mutableListOf<TalosException.Unavailable>()
        for (offset in transports.indices) {
            val index = (start + offset) % transports.size
            val transport = transports[index]
            val endpoint = transport.endpoint
            // A closed client sends nothing, and its writer does not ask the check for it; nor for a caller that left.
            stopIfOver(unreachable)
            // The caller's last word, right before this attempt is handed to the transport; nothing that waits comes
            // between the two. A refusal ends the write: no further endpoint is tried.
            check.ask(write.outgoing(transport, attempt = offset + 1), unreachable)
            val answer = try {
                withTimeout(timeout) {
                    val grpcCall = transport.streams.newCall(method)
                    // The write gate, which only this line attaches: a guarded transport lets no write out without it.
                    grpcCall.requestMetadata = if (transport.guarded) metadata + (WRITE_GATE_HEADER to WRITE_GATE) else metadata
                    grpcCall.execute(request)
                }
            } catch (e: TimeoutCancellationException) {
                // A timeout the caller put around the call is the caller's, as for every call.
                currentCoroutineContext().ensureActive()
                throw TalosException.UnknownOutcome(
                    null,
                    "$endpoint did not answer within $timeout; the write may have reached $node",
                    if (closed.isCompleted) clientClosed(unreachable) else null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: GrpcException) {
                val failure = e.toTalosException(endpoint)
                val refused = e.grpcStatus in REFUSAL_STATUSES || (unknownIsRefusal && e.grpcStatus == GrpcStatus.UNKNOWN)
                if (!refused) {
                    throw TalosException.UnknownOutcome(
                        e.grpcStatus.name,
                        "${e.grpcStatus.name} does not say whether $node acted on the write: ${failure.message}",
                        failure,
                    )
                }
                throw failure
            } catch (e: IOException) {
                // Refused by the transport before anything left: the outcome is certain, as with NotSent, but it is a
                // fault of this library, so no further endpoint is tried.
                e.refusedPath()?.let { throw notAllowed(it, e).also { failure -> unreachable.forEach(failure::addSuppressed) } }
                // A caller that left gets its cancellation, also when the call broke at the same moment.
                currentCoroutineContext().ensureActive()
                val why = e.message ?: e::class.simpleName
                when {
                    e.isTlsVersionRefused() -> unreachable += tlsVersionUnsupported(endpoint, e)
                    e.isServerNameRefused() -> unreachable += serverNameMismatch(endpoint, e)
                    e.isNotSent() -> unreachable += TalosException.Unavailable("cannot reach $endpoint: $why", e)
                    else -> throw TalosException.UnknownOutcome(
                        null,
                        "the call to $endpoint broke after the write to $node may have left: $why",
                        if (closed.isCompleted) {
                            clientClosed(unreachable, e)
                        } else {
                            TalosException.Unavailable("the call to $endpoint broke: $why", e)
                        },
                    )
                }
                // Nothing left: the next endpoint may be reachable.
                continue
            } catch (e: Exception) {
                throw TalosException.UnknownOutcome(
                    null,
                    "unexpected answer from $endpoint to the write to $node",
                    TalosException.Protocol("unexpected answer from $endpoint: ${e::class.simpleName}", e),
                )
            }
            preferred = index
            return try {
                map(answer)
            } catch (e: TalosException) {
                // The node answered OK, or a proxy reported a failure in the answer: either way, what the node did is
                // not known for sure.
                throw TalosException.UnknownOutcome(null, "the answer of $node to the write cannot be trusted: ${e.message}", e)
            }
        }
        throw failed(unreachable)
    }

    private fun metadataFor(node: String?): Map<String, String> = if (node == null) emptyMap() else nodeMetadata(node)

    companion object {
        val DEFAULT_CALL_TIMEOUT: Duration = 15.seconds

        /**
         * How long [TalosWriter.upgrade] waits for the node's answer unless told otherwise: the default of its
         * `timeout`, which is a literal in talos-kmp-writes; a test holds the two together.
         */
        val DEFAULT_UPGRADE_TIMEOUT: Duration = 5.minutes

        /** How many log streams one client runs at a time unless told otherwise. */
        const val DEFAULT_MAX_LOG_STREAMS: Int = 64
        private const val KIB = 1024L
        private const val MAX_STREAMED_MESSAGES = 10_000

        /**
         * What one list of resources may take: 32 MiB of specs, protobuf bytes plus YAML characters, and characters of
         * labels and annotations.
         */
        private const val MAX_LISTED_BYTES = 32L * 1024 * 1024
        private const val RUNTIME_NAMESPACE = "runtime"
        private const val NETWORK_NAMESPACE = "network"
    }
}

// Talos marks the per-message metadata deprecated, but apid still reports a failed node in it.
@Suppress("DEPRECATION")
private fun <M> single(messages: List<M>, node: String?, metadata: (M) -> Metadata?): M {
    val message = messages.firstOrNull()
        ?: throw TalosException.Protocol("the response has no message${node?.let { " for $it" }.orEmpty()}")
    val error = metadata(message)?.error.orEmpty()
    if (error.isNotEmpty()) throw TalosException.Failed("UNKNOWN", error)
    return message
}

private fun <T : Any> decode(resource: Resource?, adapter: com.squareup.wire.ProtoAdapter<T>): T {
    val bytes = resource?.spec?.proto_spec ?: throw TalosException.Protocol("the resource has no spec")
    if (bytes.size == 0 && resource.spec?.yaml_spec?.isNotEmpty() == true) {
        throw TalosException.Protocol("the resource has only a YAML spec")
    }
    return try {
        adapter.decode(bytes)
    } catch (e: IOException) {
        throw TalosException.Protocol("the resource spec cannot be decoded", e)
    }
}

/** The size of a listed resource: its spec's protobuf bytes and YAML characters, and its labels and annotations. */
private fun ListResponse.weight(): Long {
    val metadata = resource?.metadata
    val maps = listOf(metadata?.labels.orEmpty(), metadata?.annotations.orEmpty())
    return (resource?.spec?.proto_spec?.size ?: 0).toLong() + (resource?.spec?.yaml_spec?.length ?: 0) +
        maps.sumOf { map -> map.entries.sumOf { (key, value) -> key.length.toLong() + value.length } }
}

/**
 * The statuses that are the node's refusal of a write, given before it acted: the role, the client certificate, a
 * precondition such as container mode, an invalid request, a call or node the server does not have. Every other
 * status leaves the outcome of a write unknown (`UNKNOWN` aside for some calls, see `write`): a deadline, a connection
 * lost between apid and the node, a call cancelled, an error of the transport, and statuses that Talos does not use
 * for these calls (`RESOURCE_EXHAUSTED`, `ABORTED`, ...), whose meaning for them nobody checked.
 */
private val REFUSAL_STATUSES = setOf(
    GrpcStatus.PERMISSION_DENIED,
    GrpcStatus.UNAUTHENTICATED,
    GrpcStatus.FAILED_PRECONDITION,
    GrpcStatus.INVALID_ARGUMENT,
    GrpcStatus.UNIMPLEMENTED,
    GrpcStatus.NOT_FOUND,
)

/**
 * The write methods of `machine.MachineService`. They are built here, not generated into `GrpcMachineServiceClient`
 * of talos-kmp-api, so that nothing public sends a write around `GrpcTalosClient.write` and its rules.
 */
private val REBOOT = GrpcMethod("/machine.MachineService/Reboot", RebootRequest.ADAPTER, RebootResponse.ADAPTER)
private val SHUTDOWN = GrpcMethod("/machine.MachineService/Shutdown", ShutdownRequest.ADAPTER, ShutdownResponse.ADAPTER)
private val UPGRADE = GrpcMethod("/machine.MachineService/Upgrade", UpgradeRequest.ADAPTER, UpgradeResponse.ADAPTER)
private val WRITE_PATHS = setOf(REBOOT.path, SHUTDOWN.path, UPGRADE.path)

/**
 * The methods of apid this client reads with, and the only ones a guarded transport lets out without the write gate.
 * ReadEntriesTest calls every read entry of the public API against this same set.
 */
internal val READ_PATHS: Set<String> = setOf(
    "/machine.MachineService/Version",
    "/machine.MachineService/Hostname",
    "/machine.MachineService/ServiceList",
    "/machine.MachineService/Memory",
    "/machine.MachineService/LoadAvg",
    "/machine.MachineService/EtcdMemberList",
    "/machine.MachineService/EtcdStatus",
    "/machine.MachineService/LogsContainers",
    "/machine.MachineService/Logs",
    "/machine.MachineService/Dmesg",
    "/cosi.resource.State/Get",
    "/cosi.resource.State/List",
)

/** The metadata that carries the write gate from `write` to a guarded transport, which takes it off. */
internal const val WRITE_GATE_HEADER: String = "talos-kmp-write-gate"

/**
 * The write gate: random for each process and private to this file, so only `write` can attach it. It guards against
 * a mistake in this library, such as a read that sends a write method through the raw transport; reflection or
 * code written to get round it gets round it.
 */
private val WRITE_GATE: String = Random.nextBytes(16).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

/**
 * Whether a guarded transport lets a request for [path] out: a read method of [READ_PATHS] without a write gate, or
 * one of the three write methods with the write gate [gate] that `write` attached.
 */
internal fun admits(path: String, gate: String?): Boolean {
    if (gate == null) return path in READ_PATHS
    return gate == WRITE_GATE && path in WRITE_PATHS
}

/** The path a guarded transport refused, if it refused this call. */
private fun IOException.refusedPath(): String? =
    generateSequence<Throwable>(this) { it.cause }.take(MAX_CAUSES).filterIsInstance<PathRefusedException>().firstOrNull()?.path

private fun notAllowed(path: String, cause: IOException) = TalosFenceRefusedException(path, cause)

/**
 * The one message of the answer to a write, which apid sends for a call to one node; none or more than one is
 * [TalosException.Protocol]. An error in its metadata is [TalosException.Failed], as in [single].
 */
@Suppress("DEPRECATION")
private fun <M> only(messages: List<M>, node: String, metadata: (M) -> Metadata?): M {
    if (messages.size != 1) throw TalosException.Protocol("the answer for $node has ${messages.size} messages, not one")
    return single(messages, node, metadata)
}

/** Whether the transport says that the request did not leave. */
private fun IOException.isNotSent(): Boolean =
    generateSequence<Throwable>(this) { it.cause }.take(MAX_CAUSES).any { it is RequestNotSentException }

/**
 * Whether the transport says that the server refused the handshake for its TLS version. It says so only for a call
 * whose request did not leave: a write may move on.
 */
private fun IOException.isTlsVersionRefused(): Boolean =
    generateSequence<Throwable>(this) { it.cause }.take(MAX_CAUSES).any { it is TlsVersionRefusedException }

/**
 * Whether the transport says that the server's certificate does not name the host dialled. It says so only for a call
 * whose request did not leave: a write may move on.
 */
private fun IOException.isServerNameRefused(): Boolean = serverNameRefusal() != null

private fun IOException.serverNameRefusal(): ServerNameRefusedException? =
    generateSequence<Throwable>(this) { it.cause }.take(MAX_CAUSES).filterIsInstance<ServerNameRefusedException>().firstOrNull()

private const val MAX_CAUSES = 16

private fun tlsVersionUnsupported(endpoint: TalosEndpoint, cause: IOException) =
    TalosException.TlsVersionUnsupported("$endpoint does not speak TLS 1.3, the only version this client accepts", cause)

private fun serverNameMismatch(endpoint: TalosEndpoint, cause: IOException): TalosException.ServerNameMismatch {
    val names = cause.serverNameRefusal()?.certificateNames.orEmpty()
    val has = if (names.isEmpty()) "no host" else names.joinToString(", ")
    val message = "the certificate of $endpoint does not name ${endpoint.host}; it names $has"
    return TalosException.ServerNameMismatch(endpoint, names, message, cause)
}

/**
 * The failure to report when no endpoint answered, with those of the other endpoints as suppressed exceptions: an
 * endpoint that does not speak TLS 1.3, or whose certificate does not name it, is a setup to fix and says more than
 * one out of reach, which may come back. So the first that does not speak TLS 1.3 (something that is not apid, most
 * likely), else the first whose certificate does not name it; otherwise the last failure.
 */
internal fun List<TalosException.Unavailable>.report(): TalosException.Unavailable {
    val reported = firstOrNull { it is TalosException.TlsVersionUnsupported }
        ?: firstOrNull { it is TalosException.ServerNameMismatch }
        ?: lastOrNull()
        ?: return TalosException.Unavailable("no Talos endpoint answered")
    for (other in this) if (other !== reported) reported.addSuppressed(other)
    return reported
}

internal fun GrpcException.toTalosException(endpoint: TalosEndpoint): TalosException {
    val text = grpcMessage?.takeIf { it.isNotBlank() } ?: "${grpcStatus.name} from $endpoint"
    return when (grpcStatus) {
        GrpcStatus.UNAUTHENTICATED -> TalosException.Unauthenticated(text)
        GrpcStatus.PERMISSION_DENIED -> TalosException.PermissionDenied(text)
        GrpcStatus.NOT_FOUND -> TalosException.NotFound(text)
        GrpcStatus.DEADLINE_EXCEEDED -> TalosException.DeadlineExceeded(text)
        GrpcStatus.UNAVAILABLE -> TalosException.Unavailable(text)
        else -> TalosException.Failed(grpcStatus.name, text)
    }
}

private fun RuntimeMachineStage.toStage(): MachineStage = when (this) {
    RuntimeMachineStage.MACHINE_STAGE_BOOTING -> MachineStage.BOOTING
    RuntimeMachineStage.MACHINE_STAGE_INSTALLING -> MachineStage.INSTALLING
    RuntimeMachineStage.MACHINE_STAGE_MAINTENANCE -> MachineStage.MAINTENANCE
    RuntimeMachineStage.MACHINE_STAGE_RUNNING -> MachineStage.RUNNING
    RuntimeMachineStage.MACHINE_STAGE_REBOOTING -> MachineStage.REBOOTING
    RuntimeMachineStage.MACHINE_STAGE_SHUTTING_DOWN -> MachineStage.SHUTTING_DOWN
    RuntimeMachineStage.MACHINE_STAGE_RESETTING -> MachineStage.RESETTING
    RuntimeMachineStage.MACHINE_STAGE_UPGRADING -> MachineStage.UPGRADING
    else -> MachineStage.UNKNOWN
}

private fun ProtoMachineType.toMachineType(): MachineType = when (this) {
    ProtoMachineType.TYPE_INIT -> MachineType.INIT
    ProtoMachineType.TYPE_CONTROL_PLANE -> MachineType.CONTROL_PLANE
    ProtoMachineType.TYPE_WORKER -> MachineType.WORKER
    else -> MachineType.UNKNOWN
}

/** IPv4 dotted or IPv6 (RFC 5952 compressed) text of raw address bytes; null for any other length. */
internal fun ipText(bytes: ByteString): String? = when (bytes.size) {
    4 -> (0 until 4).joinToString(".") { (bytes[it].toInt() and 0xff).toString() }
    16 -> {
        val groups = IntArray(8) { ((bytes[2 * it].toInt() and 0xff) shl 8) or (bytes[2 * it + 1].toInt() and 0xff) }
        // The longest run of two or more zero groups becomes "::".
        var bestStart = -1
        var bestLength = 1
        var i = 0
        while (i < 8) {
            if (groups[i] == 0) {
                var j = i
                while (j < 8 && groups[j] == 0) j++
                if (j - i > bestLength) {
                    bestStart = i
                    bestLength = j - i
                }
                i = j
            } else {
                i++
            }
        }
        if (bestStart < 0) {
            groups.joinToString(":") { it.toString(16) }
        } else {
            val head = groups.copyOfRange(0, bestStart).joinToString(":") { it.toString(16) }
            val tail = groups.copyOfRange(bestStart + bestLength, 8).joinToString(":") { it.toString(16) }
            "$head::$tail"
        }
    }
    else -> null
}
