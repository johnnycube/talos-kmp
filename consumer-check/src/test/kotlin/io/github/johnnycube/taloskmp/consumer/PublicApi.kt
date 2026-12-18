@file:Suppress("unused", "UNUSED_VARIABLE", "UNUSED_PARAMETER")

package io.github.johnnycube.taloskmp.consumer

import io.github.johnnycube.taloskmp.client.AddressFamily
import io.github.johnnycube.taloskmp.client.AddressScope
import io.github.johnnycube.taloskmp.client.ClusterMember
import io.github.johnnycube.taloskmp.client.Disk
import io.github.johnnycube.taloskmp.client.EtcdMember
import io.github.johnnycube.taloskmp.client.EtcdMemberStatus
import io.github.johnnycube.taloskmp.client.LinkOperationalState
import io.github.johnnycube.taloskmp.client.LoadAverage
import io.github.johnnycube.taloskmp.client.LogLimits
import io.github.johnnycube.taloskmp.client.LogLine
import io.github.johnnycube.taloskmp.client.MachineStage
import io.github.johnnycube.taloskmp.client.MachineStatus
import io.github.johnnycube.taloskmp.client.MachineType
import io.github.johnnycube.taloskmp.client.MemoryUsage
import io.github.johnnycube.taloskmp.client.Mount
import io.github.johnnycube.taloskmp.client.NetworkAddress
import io.github.johnnycube.taloskmp.client.NetworkLink
import io.github.johnnycube.taloskmp.client.NotSentReason
import io.github.johnnycube.taloskmp.client.ResourceMetadata
import io.github.johnnycube.taloskmp.client.ServiceHealth
import io.github.johnnycube.taloskmp.client.ServiceStatus
import io.github.johnnycube.taloskmp.client.TalosClient
import io.github.johnnycube.taloskmp.client.TalosClientConfig
import io.github.johnnycube.taloskmp.client.TalosClientImplementation
import io.github.johnnycube.taloskmp.client.TalosClients
import io.github.johnnycube.taloskmp.client.TalosEndpoint
import io.github.johnnycube.taloskmp.client.TalosException
import io.github.johnnycube.taloskmp.client.TalosFenceRefusedException
import io.github.johnnycube.taloskmp.client.TalosIdentity
import io.github.johnnycube.taloskmp.client.TalosResource
import io.github.johnnycube.taloskmp.client.TalosVersion
import io.github.johnnycube.taloskmp.client.TalosWriterProvider
import io.github.johnnycube.taloskmp.client.UnmetCondition
import io.github.johnnycube.taloskmp.client.writer
import io.github.johnnycube.taloskmp.config.TalosContext
import io.github.johnnycube.taloskmp.config.TalosSignIn
import io.github.johnnycube.taloskmp.config.Talosconfig
import io.github.johnnycube.taloskmp.config.TalosconfigException
import io.github.johnnycube.taloskmp.testing.FakeTalosClient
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
import kotlinx.coroutines.flow.Flow
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.X509KeyManager
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// Every public declaration of talos-kmp-config, talos-kmp-writes, talos-kmp-client and talos-kmp-testing, used as a
// consumer uses it: with named arguments and explicit types. It is compiled, never run. The ABI dumps hold compiled
// code to the API; this file holds source code to it, which also breaks when a parameter gets another name or loses its
// default, a type becomes nullable or an opt-in is asked for.
//
// From 1.0 on this file is only added to. A change that needs another line of it changed or removed is a break and
// needs a new major version. PublicApiTest finds a declaration of the dumps that is not used here, so a new one has to be added.
//
// The opt-in to the writes stands on what writes and nowhere else: a marker that a read gets does not compile here. The
// order of parameters is PositionalCallsTest's, which runs.

/** A `const` of the library can be one of the consumer's, or stand in an annotation. */
private const val PORT: Int = TalosEndpoint.DEFAULT_PORT

