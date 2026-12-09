package io.github.johnnycube.taloskmp.writes

import io.github.johnnycube.taloskmp.client.RebootMode

/** Which write of the Talos API an [OutgoingWrite] is. */
public enum class WriteAction {
    /** `machine.MachineService/Reboot`, [TalosWriter.reboot]. */
    REBOOT,

    /** `machine.MachineService/Shutdown`, [TalosWriter.shutdown]. */
    SHUTDOWN,

    /** `machine.MachineService/Upgrade`, [TalosWriter.upgrade]. */
    UPGRADE,
}

/**
 * Exactly what one endpoint attempt of a write is about to send, given to [SendCheck.allows] right before it leaves.
 * The writer builds one per attempt from the request it sends; the fields are the request's, not the caller's
 * arguments as they were given.
 *
 * The combination of fields is that of a real request, checked when one is built: a reboot has a [rebootMode] and no
 * [force], [image] or [stage]; a shutdown has none of [rebootMode], [image] and [stage]; an upgrade has an [image]
 * and a [rebootMode].
 *
 * @property action which write.
 * @property node the node the write goes to, the `node` metadata of the call: an address or a host name, never a
 *   list.
 * @property endpoint the endpoint of this attempt, as `host:port` (`[address]:port` for an IPv6 literal), the text of
 *   the client's `TalosEndpoint.toString()` with the host lowercased: the constructor lowercases it, so
 *   `Node-1.LAN:50000` and `node-1.lan:50000` compare equal as text. It is one of the endpoints of the client the
 *   writer came from: a writer sends only over its client's own transports. For a client of `TalosClients` it is the
 *   address the attempt is dialled at: the server's certificate is checked against this host and the client's CA
 *   alone, and talos-kmp has no TLS server-name override, so it names the server the attempt can reach, its TLS name
 *   included. For a `GrpcTalosClient` over transports a consumer built itself, it is only the label of the
 *   `TalosTransport` the attempt goes to; where that transport's `GrpcClient` connects is the consumer's.
 * @property trust the TLS trust this attempt goes out with, from the client's TLS setup, never from the caller: for a
 *   client of `TalosClients` [TrustKind.CUSTOM_CA] with the SHA-256 of the DER of each certificate of its CA, in
 *   order; [TrustKind.UNKNOWN] over a transport a consumer built. See [ConnectionTrust] for exactly what is hashed.
 * @property rebootMode how the node restarts: the mode of a reboot, or the reboot mode of an upgrade; null for a
 *   shutdown.
 * @property force a shutdown without cordoning and draining first, or an upgrade that skips the etcd checks; false
 *   for a reboot.
 * @property image the installer image of an upgrade, exactly as sent; null for the others.
 * @property stage a staged upgrade; false for the others.
 * @property attempt 1 for the first endpoint tried, 2 for the next one the write moves on to, and so on.
 */
public class OutgoingWrite(
    public val action: WriteAction,
    public val node: String,
    endpoint: String,
    public val trust: ConnectionTrust,
    public val rebootMode: RebootMode?,
    public val force: Boolean,
    public val image: String?,
    public val stage: Boolean,
    public val attempt: Int,
) {
    public val endpoint: String = endpoint.lowercase()

    init {
        require(node.isNotEmpty()) { "the node must not be empty" }
        require(endpoint.isNotEmpty()) { "the endpoint must not be empty" }
        require(attempt >= 1) { "the attempt counts from 1" }
        when (action) {
            WriteAction.REBOOT -> require(rebootMode != null && !force && image == null && !stage) {
                "a reboot has a reboot mode and no force, image or stage"
            }
            WriteAction.SHUTDOWN -> require(rebootMode == null && image == null && !stage) {
                "a shutdown has no reboot mode, image or stage"
            }
            WriteAction.UPGRADE -> require(rebootMode != null && !image.isNullOrBlank()) {
                "an upgrade has an image and a reboot mode"
            }
        }
    }

    override fun toString(): String = buildString {
        append("OutgoingWrite(").append(action).append(" of ").append(node).append(" at ").append(endpoint)
        append(", ").append(trust.kind)
        rebootMode?.let { append(", rebootMode=").append(it) }
        if (force) append(", force")
        image?.let { append(", image=").append(it) }
        if (stage) append(", stage")
        append(", attempt ").append(attempt).append(')')
    }
}
