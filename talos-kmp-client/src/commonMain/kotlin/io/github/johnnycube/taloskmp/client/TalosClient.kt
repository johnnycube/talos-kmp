package io.github.johnnycube.taloskmp.client

import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration

/**
 * Access to the Talos API (apid): read calls, and the writes [reboot], [shutdown] and [upgrade]. Every call goes to
 * one node: [node] names it by address or hostname, as `talosctl --nodes` does; null asks the endpoint itself (not
 * for a write).
 *
 * Calls throw [TalosException]. Closing the client releases its connections and ends its log streams.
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
 * any type the caller names and leave its spec undecoded. A list is read whole and sorted by id; more than 10,000
 * resources, or specs of more than 32 MiB together (protobuf bytes plus YAML characters), are
 * [TalosException.Protocol]. One resource is not bounded: Wire sets no maximum size for a message, see
 * [GrpcTalosClient]. The `os:reader` role reads every type but the sensitive ones (the secrets namespace, for
 * example), for which the node answers [TalosException.PermissionDenied]. A type the node does not have is
 * [TalosException.UnknownResourceType], a missing resource [TalosException.NotFound].
 *
 * With an `os:operator` or `os:admin` identity, [resource] and [resources] return sensitive types too, and their
 * spec ([TalosResource.yamlSpec], [TalosResource.protoSpec]) holds the secret as it is: private keys of the
 * cluster's certificate authorities, tokens. A consumer that reads any type the user names does not log, cache or
 * show such a spec without saying what it is.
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
 * [reboot], [shutdown] and [upgrade] change a machine; nothing else in this client does. Each goes to exactly one
 * node, which the caller names: no null for "the endpoint", no list.
 *
 * - **Roles.** Talos decides by the role of the client certificate (`internal/app/machined/pkg/system/services/
 *   machined.go`, the same in 1.12, 1.13 and 1.14): [reboot] and [shutdown] need `os:operator` or `os:admin`,
 *   [upgrade] needs `os:admin`. Any other role is [TalosException.PermissionDenied], before the node does anything.
 * - **Accepted is not done.** Talos answers as soon as it has started the action ([WriteAccepted]); the action runs
 *   on the node afterwards. [upgrade] answers later than the others: the node first pulls and checks the image and,
 *   on a control plane node, the health of etcd.
 * - **At most once.** The library never repeats a write, and the JVM transport never sends one request twice (no
 *   redirects, no retries of OkHttp's own). A write moves on to the next endpoint only when the request certainly
 *   did not leave: the endpoint could not be reached or its TLS handshake failed ([TalosException.Unavailable] when
 *   none could). With a `GrpcClient` built elsewhere than in `TalosClients`, the library cannot tell that, and every
 *   transport failure of a write is an unknown outcome; such a client must not redirect or retry by itself either.
 * - **Three kinds of result.** A [WriteAccepted]: the node took the write. A refusal, and nothing happened: a status
 *   that Talos gives before it acts, `PERMISSION_DENIED` ([TalosException.PermissionDenied]), `UNAUTHENTICATED`,
 *   `NOT_FOUND`, and as [TalosException.Failed] `FAILED_PRECONDITION` (such as "method is not supported in container
 *   mode" from a node in docker), `INVALID_ARGUMENT`, `UNIMPLEMENTED`, and `UNKNOWN`, the status of a plain error of a
 *   Talos handler, except for a staged upgrade; or [TalosException.Unavailable] when no endpoint could be reached.
 *   [TalosException.UnknownOutcome] for everything else: a timeout, a call that broke after the request was on its
 *   way, any other status (`UNAVAILABLE`, `DEADLINE_EXCEEDED`, `INTERNAL`, `RESOURCE_EXHAUSTED`, ...), `UNKNOWN` for a
 *   staged upgrade (Talos may have recorded the staged image before it failed), an answer that cannot be read. The
 *   write may or may not have happened. Show it as such, never as a success or a failure, and do not repeat it before
 *   looking at the node. A coroutine cancelled while its write is under way leaves the same uncertainty; the
 *   cancellation is rethrown as it is.
 * - **Following it.** Poll [machineStatus], every few seconds: the stage goes from [MachineStage.RUNNING] to
 *   [MachineStage.REBOOTING], [MachineStage.SHUTTING_DOWN] or [MachineStage.UPGRADING], then the node cannot be
 *   reached ([TalosException.Unavailable], [TalosException.DeadlineExceeded]), then it is [MachineStage.BOOTING] and
 *   finally [MachineStage.RUNNING] and ready again. A shut-down node stays unreachable. After an upgrade, [version]
 *   says which release runs. A poll that never saw the node leave [MachineStage.RUNNING] does not prove that
 *   nothing happened: a reboot by kexec can be over between two polls. The node's event stream (`talosctl events`, which carries [WriteAccepted.actorId]) is not
 *   offered by this library.
 */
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
     * @param tail skip what the kernel buffer holds and deliver only new messages; useful only with [follow].
     * @throws IllegalArgumentException for an invalid [node], before any call.
     */
    public fun dmesg(
        node: String? = null,
        follow: Boolean = false,
        tail: Boolean = false,
        limits: LogLimits = LogLimits.DEFAULT,
    ): Flow<LogLine>

    /**
     * Reboots [node] (`talosctl reboot`), see "Writes" above. Talos stops the pods and services and restarts; it does
     * not cordon or drain the Kubernetes node (`talosctl reboot --drain` does that itself, through Kubernetes), and it
     * does not check etcd: rebooting a control plane node takes its etcd member away until it is back.
     *
     * Needs `os:operator` or `os:admin`.
     *
     * @throws IllegalArgumentException for a [node] that is empty or has a character other than printable ASCII, or a comma, before any call.
     * @throws TalosException.UnknownOutcome when it cannot be told whether the node took the request.
     */
    public suspend fun reboot(node: String, mode: RebootMode = RebootMode.DEFAULT): WriteAccepted

    /**
     * Shuts [node] down (`talosctl shutdown`), see "Writes" above. The machine powers off and stays off: only its
     * power button, its BMC or its hypervisor brings it back.
     *
     * Needs `os:operator` or `os:admin`.
     *
     * @param force power off without cordoning and draining the Kubernetes node first.
     * @throws IllegalArgumentException for a [node] that is empty or has a character other than printable ASCII, or a comma, before any call.
     * @throws TalosException.UnknownOutcome when it cannot be told whether the node took the request.
     */
    public suspend fun shutdown(node: String, force: Boolean = false): WriteAccepted

    /**
     * Upgrades [node] to the Talos installer [image] (`talosctl upgrade` of 1.12, `talosctl upgrade --legacy` since
     * 1.13), see "Writes" above. The node
     * pulls and checks the image, and on a control plane node checks that etcd is healthy and that no other member
     * is upgrading, before it answers; then it cordons and drains the Kubernetes node, installs the image and
     * reboots into it. An image that cannot be pulled, or an unhealthy etcd, is a [TalosException.Failed] and
     * nothing happened.
     *
     * This is `machine.MachineService/Upgrade`, the one upgrade call of Talos 1.12 and the one that does all of
     * that on the node. Talos marks it deprecated since 1.13 and announces its removal for 1.18; its replacement,
     * the `LifecycleService`, only installs the image and leaves pulling, draining and rebooting to the client.
     *
     * Needs `os:admin`.
     *
     * @param image the installer image, for example `ghcr.io/siderolabs/installer:v1.14.7` or an Image Factory
     *   image with the machine's extensions. Talos checks it; this call only refuses a blank one.
     * @param stage write the upgrade to be installed during the next boot, and reboot now (`--stage`): for a node
     *   whose files are in use.
     * @param force skip the checks of etcd's health and members on a control plane node. Talos warns that this
     *   may lose data.
     * @param rebootMode how the node restarts into the new release.
     * @param timeout how long the node may take to answer. It answers after it has pulled the image, which may
     *   take minutes on a slow link. When the time is up, the call is [TalosException.UnknownOutcome].
     * @throws IllegalArgumentException for a [node] that is empty or has a character other than printable ASCII, or a comma, a blank [image] or a
     *   [timeout] that is not positive, before any call.
     * @throws TalosException.UnknownOutcome when it cannot be told whether the node took the request.
     */
    public suspend fun upgrade(
        node: String,
        image: String,
        stage: Boolean = false,
        force: Boolean = false,
        rebootMode: RebootMode = RebootMode.DEFAULT,
        timeout: Duration = GrpcTalosClient.DEFAULT_UPGRADE_TIMEOUT,
    ): WriteAccepted
}