private class ConfigApi {
    fun talosconfig(text: String) {
        val config: Talosconfig = Talosconfig.parse(yaml = text)
        val limit: Int = Talosconfig.MAX_SIZE
        val current: String? = config.currentContext
        val contexts: Map<String, TalosContext> = config.contexts
        val byDefault: TalosContext = config.context()
        val named: TalosContext = config.context(name = "lab")
        val built = Talosconfig(currentContext = current, contexts = contexts)
        val refused: Exception = TalosconfigException(message = "no such context")
    }

    fun context(context: TalosContext) {
        val name: String = context.name
        val endpoints: List<String> = context.endpoints
        val nodes: List<String> = context.nodes
        val caPem: String? = context.caPem
        val certificatePem: String? = context.certificatePem
        val privateKeyPem: String? = context.privateKeyPem
        val signIn: TalosSignIn = context.signIn
        val cluster: String? = context.cluster
        val short = TalosContext(
            name = name,
            endpoints = endpoints,
            nodes = nodes,
            caPem = caPem,
            certificatePem = certificatePem,
            privateKeyPem = privateKeyPem,
        )
        val full = TalosContext(
            name = name,
            endpoints = endpoints,
            nodes = nodes,
            caPem = caPem,
            certificatePem = certificatePem,
            privateKeyPem = privateKeyPem,
            signIn = signIn,
            cluster = cluster,
        )
        val kinds: List<TalosSignIn> = listOf(TalosSignIn.NONE, TalosSignIn.SIDERO_V1, TalosSignIn.BASIC, TalosSignIn.OTHER)
    }
}

private class ClientsApi {
    fun endpoint() {
        val parsed: TalosEndpoint = TalosEndpoint.parse(text = "https://cp-1.lan")
        val standard = TalosEndpoint(host = "cp-1.lan")
        val built = TalosEndpoint(host = "cp-1.lan", port = TalosEndpoint.DEFAULT_PORT)
        val host: String = parsed.host
        val port: Int = parsed.port
        val writtenAsUrl: Boolean = parsed.writtenAsUrl
    }

    fun create(endpoints: List<TalosEndpoint>, caPem: String, identity: TalosIdentity?, context: TalosContext) {
        val plain: TalosClient = TalosClients.create(endpoints = endpoints, caPem = caPem, identity = identity)
        val set: TalosClient = TalosClients.create(endpoints = endpoints, caPem = caPem, identity = identity) {
            callTimeout = 12.seconds
            connectTimeout = 3.seconds
            maxLogStreams = 8
        }
        val fromContext: TalosClient = TalosClients.fromContext(context = context)
        val fromContextSet: TalosClient = TalosClients.fromContext(context = context, configure = { callTimeout = 12.seconds })
        set.close()
    }

    fun settings(config: TalosClientConfig) {
        val callTimeout: Duration = config.callTimeout
        val connectTimeout: Duration = config.connectTimeout
        val maxLogStreams: Int = config.maxLogStreams
    }

    fun identity(pem: String, key: ByteArray, manager: X509KeyManager, privateKey: PrivateKey, chain: List<X509Certificate>) {
        val text = TalosIdentity.Pem(certificatePem = pem, privateKeyPem = pem)
        val bytes = TalosIdentity.Pem(certificatePem = pem, privateKeyPem = key)
        val certificatePem: String = bytes.certificatePem
        val held = TalosIdentity.KeyManager(keyManager = manager)
        val keyManager: X509KeyManager = held.keyManager
        val platform: TalosIdentity.KeyManager = TalosIdentity.of(privateKey = privateKey, chain = chain)
        val identities: List<TalosIdentity> = listOf(text, bytes, held, platform)
    }
}

