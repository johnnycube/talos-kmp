package io.github.johnnycube.taloskmp.client

/**
 * Read access to the Talos API (apid). Every call goes to one node: [node] names it by address or hostname, as
 * `talosctl --nodes` does; null asks the endpoint itself.
 *
 * Calls throw [TalosException]. Closing the client releases its connections.
 */
public interface TalosClient : AutoCloseable {
    /** The Talos release of the node (`talosctl version`). */
    public suspend fun version(node: String? = null): TalosVersion

    /** The node's hostname. */
    public suspend fun hostname(node: String? = null): String

    /** Stage and readiness (`talosctl get machinestatus`). */
    public suspend fun machineStatus(node: String? = null): MachineStatus

    /** System services and their health (`talosctl services`). */
    public suspend fun services(node: String? = null): List<ServiceStatus>

    /** Memory totals (`talosctl memory`). */
    public suspend fun memory(node: String? = null): MemoryUsage

    /** Load averages. */
    public suspend fun loadAverage(node: String? = null): LoadAverage

    /** The etcd members as [node], a control plane node, sees them (`talosctl etcd members`). */
    public suspend fun etcdMembers(node: String? = null): List<EtcdMember>

    /** The etcd status of [node], a control plane node (`talosctl etcd status`). */
    public suspend fun etcdStatus(node: String? = null): EtcdMemberStatus

    /** The nodes of the cluster from discovery (`talosctl get members`), as [node] knows them. */
    public suspend fun clusterMembers(node: String? = null): List<ClusterMember>
}
