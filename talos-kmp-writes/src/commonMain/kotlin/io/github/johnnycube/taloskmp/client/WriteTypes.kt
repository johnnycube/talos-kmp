package io.github.johnnycube.taloskmp.client

// What a write takes and gives back, in the client's package where it always was. It lives in talos-kmp-writes, below
// the client, so that the writes can be declared there without the client; a read never needs it.

/**
 * How a node restarts, for [io.github.johnnycube.taloskmp.writes.TalosWriter.reboot] and after
 * [io.github.johnnycube.taloskmp.writes.TalosWriter.upgrade]: the modes of `talosctl reboot --mode`.
 */
public enum class RebootMode {
    /** Talos's default: into the new kernel by kexec when the machine allows it, otherwise through the firmware. */
    DEFAULT,

    /** A full power cycle through the firmware, never kexec. */
    POWERCYCLE,
}

/**
 * The node accepted a write. Talos answers before it acts: the reboot, shutdown or upgrade runs on the node after
 * this answer, and accepted is not done. See "Writes" in [io.github.johnnycube.taloskmp.writes.TalosWriter] for how to
 * follow it.
 */
public class WriteAccepted(
    /**
     * The id Talos gave the action. The node's events carry it (`talosctl events --actor-id`); empty when the node
     * sent none.
     */
    public val actorId: String,
    /** What the node said: "Upgrade request received" for an upgrade, empty for a reboot and a shutdown. */
    public val ack: String,
) {
    override fun equals(other: Any?): Boolean = other is WriteAccepted && other.actorId == actorId && other.ack == ack

    override fun hashCode(): Int = actorId.hashCode() * 31 + ack.hashCode()

    override fun toString(): String = "WriteAccepted(actorId=$actorId, ack=$ack)"
}
