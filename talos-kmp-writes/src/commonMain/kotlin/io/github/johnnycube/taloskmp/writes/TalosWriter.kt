package io.github.johnnycube.taloskmp.writes

import io.github.johnnycube.taloskmp.client.RebootMode
import io.github.johnnycube.taloskmp.client.WriteAccepted
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * The writes of one connected Talos client: [reboot], [shutdown] and [upgrade], the only calls of talos-kmp that change
 * a machine. Each asks a [SendCheck] right before every endpoint attempt leaves.
 *
 * ## One session, no second authentication
 *
 * A writer is never set up on its own. It comes only from a client that is already connected (`client.writer(check)`
 * in talos-kmp-client) and is a view of that client:
 *
 * - it sends over the client's own transports, to the client's own endpoints, in the client's order of endpoints;
 * - it presents the client's own mutual-TLS identity and trusts only the client's own CA; it holds no credentials,
 *   endpoints or TLS settings of its own and has no way to be given any;
 * - it needs no further authentication step, no second connection setup and no other credentials: the session that
 *   reads is the session that writes;
 * - it has no lifecycle of its own, no `close` and no companion: it owns nothing. Once the client is closed, every
 *   write of its writers fails with `TalosException.Unavailable` before the check is asked, also a write whose
 *   client is closed between two of its endpoint attempts. A client closed while a write is under way may end that
 *   write with `TalosException.UnknownOutcome` although its request had not left yet: the client cannot always tell
 *   then, and does not guess.
 *
 * That is why this artifact depends on nothing but the Kotlin standard library and offers no way to build a writer:
 * neither an endpoint nor a credential type can appear here. The TLS trust and the client identity are the client's
 * and stay unchanged by the writes; [OutgoingWrite.trust] only describes that trust to the check.
 *
 * ## Writes
 *
 * Each write goes to exactly one node, which the caller names: no null for "the endpoint", no list. A node that is
 * empty, or has a character other than printable ASCII, or a comma, is refused with `IllegalArgumentException` before
 * anything else, as are a blank image and a timeout that is not positive.
 *
 * - **The check, every attempt.** Before each endpoint attempt the writer builds the [OutgoingWrite] of that attempt
 *   and asks the [SendCheck]. A refusal, or a check that throws an `Exception`, ends the write with
 *   `TalosException.NotSent`: certainly nothing was sent, and no further endpoint is tried. An `Error` from the check
 *   leaves the write unchanged, with nothing sent either. See [SendCheck] for when exactly it is asked.
 * - **Roles.** Talos decides by the role of the client certificate (`internal/app/machined/pkg/system/services/
 *   machined.go`, the same in 1.12, 1.13, 1.14 and v1.15.0-rc.0): [reboot] and [shutdown] need `os:operator` or `os:admin`,
 *   [upgrade] needs `os:admin`. Any other role is `TalosException.PermissionDenied`, before the node does anything.
 * - **Accepted is not done.** Talos answers as soon as it has started the action ([WriteAccepted]); the action runs
 *   on the node afterwards. [upgrade] answers later than the others: the node first pulls and checks the image and,
 *   on a control plane node, the health of etcd.
 * - **At most once.** The library never repeats a write, and the JVM transport of `TalosClients` never sends one
 *   request twice (no redirects, no retries of OkHttp's own). A write moves on to the next endpoint only when the
 *   request certainly did not leave: the endpoint could not be reached or its TLS handshake failed
 *   (`TalosException.Unavailable` when none could). With a `GrpcClient` built elsewhere than in `TalosClients`, the
 *   library cannot tell that, and every transport failure of a write is an unknown outcome; such a client must not
 *   redirect or retry by itself either.
 * - **Four kinds of result.**
 *   - A [WriteAccepted]: the node took the write.
 *   - `TalosException.NotSent`: the check refused or threw; nothing was sent anywhere.
 *   - A refusal, and nothing happened: a status that Talos gives before it acts, `PERMISSION_DENIED`
 *     (`TalosException.PermissionDenied`), `UNAUTHENTICATED`, `NOT_FOUND`, and as `TalosException.Failed`
 *     `FAILED_PRECONDITION` (such as "method is not supported in container mode" from a node in docker),
 *     `INVALID_ARGUMENT`, `UNIMPLEMENTED`, and `UNKNOWN`, the status of a plain error of a Talos handler, except for a
 *     staged upgrade; or `TalosException.Unavailable` when no endpoint could be reached.
 *   - `TalosException.UnknownOutcome` for everything else: a timeout, a call that broke after the request was on its
 *     way, any other status (`UNAVAILABLE`, `DEADLINE_EXCEEDED`, `INTERNAL`, `RESOURCE_EXHAUSTED`, ...), `UNKNOWN`
 *     for a staged upgrade (Talos may have recorded the staged image before it failed), an answer that cannot be
 *     read. The write may or may not have happened. Show it as such, never as a success or a failure, and do not
 *     repeat it before looking at the node. A coroutine cancelled while its write is under way leaves the same
 *     uncertainty; the cancellation is rethrown as it is. So does a client closed while its write is under way, even
 *     before the request left.
 *
 *   Outside these four, a `TalosFenceRefusedException` (an `IllegalStateException`) from a write is a fault of the
 *   library (the path guard of its transport refused a request the writer should not have made): nothing was sent,
 *   no further endpoint was tried, and nothing tries it again.
 *
 *   The three ways a write ends without being sent or with an outcome nobody knows, each with a type of its own, as
 *   in kube-kmp: `TalosFenceRefusedException`, nothing sent, a bug of the library; a client closed before an
 *   endpoint attempt, `TalosException.Unavailable`, nothing sent; a client closed while the write is under way,
 *   `TalosException.UnknownOutcome`.
 * - **Following it.** Poll the client's `machineStatus`, every few seconds: the stage goes from `RUNNING` to
 *   `REBOOTING`, `SHUTTING_DOWN` or `UPGRADING`, then the node cannot be reached (`TalosException.Unavailable`,
 *   `TalosException.DeadlineExceeded`), then it is `BOOTING` and finally `RUNNING` and ready again. A shut-down node
 *   stays unreachable. After an upgrade, the client's `version` says which release runs. A poll that never saw the
 *   node leave `RUNNING` does not prove that nothing happened: a reboot by kexec can be over between two polls. The
 *   node's event stream (`talosctl events`, which carries [WriteAccepted.actorId]) is not offered by talos-kmp.
 */
@TalosWriteApi
public interface TalosWriter {
    /**
     * Reboots [node] (`talosctl reboot`). Talos stops the pods and services and restarts; it does not cordon or drain
     * the Kubernetes node, and it does not check etcd: rebooting a control plane node takes its etcd member away
     * until it is back.
     *
     * Needs `os:operator` or `os:admin`.
     *
     * @throws IllegalArgumentException for a [node] that is empty or has a character other than printable ASCII, or
     *   a comma, before any call and before the check is asked.
     */
    public suspend fun reboot(node: String, mode: RebootMode = RebootMode.DEFAULT): WriteAccepted

    /**
     * Shuts [node] down (`talosctl shutdown`). The machine powers off and stays off: only its power button, its BMC
     * or its hypervisor brings it back.
     *
     * Needs `os:operator` or `os:admin`.
     *
     * @param force power off without cordoning and draining the Kubernetes node first.
     * @throws IllegalArgumentException for a [node] that is empty or has a character other than printable ASCII, or
     *   a comma, before any call and before the check is asked.
     */
    public suspend fun shutdown(node: String, force: Boolean = false): WriteAccepted

    /**
     * Upgrades [node] to the Talos installer [image] (`machine.MachineService/Upgrade`, `talosctl upgrade --legacy`
     * since 1.13). The node pulls and checks the image, on a control plane node checks that etcd is healthy and that
     * no other member is upgrading, and only then answers; then it cordons and drains the Kubernetes node, installs
     * the image and reboots into it. An image that cannot be pulled, or an unhealthy etcd, is a
     * `TalosException.Failed` and nothing happened.
     *
     * This is the one upgrade call of Talos 1.12 and the one that does all of that on the node. Talos marks it
     * deprecated since 1.13 and announces its removal for 1.18; its replacement, the `LifecycleService`, only installs
     * the image and leaves pulling, draining and rebooting to the client.
     *
     * Needs `os:admin`.
     *
     * @param image the installer image, for example `ghcr.io/siderolabs/installer:v1.14.7` or an Image Factory image
     *   with the machine's extensions. Talos checks it; this call only refuses a blank one.
     * @param stage write the upgrade to be installed during the next boot, and reboot now (`--stage`).
     * @param force skip the checks of etcd's health and members on a control plane node. Talos warns that this may
     *   lose data.
     * @param rebootMode how the node restarts into the new release.
     * @param timeout how long the node may take to answer: 5 minutes unless given, the value of
     *   `GrpcTalosClient.DEFAULT_UPGRADE_TIMEOUT`, since the node answers only after it has pulled the image. When the
     *   time is up, the call is `TalosException.UnknownOutcome`.
     * @throws IllegalArgumentException for an invalid [node], a blank [image] or a [timeout] that is not positive,
     *   before any call and before the check is asked.
     */
    public suspend fun upgrade(
        node: String,
        image: String,
        stage: Boolean = false,
        force: Boolean = false,
        rebootMode: RebootMode = RebootMode.DEFAULT,
        timeout: Duration = 5.minutes,
    ): WriteAccepted
}
