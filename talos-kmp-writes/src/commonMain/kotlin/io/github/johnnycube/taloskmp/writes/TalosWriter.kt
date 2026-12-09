package io.github.johnnycube.taloskmp.writes

import io.github.johnnycube.taloskmp.client.RebootMode
import io.github.johnnycube.taloskmp.client.WriteAccepted
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * The writes of one connected Talos client: [reboot], [shutdown] and [upgrade], each asking a [SendCheck] right before
 * every endpoint attempt leaves.
 *
 * ## One session, no second authentication
 *
 * A writer is never set up on its own. It comes only from a client that is already connected (`client.writer(check)`
 * in `talos-kmp-client`) and is a view of that client:
 *
 * - it sends over the client's own transports, to the client's own endpoints, in the client's order of endpoints;
 * - it presents the client's own mutual-TLS identity and trusts only the client's own CA; it holds no credentials,
 *   endpoints or TLS settings of its own and has no way to be given any;
 * - it needs no further authentication step, no second connection setup and no other credentials: the session that
 *   reads is the session that writes;
 * - it has no lifecycle of its own and no `close`: it owns nothing. Closing the client ends its writers, which then
 *   fail as the client's calls do.
 *
 * That is why this artifact depends on nothing but the Kotlin standard library and offers no way to build a writer:
 * neither an endpoint nor a credential type can appear here. The TLS trust and the client identity are the client's
 * and stay unchanged by the writes.
 *
 * ## What a write does
 *
 * Each write goes to exactly one node, which the caller names (no null for "the endpoint", no list). The roles,
 * the meaning of an answer and how to follow a write on the node are those of "Writes" in `TalosClient`:
 *
 * - **At most once.** A write is never repeated. It moves on to the next endpoint only when its request certainly
 *   did not leave (the endpoint could not be reached or its TLS handshake failed).
 * - **The check, every attempt.** Before each endpoint attempt the writer builds the [OutgoingWrite] of that attempt
 *   and asks the [SendCheck]. A refusal (or a check that throws) ends the write with `TalosException.NotSent`:
 *   certainly nothing was sent, and no further endpoint is tried.
 * - **Results.** A [WriteAccepted]: the node took the write, which runs afterwards. `TalosException.NotSent`: the
 *   check refused, nothing happened. A refusal by Talos before it acts (`PermissionDenied`, `Unauthenticated`,
 *   `NotFound`, `Failed`) or `Unavailable` when no endpoint could be reached: nothing happened.
 *   `TalosException.UnknownOutcome`: the write may or may not have been carried out; look at the node before
 *   anything else, never repeat it blindly.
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
     * the image and reboots into it.
     *
     * Needs `os:admin`.
     *
     * @param image the installer image. Talos checks it; this call only refuses a blank one.
     * @param stage write the upgrade to be installed during the next boot, and reboot now (`--stage`).
     * @param force skip the checks of etcd's health and members on a control plane node. Talos warns that this may
     *   lose data.
     * @param rebootMode how the node restarts into the new release.
     * @param timeout how long the node may take to answer, [DEFAULT_UPGRADE_TIMEOUT] unless given. When the time is
     *   up, the call is `TalosException.UnknownOutcome`.
     * @throws IllegalArgumentException for an invalid [node], a blank [image] or a [timeout] that is not positive,
     *   before any call and before the check is asked.
     */
    public suspend fun upgrade(
        node: String,
        image: String,
        stage: Boolean = false,
        force: Boolean = false,
        rebootMode: RebootMode = RebootMode.DEFAULT,
        timeout: Duration = DEFAULT_UPGRADE_TIMEOUT,
    ): WriteAccepted

    public companion object {
        /**
         * How long [upgrade] waits for the node's answer unless told otherwise: 5 minutes, since the node answers
         * only after it has pulled the image. `GrpcTalosClient.DEFAULT_UPGRADE_TIMEOUT` is this value.
         */
        public val DEFAULT_UPGRADE_TIMEOUT: Duration = 5.minutes
    }
}