private class ReadsApi(private val talos: TalosClient) {
    suspend fun calls(node: String) {
        val version: TalosVersion = talos.version(node = node)
        val hostname: String = talos.hostname(node = node)
        val machineStatus: MachineStatus = talos.machineStatus(node = node)
        val services: List<ServiceStatus> = talos.services(node = node)
        val memory: MemoryUsage = talos.memory(node = node)
        val loadAverage: LoadAverage = talos.loadAverage(node = node)
        val etcdMembers: List<EtcdMember> = talos.etcdMembers(node = node)
        val etcdStatus: EtcdMemberStatus = talos.etcdStatus(node = node)
        val clusterMembers: List<ClusterMember> = talos.clusterMembers(node = node)
        val disks: List<Disk> = talos.disks(node = node)
        val networkLinks: List<NetworkLink> = talos.networkLinks(node = node)
        val networkAddresses: List<NetworkAddress> = talos.networkAddresses(node = node)
        val mounts: List<Mount> = talos.mounts(node = node)
        val logIds: List<String> = talos.logIds(node = node)
        val resource: TalosResource = talos.resource(namespace = "runtime", type = "T", id = "x", node = node)
        val resources: List<TalosResource> = talos.resources(namespace = "runtime", type = "T", node = node)
        val logs: Flow<LogLine> =
            talos.logs(id = "kubelet", node = node, follow = true, tailLines = 100, limits = LogLimits.DEFAULT)
        val dmesg: Flow<LogLine> = talos.dmesg(node = node, follow = true, onlyNew = true, limits = LogLimits.DEFAULT)
    }

    suspend fun callsToTheEndpoint() {
        talos.version()
        talos.hostname()
        talos.machineStatus()
        talos.services()
        talos.memory()
        talos.loadAverage()
        talos.etcdMembers()
        talos.etcdStatus()
        talos.clusterMembers()
        talos.disks()
        talos.networkLinks()
        talos.networkAddresses()
        talos.mounts()
        talos.logIds()
        talos.resource(namespace = "runtime", type = "T", id = "x")
        talos.resources(namespace = "runtime", type = "T")
        talos.logs(id = "kubelet")
        talos.dmesg()
        talos.close()
    }
}

private class ModelsApi {
    fun version(it: TalosVersion) {
        val tag: String = it.tag
        val sha: String = it.sha
        val os: String = it.os
        val arch: String = it.arch
        val platform: String = it.platform
        TalosVersion(tag = tag, sha = sha, os = os, arch = arch, platform = platform)
    }

    fun machineStatus(it: MachineStatus) {
        val stage: MachineStage = it.stage
        val ready: Boolean = it.ready
        val unmetConditions: List<UnmetCondition> = it.unmetConditions
        val name: String = unmetConditions.first().name
        val reason: String = unmetConditions.first().reason
        MachineStatus(stage = stage, ready = ready, unmetConditions = listOf(UnmetCondition(name = name, reason = reason)))
        val stages: List<MachineStage> = listOf(
            MachineStage.BOOTING,
            MachineStage.INSTALLING,
            MachineStage.MAINTENANCE,
            MachineStage.RUNNING,
            MachineStage.REBOOTING,
            MachineStage.SHUTTING_DOWN,
            MachineStage.RESETTING,
            MachineStage.UPGRADING,
            MachineStage.UNKNOWN,
        )
    }

    fun service(it: ServiceStatus) {
        val id: String = it.id
        val state: String = it.state
        val health: ServiceHealth = it.health
        val healthMessage: String = it.healthMessage
        val lastHealthChange: Instant? = it.lastHealthChange
        ServiceStatus(id = id, state = state, health = health, healthMessage = healthMessage, lastHealthChange = lastHealthChange)
        val healths: List<ServiceHealth> = listOf(ServiceHealth.HEALTHY, ServiceHealth.UNHEALTHY, ServiceHealth.UNKNOWN)
    }

    fun load(memory: MemoryUsage, load: LoadAverage) {
        val totalBytes: Long = memory.totalBytes
        val availableBytes: Long = memory.availableBytes
        val freeBytes: Long = memory.freeBytes
        val usedFraction: Double = memory.usedFraction
        MemoryUsage(totalBytes = totalBytes, availableBytes = availableBytes, freeBytes = freeBytes)
        val load1: Double = load.load1
        val load5: Double = load.load5
        val load15: Double = load.load15
        LoadAverage(load1 = load1, load5 = load5, load15 = load15)
    }

