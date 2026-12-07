package io.github.johnnycube.taloskmp.client

import com.squareup.wire.GrpcCall
import com.squareup.wire.GrpcClient
import com.squareup.wire.GrpcException
import com.squareup.wire.GrpcStatus
import com.squareup.wire.GrpcStreamingCall
import cosi.resource.GetRequest
import cosi.resource.GrpcStateClient
import cosi.resource.ListRequest
import cosi.resource.Resource
import dev.talos.api.common.Metadata
import dev.talos.api.machine.EtcdMemberListRequest
import dev.talos.api.machine.GrpcMachineServiceClient
import dev.talos.api.resource.definitions.cluster.MemberSpec
import dev.talos.api.resource.definitions.enums.RuntimeMachineStage
import dev.talos.api.resource.definitions.runtime.MachineStatusSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import okio.ByteString
import okio.IOException
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import dev.talos.api.resource.definitions.enums.MachineType as ProtoMachineType

/**
 * [TalosClient] over gRPC. One [GrpcClient] per endpoint: a call goes to the endpoint that answered last and moves
 * on to the next one only when the endpoint itself cannot be reached (connection or TLS failure). A gRPC error is
 * the answer and is not retried elsewhere.
 *
 * The platform factories (`TalosClients` on the JVM) build the [GrpcClient]s with the TLS setup; this class is the
 * protocol logic, so it is also usable with a [GrpcClient] a consumer builds itself.
 */
public class GrpcTalosClient(
    endpoints: List<Pair<TalosEndpoint, GrpcClient>>,
    private val callTimeout: Duration = DEFAULT_CALL_TIMEOUT,
    private val onClose: () -> Unit = {},
) : TalosClient {
    private val endpoints = endpoints.toList()

    @Volatile
    private var preferred = 0

    init {
        require(this.endpoints.isNotEmpty()) { "at least one Talos endpoint is required" }
        require(callTimeout.isPositive()) { "the call timeout must be positive" }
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
                    lastHealthChange = health?.last_change?.let { kotlin.time.Instant.fromEpochSeconds(it.getEpochSecond(), it.getNano()) },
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

    override fun close() {
        onClose()
    }

    // ---- calls ------------------------------------------------------------------------------------------------

    private suspend fun <S : Any, R : Any, T> unary(
        node: String?,
        call: (GrpcClient) -> GrpcCall<S, R>,
        request: S,
        map: (R) -> T,
    ): T {
        val metadata = metadataFor(node)
        return onEndpoints { client ->
            val grpcCall = call(client)
            grpcCall.requestMetadata = metadata
            map(grpcCall.execute(request))
        }
    }

    private suspend fun <S : Any, R : Any, T> streaming(
        node: String?,
        call: (GrpcClient) -> GrpcStreamingCall<S, R>,
        request: S,
        map: (List<R>) -> T,
    ): T {
        val metadata = metadataFor(node)
        return onEndpoints { client -> streamOnce(call(client), metadata, request, map) }
    }

    private suspend fun <S : Any, R : Any, T> streamOnce(
        grpcCall: GrpcStreamingCall<S, R>,
        metadata: Map<String, String>,
        request: S,
        map: (List<R>) -> T,
    ): T {
        grpcCall.requestMetadata = metadata
        val responses = coroutineScope {
            val (send, receive) = grpcCall.executeIn(this)
            try {
                send.send(request)
                send.close()
                val collected = mutableListOf<R>()
                for (response in receive) {
                    collected += response
                    if (collected.size > MAX_STREAMED_MESSAGES) {
                        throw TalosException.Protocol("the server streamed more than $MAX_STREAMED_MESSAGES messages")
                    }
                }
                collected
            } finally {
                // Wire cancels the HTTP call when the response channel is cancelled, and frees the thread that waits
                // to hand over the next message. Without this a call that was given up stayed open.
                receive.cancel()
                grpcCall.cancel()
            }
        }
        return map(responses)
    }

    private suspend fun <T> onEndpoints(block: suspend (GrpcClient) -> T): T {
        val start = preferred
        var unreachable: TalosException.Unavailable? = null
        for (offset in endpoints.indices) {
            val index = (start + offset) % endpoints.size
            val (endpoint, client) = endpoints[index]
            try {
                val result = withTimeout(callTimeout) { block(client) }
                preferred = index
                return result
            } catch (e: TimeoutCancellationException) {
                throw TalosException.DeadlineExceeded("$endpoint did not answer within $callTimeout")
            } catch (e: CancellationException) {
                throw e
            } catch (e: TalosException) {
                throw e
            } catch (e: GrpcException) {
                throw e.toTalosException(endpoint)
            } catch (e: IOException) {
                // The endpoint itself is out of reach: the next one may not be.
                unreachable = TalosException.Unavailable("cannot reach $endpoint: ${e.message ?: e::class.simpleName}", e)
            } catch (e: Exception) {
                throw TalosException.Protocol("unexpected answer from $endpoint: ${e::class.simpleName}", e)
            }
        }
        throw unreachable ?: TalosException.Unavailable("no Talos endpoint answered")
    }

    private fun metadataFor(node: String?): Map<String, String> {
        if (node == null) return emptyMap()
        require(node.isNotBlank() && node.none { it.isWhitespace() || it == ',' }) { "invalid node name" }
        // apid proxies the call to this one node. "nodes" (plural) would fan out and aggregate.
        return mapOf("node" to node)
    }

    public companion object {
        public val DEFAULT_CALL_TIMEOUT: Duration = 15.seconds
        private const val KIB = 1024L
        private const val MAX_STREAMED_MESSAGES = 10_000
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
