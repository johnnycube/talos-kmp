package io.github.johnnycube.taloskmp.client

import kotlinx.coroutines.flow.Flow

/**
 * Read access to the Talos API (apid). Every call goes to one node: [node] names it by address or hostname, as
 * `talosctl --nodes` does; null asks the endpoint itself.
 *
 * Calls throw [TalosException]. Closing the client releases its connections and ends its log streams.
 *
 * ## Log streams
 *
 * [logs] and [dmesg] return cold flows of [LogLine]: nothing is sent until the flow is collected, every collection
 * is its own call, and cancelling the collector closes the call. The `os:reader` role is enough for both.
 *
 * - Lines, not chunks. Talos sends a log in chunks of up to 1024 bytes that end anywhere, also inside a UTF-8
 *   character. The flow splits at line feeds and decodes each line whole; bytes that are not UTF-8 become U+FFFD,
 *   a carriage return before the line feed is removed. With `follow` a line is delivered when its line feed has
 *   arrived; when the stream ends, what is left is the last line.
 * - Bounded. A line longer than [LogLimits.maxLineBytes] is cut and marked [LogLine.truncated]. The stream is read
 *   at the node's pace whatever the collector does, and at most [LogLimits.maxBufferedBytes] wait for the
 *   collector: when it is slower, the oldest waiting lines are dropped and the next line says how many
 *   ([LogLine.skippedBefore]). The collector is never the reason the node stops sending, and a paused collector
 *   costs the buffer, not more.
 * - One node. A stream comes from one node, like every call; to follow several nodes, collect one flow per node.
 * - Failures end the flow with a [TalosException], after the lines read before it: [TalosException.PermissionDenied]
 *   and the like as for every call, [TalosException.Failed] with status `UNKNOWN` for a log the node does not
 *   have, [TalosException.Unavailable] when no endpoint can be reached or the connection breaks. As long as no
 *   line has arrived, an unreachable endpoint moves on to the next one; after that a broken stream is a failure.
 * - No reconnecting. A followed stream ends only by cancellation, by [close] or with a failure; a node that shuts
 *   down fails it ([TalosException.Unavailable] for a service log, [TalosException.Failed] for the kernel log).
 *   The consumer decides whether and when to collect again, and what to ask for then: the last lines again
 *   (`tailLines`) or only new ones (`tailLines = 0`). Talos has no "since" and lines carry no id, so a new
 *   collection either repeats lines or misses those written in between.
 * - No deadline with `follow`: a log may be quiet for hours. A connection that dies without a word (a phone that
 *   changed networks) is then not noticed: the consumer cancels and collects again when it learns of it. Without
 *   `follow` the node has to keep sending: a pause longer than the call timeout is
 *   [TalosException.DeadlineExceeded].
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

    /**
     * The ids of the logs [node] keeps, sorted: what [logs] takes in [LogNamespace.SYSTEM]. Not the same list as
     * [services]: `controller-runtime` or `dns-resolve-cache` are logs but not services.
     */
    public suspend fun logIds(node: String? = null): List<String>

    /**
     * The log [id] of [node], line by line (`talosctl logs`), see "Log streams" above.
     *
     * @param follow keep the stream open and deliver new lines until the collector is cancelled. Without it the
     *   flow completes at the end of what the node has.
     * @param tailLines start with the last so many lines; 0 with [follow] delivers only new lines. Null starts
     *   at the beginning of what the node keeps (about 1 MiB of a service log).
     * @throws IllegalArgumentException for a blank [id], a negative [tailLines] or an invalid [node], before any
     *   call.
     */
    public fun logs(
        id: String,
        node: String? = null,
        follow: Boolean = false,
        tailLines: Int? = null,
        namespace: LogNamespace = LogNamespace.SYSTEM,
        limits: LogLimits = LogLimits.DEFAULT,
    ): Flow<LogLine>

    /**
     * The kernel log of [node], line by line (`talosctl dmesg`), see "Log streams" above. A kernel message is a
     * line `facility: level: [RFC 3339 time]: text`; some are followed by continuation lines that start with a
     * space (`SUBSYSTEM=...`, `DEVICE=...`).
     *
     * @param follow keep the stream open and deliver new messages until the collector is cancelled.
     * @param tail skip what the kernel buffer holds and deliver only new messages; useful only with [follow].
     * @throws IllegalArgumentException for an invalid [node], before any call.
     */
    public fun dmesg(
        node: String? = null,
        follow: Boolean = false,
        tail: Boolean = false,
        limits: LogLimits = LogLimits.DEFAULT,
    ): Flow<LogLine>
}