    fun etcd(member: EtcdMember, status: EtcdMemberStatus) {
        val id: ULong = member.id
        val hostname: String = member.hostname
        val isLearner: Boolean = member.isLearner
        val peerUrls: List<String> = member.peerUrls
        val clientUrls: List<String> = member.clientUrls
        EtcdMember(id = id, hostname = hostname, isLearner = isLearner, peerUrls = peerUrls, clientUrls = clientUrls)
        val memberId: ULong = status.memberId
        val leaderId: ULong = status.leaderId
        val dbSizeBytes: Long = status.dbSizeBytes
        val dbSizeInUseBytes: Long = status.dbSizeInUseBytes
        val raftIndex: Long = status.raftIndex
        val raftTerm: Long = status.raftTerm
        val learner: Boolean = status.isLearner
        val isLeader: Boolean = status.isLeader
        val errors: List<String> = status.errors
        EtcdMemberStatus(
            memberId = memberId,
            leaderId = leaderId,
            dbSizeBytes = dbSizeBytes,
            dbSizeInUseBytes = dbSizeInUseBytes,
            raftIndex = raftIndex,
            raftTerm = raftTerm,
            isLearner = learner,
            errors = errors,
        )
    }

    fun member(it: ClusterMember) {
        val id: String = it.id
        val hostname: String = it.hostname
        val machineType: MachineType = it.machineType
        val addresses: List<String> = it.addresses
        val operatingSystem: String = it.operatingSystem
        ClusterMember(id = id, hostname = hostname, machineType = machineType, addresses = addresses, operatingSystem = operatingSystem)
        val types: List<MachineType> = listOf(MachineType.INIT, MachineType.CONTROL_PLANE, MachineType.WORKER, MachineType.UNKNOWN)
    }

    fun disk(it: Disk) {
        val id: String = it.id
        val devPath: String = it.devPath
        val sizeBytes: Long = it.sizeBytes
        val model: String = it.model
        val serial: String = it.serial
        val wwid: String = it.wwid
        val transport: String = it.transport
        val readOnly: Boolean = it.readOnly
        val rotational: Boolean = it.rotational
        val cdrom: Boolean = it.cdrom
        val firmwareVersion: String? = it.firmwareVersion
        Disk(
            id = id,
            devPath = devPath,
            sizeBytes = sizeBytes,
            model = model,
            serial = serial,
            wwid = wwid,
            transport = transport,
            readOnly = readOnly,
            rotational = rotational,
            cdrom = cdrom,
            firmwareVersion = firmwareVersion,
        )
    }

    fun link(it: NetworkLink) {
        val id: String = it.id
        val index: Int = it.index
        val alias: String = it.alias
        val hardwareType: Int = it.hardwareType
        val kind: String = it.kind
        val hardwareAddress: String = it.hardwareAddress
        val mtu: Int = it.mtu
        val operationalState: LinkOperationalState = it.operationalState
        val carrier: Boolean = it.carrier
        val speedMegabits: Long? = it.speedMegabits
        val masterIndex: Int? = it.masterIndex
        val driver: String = it.driver
        NetworkLink(
            id = id,
            index = index,
            alias = alias,
            hardwareType = hardwareType,
            kind = kind,
            hardwareAddress = hardwareAddress,
            mtu = mtu,
            operationalState = operationalState,
            carrier = carrier,
            speedMegabits = speedMegabits,
            masterIndex = masterIndex,
            driver = driver,
        )
        val states: List<LinkOperationalState> = listOf(
            LinkOperationalState.UNKNOWN,
            LinkOperationalState.NOT_PRESENT,
            LinkOperationalState.DOWN,
            LinkOperationalState.LOWER_LAYER_DOWN,
            LinkOperationalState.TESTING,
            LinkOperationalState.DORMANT,
            LinkOperationalState.UP,
        )
    }

