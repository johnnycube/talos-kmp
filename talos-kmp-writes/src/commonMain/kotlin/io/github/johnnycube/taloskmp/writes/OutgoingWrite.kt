package io.github.johnnycube.taloskmp.writes

/**
 * Which write of the Talos API an [OutgoingWrite] is. A later version may add one: a check names the action it allows and
 * refuses every other, and a `when` over this has an `else`.
 */
public enum class WriteAction {
    /** `machine.MachineService/Reboot`, [TalosWriter.reboot]. */
    REBOOT,

    /** `machine.MachineService/Shutdown`, [TalosWriter.shutdown]. */
    SHUTDOWN,
}

/**
 * Exactly what one endpoint attempt of a write is about to send, given to [SendCheck.allows] right before it leaves.
 * The writer builds one per attempt from the request it sends; the fields are the request's, not the caller's
 * arguments as they were given.
 *
 * The combination of fields is that of a real request, checked when one is built: a reboot has a [rebootMode] and no
 * [force]; a shutdown has no [rebootMode].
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
 *   included.
 * @property trust the TLS trust this attempt goes out with, from the client's TLS setup, never from the caller: for a
 *   client of `TalosClients` [TrustKind.CUSTOM_CA] with the SHA-256 of the DER of each certificate of its CA, in
 *   order. See [ConnectionTrust] for exactly what is hashed.
 * @property rebootMode how the node restarts; null for a shutdown.
 * @property force a shutdown without cordoning and draining first; false for a reboot.
 * @property attempt 1 for the first endpoint tried, 2 for the next one the write moves on to, and so on.
 */
public class OutgoingWrite(
    public val action: WriteAction,
    public val node: String,
    endpoint: String,
    public val trust: ConnectionTrust,
    public val rebootMode: RebootMode?,
    public val force: Boolean,
    public val attempt: Int,
) {
    public val endpoint: String = endpoint.lowercase()

    init {
        require(node.isNotEmpty()) { "the node must not be empty" }
        require(endpoint.isNotEmpty()) { "the endpoint must not be empty" }
        require(attempt >= 1) { "the attempt counts from 1" }
        when (action) {
            WriteAction.REBOOT -> require(rebootMode != null && !force) {
                "a reboot has a reboot mode and no force"
            }
            WriteAction.SHUTDOWN -> require(rebootMode == null) { "a shutdown has no reboot mode" }
        }
    }

    override fun equals(other: Any?): Boolean = other is OutgoingWrite && other.action == action && other.node == node &&
        other.endpoint == endpoint && other.trust == trust && other.rebootMode == rebootMode && other.force == force &&
        other.attempt == attempt

    override fun hashCode(): Int = listOf(action, node, endpoint, trust, rebootMode, force, attempt).hashCode()

    override fun toString(): String = buildString {
        append("OutgoingWrite(").append(action).append(" of ").append(node).append(" at ").append(endpoint)
        append(", ").append(trust.kind)
        rebootMode?.let { append(", rebootMode=").append(it) }
        if (force) append(", force")
        append(", attempt ").append(attempt).append(')')
    }
}
