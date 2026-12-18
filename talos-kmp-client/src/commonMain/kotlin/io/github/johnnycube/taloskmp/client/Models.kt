package io.github.johnnycube.taloskmp.client

import kotlin.time.Instant

// Plain classes with equals, hashCode and toString, not data classes: copy and componentN would make every property
// added later a break of the API. A new property goes last in the constructor, with a default, into the three
// functions, and the old constructor stays as @Deprecated(HIDDEN). PublicModelsTest checks that none is forgotten.

/** The Talos release a node runs. */
public class TalosVersion(
    /** Release tag, for example `v1.14.7`. */
    public val tag: String,
    public val sha: String,
    public val os: String,
    public val arch: String,
    /** Platform name (`metal`, `nocloud`, ...), empty when the node does not report one. */
    public val platform: String,
) {
    override fun equals(other: Any?): Boolean = other is TalosVersion &&
        other.tag == tag &&
        other.sha == sha &&
        other.os == os &&
        other.arch == arch &&
        other.platform == platform

    override fun hashCode(): Int = hashOf(tag, sha, os, arch, platform)

    override fun toString(): String = "TalosVersion(tag=$tag, sha=$sha, os=$os, arch=$arch, platform=$platform)"
}

/** Lifecycle stage of a machine, from its `MachineStatus` resource. A minor release may add a constant: give a `when` an `else`. */
public enum class MachineStage {
    UNKNOWN,
    BOOTING,
    INSTALLING,
    MAINTENANCE,
    RUNNING,
    REBOOTING,
    SHUTTING_DOWN,
    RESETTING,
    UPGRADING,
}

/** A condition that keeps a machine from being ready, for example a service that is not up yet. */
public class UnmetCondition(public val name: String, public val reason: String) {
    override fun equals(other: Any?): Boolean = other is UnmetCondition && other.name == name && other.reason == reason

    override fun hashCode(): Int = hashOf(name, reason)

    override fun toString(): String = "UnmetCondition(name=$name, reason=$reason)"
}

/** The `MachineStatus` resource: what `talosctl get machinestatus` shows. */
public class MachineStatus(
    public val stage: MachineStage,
    public val ready: Boolean,
    public val unmetConditions: List<UnmetCondition>,
) {
    override fun equals(other: Any?): Boolean = other is MachineStatus &&
        other.stage == stage &&
        other.ready == ready &&
        other.unmetConditions == unmetConditions

    override fun hashCode(): Int = hashOf(stage, ready, unmetConditions)

    override fun toString(): String = "MachineStatus(stage=$stage, ready=$ready, unmetConditions=$unmetConditions)"
}

/** Health of a service as its health check reports it. A minor release may add a constant: give a `when` an `else`. */
public enum class ServiceHealth {
    HEALTHY,
    UNHEALTHY,

    /** The service has no health check, or it has not run yet. */
    UNKNOWN,
}

/** One system service of a node (`talosctl services`). */
public class ServiceStatus(
    public val id: String,
    /** The state machine state, for example `Running`, `Finished`, `Waiting`, `Failed`. */
    public val state: String,
    public val health: ServiceHealth,
    /** The last health check message; empty when healthy or unknown. */
    public val healthMessage: String,
    /**
     * When the health last changed, by the node's clock. Null when the node names no time: a service that has not been
     * checked yet, for which Talos sends Go's zero time, or a time at or before the Unix epoch.
     */
    public val lastHealthChange: Instant?,
) {
    override fun equals(other: Any?): Boolean = other is ServiceStatus &&
        other.id == id &&
        other.state == state &&
        other.health == health &&
        other.healthMessage == healthMessage &&
        other.lastHealthChange == lastHealthChange

    override fun hashCode(): Int = hashOf(id, state, health, healthMessage, lastHealthChange)

    override fun toString(): String =
        "ServiceStatus(id=$id, state=$state, health=$health, healthMessage=$healthMessage, lastHealthChange=$lastHealthChange)"
}

/** Memory of a node in bytes (`talosctl memory`). */
public class MemoryUsage(
    public val totalBytes: Long,
    public val availableBytes: Long,
    public val freeBytes: Long,
) {
    /** Share of memory in use, 0.0 to 1.0; 0.0 when the total is unknown. */
    public val usedFraction: Double
        get() = if (totalBytes <= 0) 0.0 else (totalBytes - availableBytes).coerceAtLeast(0).toDouble() / totalBytes

    override fun equals(other: Any?): Boolean = other is MemoryUsage &&
        other.totalBytes == totalBytes &&
        other.availableBytes == availableBytes &&
        other.freeBytes == freeBytes

    override fun hashCode(): Int = hashOf(totalBytes, availableBytes, freeBytes)

    override fun toString(): String = "MemoryUsage(totalBytes=$totalBytes, availableBytes=$availableBytes, freeBytes=$freeBytes)"
}