    fun address(it: NetworkAddress) {
        val id: String = it.id
        val address: String = it.address
        val linkName: String = it.linkName
        val linkIndex: Int = it.linkIndex
        val family: AddressFamily = it.family
        val scope: AddressScope = it.scope
        NetworkAddress(id = id, address = address, linkName = linkName, linkIndex = linkIndex, family = family, scope = scope)
        val families: List<AddressFamily> = listOf(AddressFamily.IPV4, AddressFamily.IPV6, AddressFamily.UNKNOWN)
        val scopes: List<AddressScope> = listOf(
            AddressScope.GLOBAL,
            AddressScope.SITE,
            AddressScope.LINK,
            AddressScope.HOST,
            AddressScope.NOWHERE,
            AddressScope.UNKNOWN,
        )
    }

    fun mount(it: Mount) {
        val id: String = it.id
        val source: String = it.source
        val target: String = it.target
        val filesystem: String = it.filesystem
        val volumeId: String = it.volumeId
        val readOnly: Boolean = it.readOnly
        val encrypted: Boolean = it.encrypted
        Mount(
            id = id,
            source = source,
            target = target,
            filesystem = filesystem,
            volumeId = volumeId,
            readOnly = readOnly,
            encrypted = encrypted,
        )
    }

    fun resource(it: TalosResource) {
        val metadata: ResourceMetadata = it.metadata
        val protoSpec: ByteArray = it.protoSpec()
        val yamlSpec: String = it.yamlSpec
        TalosResource(metadata = metadata, protoSpec = protoSpec, yamlSpec = yamlSpec)
        val namespace: String = metadata.namespace
        val type: String = metadata.type
        val id: String = metadata.id
        val version: String = metadata.version
        val owner: String = metadata.owner
        val phase: String = metadata.phase
        val created: Instant? = metadata.created
        val updated: Instant? = metadata.updated
        val labels: Map<String, String> = metadata.labels
        val annotations: Map<String, String> = metadata.annotations
        ResourceMetadata(
            namespace = namespace,
            type = type,
            id = id,
            version = version,
            owner = owner,
            phase = phase,
            created = created,
            updated = updated,
        )
        ResourceMetadata(
            namespace = namespace,
            type = type,
            id = id,
            version = version,
            owner = owner,
            phase = phase,
            created = created,
            updated = updated,
            labels = labels,
            annotations = annotations,
        )
    }

    fun log(it: LogLine) {
        val text: String = it.text
        val truncated: Boolean = it.truncated
        val skippedBefore: Int = it.skippedBefore
        LogLine(text = text)
        LogLine(text = text, truncated = truncated, skippedBefore = skippedBefore)
        val limits: LogLimits = LogLimits.DEFAULT
        val maxLineBytes: Int = limits.maxLineBytes
        val maxBufferedBytes: Int = limits.maxBufferedBytes
        LogLimits()
        LogLimits(maxLineBytes = LogLimits.DEFAULT_MAX_LINE_BYTES, maxBufferedBytes = LogLimits.DEFAULT_MAX_BUFFERED_BYTES)
    }
}

private class FailuresApi {
    /** The direct kinds are fixed: no `else`. */
    fun kinds(failure: TalosException): String? = when (failure) {
        is TalosException.Unavailable -> failure.message
        is TalosException.Unauthenticated -> failure.message
        is TalosException.PermissionDenied -> failure.message
        is TalosException.NotFound -> failure.message
        is TalosException.DeadlineExceeded -> failure.message
        is TalosException.Failed -> failure.status
        is TalosException.Protocol -> failure.message
        is TalosException.UnknownOutcome -> failure.status
        is TalosException.NotSent -> failure.reason.name
    }

    fun details(
        mismatch: TalosException.ServerNameMismatch,
        unknownType: TalosException.UnknownResourceType,
        notSent: TalosException.NotSent,
        fence: TalosFenceRefusedException,
    ) {
        val endpoint: TalosEndpoint = mismatch.endpoint
        val certificateNames: List<String> = mismatch.certificateNames
        val type: String = unknownType.type
        val reason: NotSentReason = notSent.reason
        val attempt: Int = notSent.attempt
        val reasons: List<NotSentReason> = listOf(NotSentReason.REFUSED, NotSentReason.CHECK_FAILED)
        val path: String = fence.path
        val fault: IllegalStateException = fence
    }

