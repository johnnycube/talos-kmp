package io.github.johnnycube.taloskmp.client

import kotlin.time.Instant

/** The Talos release a node runs. */
public data class TalosVersion(
    /** Release tag, for example `v1.14.7`. */
    public val tag: String,
    public val sha: String,
    public val os: String,
    public val arch: String,
    /** Platform name (`metal`, `nocloud`, ...), empty when the node does not report one. */
    public val platform: String,
)

/** Lifecycle stage of a machine, from its `MachineStatus` resource. */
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
public data class UnmetCondition(public val name: String, public val reason: String)

/** The `MachineStatus` resource: what `talosctl get machinestatus` shows. */
public data class MachineStatus(
    public val stage: MachineStage,
    public val ready: Boolean,
    public val unmetConditions: List<UnmetCondition>,
)

/** Health of a service as its health check reports it. */
public enum class ServiceHealth {
    HEALTHY,
    UNHEALTHY,

    /** The service has no health check, or it has not run yet. */
    UNKNOWN,
}

/** One system service of a node (`talosctl services`). */
public data class ServiceStatus(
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
)

/** Memory of a node in bytes (`talosctl memory`). */
public data class MemoryUsage(
    public val totalBytes: Long,
    public val availableBytes: Long,
    public val freeBytes: Long,
) {
    /** Share of memory in use, 0.0 to 1.0; 0.0 when the total is unknown. */
    public val usedFraction: Double
        get() = if (totalBytes <= 0) 0.0 else (totalBytes - availableBytes).coerceAtLeast(0).toDouble() / totalBytes
}

/** Load averages over 1, 5 and 15 minutes. */
public data class LoadAverage(public val load1: Double, public val load5: Double, public val load15: Double)

/** A member of the etcd cluster, as a control plane node lists it. */
public data class EtcdMember(
    public val id: ULong,
    public val hostname: String,
    public val isLearner: Boolean,
    public val peerUrls: List<String>,
    public val clientUrls: List<String>,
)

/** The etcd status of one control plane node. */
public data class EtcdMemberStatus(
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
}

/** Role of a cluster member. */
public enum class MachineType { UNKNOWN, INIT, CONTROL_PLANE, WORKER }

/** A node of the cluster, from the discovery `Members` resources (`talosctl get members`). */
public data class ClusterMember(
    public val id: String,
    public val hostname: String,
    public val machineType: MachineType,
    /** Addresses of the node, as text (IPv4 dotted, IPv6 colon notation). */
    public val addresses: List<String>,
    public val operatingSystem: String,
)