/** Load averages over 1, 5 and 15 minutes. */
public class LoadAverage(public val load1: Double, public val load5: Double, public val load15: Double) {
    override fun equals(other: Any?): Boolean = other is LoadAverage &&
        other.load1.compareTo(load1) == 0 &&
        other.load5.compareTo(load5) == 0 &&
        other.load15.compareTo(load15) == 0

    override fun hashCode(): Int = hashOf(load1, load5, load15)

    override fun toString(): String = "LoadAverage(load1=$load1, load5=$load5, load15=$load15)"
}

/** A member of the etcd cluster, as a control plane node lists it. */
public class EtcdMember(
    public val id: ULong,
    public val hostname: String,
    public val isLearner: Boolean,
    public val peerUrls: List<String>,
    public val clientUrls: List<String>,
) {
    override fun equals(other: Any?): Boolean = other is EtcdMember &&
        other.id == id &&
        other.hostname == hostname &&
        other.isLearner == isLearner &&
        other.peerUrls == peerUrls &&
        other.clientUrls == clientUrls

    override fun hashCode(): Int = hashOf(id, hostname, isLearner, peerUrls, clientUrls)

    override fun toString(): String =
        "EtcdMember(id=$id, hostname=$hostname, isLearner=$isLearner, peerUrls=$peerUrls, clientUrls=$clientUrls)"
}

/** The etcd status of one control plane node. */
public class EtcdMemberStatus(
    public val memberId: ULong,
    public val leaderId: ULong,
    public val dbSizeBytes: Long,
    public val dbSizeInUseBytes: Long,
    public val raftIndex: Long,
    public val raftTerm: Long,
    public val isLearner: Boolean,
    /** Alarms and errors etcd reports for this member; empty when there are none. */
    public val errors: List<String>,
) {
    public val isLeader: Boolean get() = memberId != 0UL && memberId == leaderId

    override fun equals(other: Any?): Boolean = other is EtcdMemberStatus &&
        other.memberId == memberId &&
        other.leaderId == leaderId &&
        other.dbSizeBytes == dbSizeBytes &&
        other.dbSizeInUseBytes == dbSizeInUseBytes &&
        other.raftIndex == raftIndex &&
        other.raftTerm == raftTerm &&
        other.isLearner == isLearner &&
        other.errors == errors

    override fun hashCode(): Int = hashOf(memberId, leaderId, dbSizeBytes, dbSizeInUseBytes, raftIndex, raftTerm, isLearner, errors)

    override fun toString(): String =
        "EtcdMemberStatus(memberId=$memberId, leaderId=$leaderId, dbSizeBytes=$dbSizeBytes, " +
            "dbSizeInUseBytes=$dbSizeInUseBytes, raftIndex=$raftIndex, raftTerm=$raftTerm, isLearner=$isLearner, errors=$errors)"
}

/** Role of a cluster member. A minor release may add a constant: give a `when` an `else`. */
public enum class MachineType { UNKNOWN, INIT, CONTROL_PLANE, WORKER }

/** A node of the cluster, from the discovery `Members` resources (`talosctl get members`). */
public class ClusterMember(
    public val id: String,
    public val hostname: String,
    public val machineType: MachineType,
    /** Addresses of the node, as text (IPv4 dotted, IPv6 colon notation). */
    public val addresses: List<String>,
    public val operatingSystem: String,
) {
    override fun equals(other: Any?): Boolean = other is ClusterMember &&
        other.id == id &&
        other.hostname == hostname &&
        other.machineType == machineType &&
        other.addresses == addresses &&
        other.operatingSystem == operatingSystem

    override fun hashCode(): Int = hashOf(id, hostname, machineType, addresses, operatingSystem)

    override fun toString(): String =
        "ClusterMember(id=$id, hostname=$hostname, machineType=$machineType, addresses=$addresses, " +
            "operatingSystem=$operatingSystem)"
}

/** The hash of [values] in order, for the models' `hashCode`. */
internal fun hashOf(vararg values: Any?): Int = values.contentHashCode()