    /** A `catch` of the supertype gets the subtype. */
    fun supertypes(
        clientClosed: TalosException.ClientClosed,
        tlsVersion: TalosException.TlsVersionUnsupported,
        serverName: TalosException.ServerNameMismatch,
        unknownType: TalosException.UnknownResourceType,
    ) {
        val unavailable: List<TalosException.Unavailable> = listOf(clientClosed, tlsVersion, serverName)
        val unsupported: TalosEndpoint = tlsVersion.endpoint
        val notFound: TalosException.NotFound = unknownType
        val failures: List<TalosException> = unavailable + notFound
        val exceptions: List<Exception> = failures
    }

    /** A consumer's tests build them. */
    fun built(endpoint: TalosEndpoint, cause: Throwable): List<Exception> = listOf(
        TalosException.Unavailable(message = "x"),
        TalosException.Unavailable(message = "x", cause = cause),
        TalosException.ClientClosed(message = "x"),
        TalosException.ClientClosed(message = "x", cause = cause),
        TalosException.TlsVersionUnsupported(endpoint = endpoint, message = "x"),
        TalosException.TlsVersionUnsupported(endpoint = endpoint, message = "x", cause = cause),
        TalosException.ServerNameMismatch(endpoint = endpoint, certificateNames = listOf("y"), message = "x"),
        TalosException.ServerNameMismatch(endpoint = endpoint, certificateNames = listOf("y"), message = "x", cause = cause),
        TalosException.Unauthenticated(message = "x"),
        TalosException.PermissionDenied(message = "x"),
        TalosException.NotFound(message = "x"),
        TalosException.UnknownResourceType(type = "T", message = "x"),
        TalosException.DeadlineExceeded(message = "x"),
        TalosException.Failed(status = "UNKNOWN", message = "x"),
        TalosException.Protocol(message = "x"),
        TalosException.Protocol(message = "x", cause = cause),
        TalosException.UnknownOutcome(status = null, message = "x"),
        TalosException.UnknownOutcome(status = "INTERNAL", message = "x", cause = cause),
        TalosException.NotSent(reason = NotSentReason.REFUSED, attempt = 1),
        TalosException.NotSent(reason = NotSentReason.CHECK_FAILED, attempt = 1, cause = cause),
        TalosFenceRefusedException(path = "/x"),
        TalosFenceRefusedException(path = "/x", cause = cause),
    )
}

@OptIn(TalosWriteApi::class)
private class WritesApi {
    suspend fun writes(client: TalosClient, provider: TalosWriterProvider, node: String) {
        val writer: TalosWriter = client.writer(check = SendCheck.Always)
        val provided: TalosWriter = provider.writer(check = { write -> write.action == WriteAction.REBOOT })
        val reboot: WriteAccepted = writer.reboot(node = node)
        val powercycle: WriteAccepted = writer.reboot(node = node, mode = RebootMode.POWERCYCLE)
        val shutdown: WriteAccepted = writer.shutdown(node = node)
        val forced: WriteAccepted = writer.shutdown(node = node, force = true)
        val actorId: String = reboot.actorId
        WriteAccepted(actorId = actorId)
        val modes: List<RebootMode> = listOf(RebootMode.DEFAULT, RebootMode.POWERCYCLE)
    }

    fun check(write: OutgoingWrite): Boolean {
        val action: WriteAction = write.action
        val node: String = write.node
        val endpoint: String = write.endpoint
        val trust: ConnectionTrust = write.trust
        val rebootMode: RebootMode? = write.rebootMode
        val force: Boolean = write.force
        val attempt: Int = write.attempt
        val same = OutgoingWrite(
            action = action,
            node = node,
            endpoint = endpoint,
            trust = trust,
            rebootMode = rebootMode,
            force = force,
            attempt = attempt,
        )
        val actions: List<WriteAction> = listOf(WriteAction.REBOOT, WriteAction.SHUTDOWN)
        val check: SendCheck = SendCheck { it.attempt == 1 }
        return check.allows(write = same)
    }

