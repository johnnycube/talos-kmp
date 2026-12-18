package io.github.johnnycube.taloskmp.client

import kotlinx.coroutines.flow.Flow

/**
 * Read access to the Talos API (apid). Every call goes to one node: [node] names it by address or hostname, as
 * `talosctl --nodes` does; null asks the endpoint itself. Nothing here changes a machine; the writes are on the
 * client's writer, see "Writes" below.
 *
 * Calls throw [TalosException]. A [TalosFenceRefusedException] (an [IllegalStateException], not a [TalosException]) is a fault of the
 * library: the path guard of a `TalosClients` transport refused the call's request; nothing was sent and nothing
 * retries it. A node that is empty, not printable ASCII or has a comma is an [IllegalArgumentException], for every call and
 * before anything is sent: check a name that comes from a file or from discovery, or catch it.
 *
 * Only this library implements it: it may get members in a minor release ([TalosClientImplementation]). For tests there
 * is `FakeTalosClient` in talos-kmp-testing.
 *
 * ## Threads and cancellation
 *
 * A client may be used from several threads at once, and so may its writer. The suspend functions block no thread of
 * the caller: the network runs on threads of the client's own, and answers are decoded, sorted and converted on
 * `Dispatchers.Default`. They resume on the caller's dispatcher. Building a client does block (`TalosClients.create`).
 *
 * Cancelling a coroutine cancels its call and passes through as a `CancellationException`, never as a
 * [TalosException]. A read that was cancelled has no effect. A write that was cancelled has an unknown outcome, and
 * says so only here: no [TalosException.UnknownOutcome] is thrown.
 *
 * The flows of [logs] and [dmesg] are cold. A wrong argument is thrown at the call, every other failure in the flow. A
 * followed flow that completes without a failure means that the node ended the call.
 *
 * ## Closing
 *
 * [close] returns at once, releases the connections and ends what runs. It may be called twice and from any thread.
 * Every call it refuses or cuts short fails with [TalosException.ClientClosed], a kind of
 * [TalosException.Unavailable]: a closed client sends nothing, and a log stream ends its flow with it. A write under
 * way is [TalosException.UnknownOutcome] with that as its cause, and may be so although its request had not left yet.
 *
 * ## Text from a node
 *
 * Every text in an answer (names, models, serials, paths, messages, log lines, the YAML of a resource) is what the
 * node sent, unchecked: of any length, with control characters, escapes or right-to-left marks. The library does
 * not clean it; a consumer that shows it treats it as untrusted.
 *
 * ## Resources
 *
 * Talos keeps its state as resources of a type in a namespace, which `talosctl get` reads. [disks],
 * [networkLinks], [networkAddresses] and [mounts] read one type each and decode it; [resource] and [resources] read
 * any type the caller names and leave its spec undecoded. A list, [clusterMembers] included, is read whole; more than
 * 10,000 resources, or more than 32 MiB together as the node sent them, are [TalosException.Protocol]. So is any single
 * message of more than 32 MiB, Talos's own limit, for every call. The `os:reader` role reads every type but
 * the sensitive ones (the secrets namespace, for example), for which the node answers
 * [TalosException.PermissionDenied]. A type the node does not have is [TalosException.UnknownResourceType], a missing
 * resource [TalosException.NotFound].
 *
 * With an `os:admin` identity, and with no other role (`internal/app/resources/access.go` of Talos v1.14.7),
 * [resource] and [resources] return sensitive types too, and their spec ([TalosResource.yamlSpec],
 * [TalosResource.protoSpec]) holds the secret as it is: private keys of the cluster's certificate authorities, tokens.
 * A consumer that reads any type the user names does not log, cache or show such a spec without saying what it is.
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
 * - Bounded, in bytes of UTF-8 as the node sent them. A line longer than [LogLimits.maxLineBytes] is cut and marked
 *   [LogLine.truncated]. The stream is read at the node's pace whatever the collector does, and at most
 *   [LogLimits.maxBufferedBytes] wait for the collector: when it is slower, the oldest waiting lines are dropped
 *   and the next line says how many ([LogLine.skippedBefore]). The collector is never the reason the node stops
 *   sending, and a paused collector costs the buffer, not more.
 * - That also holds without `follow`. A node sends what it keeps of a log within a fraction of a second, so a
 *   collector that does work per line (a UI that renders each one) loses lines of a log it only wanted to read.
 *   To read without a gap, collect off the UI thread, hand the lines on in batches, and make
 *   [LogLimits.maxBufferedBytes] as large as what is asked for (`tailLines` times the length of a line plus 64
 *   bytes). A gap is never silent: [LogLine.skippedBefore] says so.
 * - One node. A stream comes from one node, like every call; to follow several nodes, collect one flow per node.
 * - Failures end the flow with a [TalosException], after the lines read before it: [TalosException.PermissionDenied]
 *   and the like as for every call, [TalosException.Failed] with status `UNKNOWN` for a log the node does not
 *   have, [TalosException.Unavailable] when no endpoint can be reached or the connection breaks. As long as no
 *   message has arrived, an endpoint that cannot be reached moves on to the next one. So does a stream that breaks
 *   before its first message: a node sends nothing, not even response headers, until it has a line, so the two look
 *   the same, and nothing is repeated by asking the next endpoint. After the first message a broken stream is a
 *   failure.
 * - No reconnecting. A followed stream ends by cancellation, by [close] or with a failure; a node that shuts down
 *   fails it ([TalosException.Unavailable] for a service log, [TalosException.Failed] for the kernel log). A node
 *   may also end the call without an error, and the flow then completes: treat that like a break. The consumer
 *   decides whether and when to collect again, and what to ask for then: the last lines again (`tailLines`) or
 *   only new ones (`tailLines = 0`). Talos has no "since" and lines carry no id, so a new collection either
 *   repeats lines or misses those written in between.
 * - No deadline with `follow`: a log may be quiet for hours. Without `follow` the node has to keep sending: a pause
 *   longer than the call timeout is [TalosException.DeadlineExceeded].
 * - A connection can die without a word: a phone changes networks, a NAT or a firewall forgets a connection that
 *   was quiet for too long, a node loses power. Nothing arrives then, and a quiet followed stream looks the same
 *   as before. The JVM client (`TalosClients`) pings its connections every six minutes and fails the streams of
 *   one that does not answer with [TalosException.Unavailable], so a dead connection is noticed within about
 *   12 minutes; more frequent pings are not possible, Talos resets a connection that pings more often than every
 *   five minutes. A consumer that has to know sooner watches its own calls: when one of its regular calls
 *   ([version], [machineStatus]) fails, or succeeds again after a gap, it cancels the stream and collects again.
 * - A client runs a limited number of streams at a time (64 unless it was built otherwise). A further one waits
 *   for a place without sending anything: a followed one for as long as it takes, one without `follow` for the call
 *   timeout, then it is [TalosException.DeadlineExceeded]. Cancelling a collector that waits returns at once.
 *
 * ## Writes
 *
 * Reboot and shutdown are not members of this interface: they are on its writer,
 * `client.writer(check)` of talos-kmp-writes ([writer]), which a module that writes declares and opts in to. The
 * writer is this client's own session: the same transports, endpoints and mutual-TLS identity, no further
 * authentication. It asks the caller's `SendCheck` right before each endpoint attempt of a write leaves. The roles
 * Talos requires, what an answer means and how to follow a write on the node are described there (`TalosWriter`).
 */
@SubclassOptInRequired(TalosClientImplementation::class)
public interface TalosClient : AutoCloseable {
    /** The Talos release of the node (`talosctl version`). */
    public suspend fun version(node: String? = null): TalosVersion

    /**
     * The node's hostname as its kernel has it: without the domain, so `node-1` where [clusterMembers] lists
     * `node-1.lan`. A node in docker answers its container's name, which Talos does not change there.
     */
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

    /** The disks of [node] (`talosctl get disks`), see "Resources" above. */
    public suspend fun disks(node: String? = null): List<Disk>

    /** The network links of [node] (`talosctl get links`), see "Resources" above. */
    public suspend fun networkLinks(node: String? = null): List<NetworkLink>

    /** The addresses of [node] (`talosctl get addresses`), see "Resources" above. */
    public suspend fun networkAddresses(node: String? = null): List<NetworkAddress>

    /** The mounts of the volumes of [node] (`talosctl get mountstatus`), see "Resources" above. */
    public suspend fun mounts(node: String? = null): List<Mount>

    /**
     * The resource [id] of [type] in [namespace] (`talosctl get <type> <id> --namespace <namespace>`), see
     * "Resources" above.
     *
     * @param namespace the namespace, for example `runtime`, `network` or `cluster`. `talosctl` takes the default
     *   namespace of the type when none is given; this call does not look it up.
     * @param type the full type in its exact case, `Disks.block.talos.dev`, not an alias such as `disks`. Talos
     *   checks the type without regard to case but finds resources by the exact one: `disks.block.talos.dev` passes
     *   the check and finds nothing.
     * @throws TalosException.UnknownResourceType when [node] does not have [type].
     * @throws TalosException.NotFound when it has the type but no such resource; also for [type] in the wrong case,
     *   and for a type the node knows asked in a namespace where it has none ([resources] is an empty list then).
     * @throws TalosException.PermissionDenied for a type the role may not read, and for a namespace [node] does not
     *   have: Talos answers that way for both.
     * @throws IllegalArgumentException for a blank argument or an invalid [node], before any call.
     */
    public suspend fun resource(namespace: String, type: String, id: String, node: String? = null): TalosResource

    /**
     * Every resource of [type] in [namespace] (`talosctl get <type> --namespace <namespace>`), sorted by id, see
     * [resource] for the arguments and failures. A type in the wrong case, or in a namespace that has none of it,
     * is an empty list, not [TalosException.UnknownResourceType].
     */
    public suspend fun resources(namespace: String, type: String, node: String? = null): List<TalosResource>

    /**
     * The ids of the logs [node] keeps, sorted: what [logs] takes. Not the same list as [services]:
     * `controller-runtime` or `dns-resolve-cache` are logs but not services.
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
        limits: LogLimits = LogLimits.DEFAULT,
    ): Flow<LogLine>

    /**
     * The kernel log of [node], line by line (`talosctl dmesg`), see "Log streams" above. A kernel message is a
     * line `facility: level: [RFC 3339 time]: text`; some are followed by continuation lines that start with a
     * space (`SUBSYSTEM=...`, `DEVICE=...`).
     *
     * @param follow keep the stream open and deliver new messages until the collector is cancelled.
     * @param onlyNew skip what the kernel buffer holds and deliver only new messages (`talosctl dmesg --tail`); useful
     *   only with [follow].
     * @throws IllegalArgumentException for an invalid [node], before any call.
     */
    public fun dmesg(
        node: String? = null,
        follow: Boolean = false,
        onlyNew: Boolean = false,
        limits: LogLimits = LogLimits.DEFAULT,
    ): Flow<LogLine>
}