    fun trust(trust: ConnectionTrust) {
        val kind: TrustKind = trust.kind
        val caCertificatesSha256: List<String> = trust.caCertificatesSha256
        ConnectionTrust(kind = TrustKind.UNKNOWN)
        ConnectionTrust(kind = TrustKind.CUSTOM_CA, caCertificatesSha256 = caCertificatesSha256)
    }
}

/** A consumer that implements an interface of the library all the same, with the opt-ins that say what it accepts. */
@OptIn(TalosClientImplementation::class, TalosWriterImplementation::class, TalosWriteApi::class)
private class ImplementationsApi(client: TalosClient, private val writer: TalosWriter) :
    TalosClient by client,
    TalosWriterProvider {
    override fun writer(check: SendCheck): TalosWriter = object : TalosWriter by writer {}
}

private class TestingApi {
    /** A subclass overrides any read, without an opt-in. */
    class Fake : FakeTalosClient(endpoints = listOf("cp-1:50000")) {
        override suspend fun version(node: String?): TalosVersion = error("x")

        override suspend fun hostname(node: String?): String = "cp-1"

        override suspend fun machineStatus(node: String?): MachineStatus = error("x")

        override suspend fun services(node: String?): List<ServiceStatus> = emptyList()

        override suspend fun memory(node: String?): MemoryUsage = error("x")

        override suspend fun loadAverage(node: String?): LoadAverage = error("x")

        override suspend fun etcdMembers(node: String?): List<EtcdMember> = emptyList()

        override suspend fun etcdStatus(node: String?): EtcdMemberStatus = error("x")

        override suspend fun clusterMembers(node: String?): List<ClusterMember> = emptyList()

        override suspend fun disks(node: String?): List<Disk> = emptyList()

        override suspend fun networkLinks(node: String?): List<NetworkLink> = emptyList()

        override suspend fun networkAddresses(node: String?): List<NetworkAddress> = emptyList()

        override suspend fun mounts(node: String?): List<Mount> = emptyList()

        override suspend fun resource(namespace: String, type: String, id: String, node: String?): TalosResource = error("x")

        override suspend fun resources(namespace: String, type: String, node: String?): List<TalosResource> = emptyList()

        override suspend fun logIds(node: String?): List<String> = emptyList()

        override fun logs(id: String, node: String?, follow: Boolean, tailLines: Int?, limits: LogLimits): Flow<LogLine> = error("x")

        override fun dmesg(node: String?, follow: Boolean, onlyNew: Boolean, limits: LogLimits): Flow<LogLine> = error("x")

        override fun close() {
            super.close()
        }
    }

    @OptIn(TalosWriteApi::class)
    fun fake() {
        val fake = FakeTalosClient()
        val client: TalosClient = fake
        val provider: TalosWriterProvider = fake
        fake.endpoints = listOf("cp-1:50000", "cp-2:50000")
        fake.unreachable = setOf("cp-1:50000")
        fake.trust = ConnectionTrust(kind = TrustKind.UNKNOWN)
        fake.rewrite = { write: OutgoingWrite -> write }
        fake.onUnreachable = { endpoint: String -> check(endpoint.isNotEmpty()) }
        fake.onSent = { write: OutgoingWrite -> WriteAccepted(actorId = write.node) }
        fake.onSent = null
        val endpoints: List<String> = fake.endpoints
        val unreachable: Set<String> = fake.unreachable
        val trust: ConnectionTrust = fake.trust
        val rewrite: (OutgoingWrite) -> OutgoingWrite = fake.rewrite
        val onUnreachable: suspend (String) -> Unit = fake.onUnreachable
        val onSent: (suspend (OutgoingWrite) -> WriteAccepted)? = fake.onSent
        val sent: List<OutgoingWrite> = fake.sent
        val writersBuilt: Int = fake.writersBuilt
        val isClosed: Boolean = fake.isClosed
        val writer: TalosWriter = fake.writer(check = SendCheck.Always)
    }
}
