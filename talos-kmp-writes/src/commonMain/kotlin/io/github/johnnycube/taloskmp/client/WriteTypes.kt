package io.github.johnnycube.taloskmp.client

// What a write takes and gives back, in the client's package where it always was. It lives in talos-kmp-writes, below
// the client, so that the writes can be declared there without the client; a read never needs it.

/** How a node restarts, for `TalosClient.reboot` and after `TalosClient.upgrade`: the modes of `talosctl reboot --mode`. */
public enum class RebootMode {
    /** Talos's default: into the new kernel by kexec when the machine allows it, otherwise through the firmware. */
    DEFAULT,

    /** A full power cycle through the firmware, never kexec. */
    POWERCYCLE,
}

/**
 * The node accepted a write. Talos answers before it acts: the reboot, shutdown or upgrade runs on the node after
 * this answer, and accepted is not done. See "Writes" in `TalosClient` for how to follow it.
 */
public data class WriteAccepted(
    /**
     * The id Talos gave the action. The node's events carry it (`talosctl events --actor-id`); empty when the node
     * sent none.
     */
    public val actorId: String,
    /** What the node said: "Upgrade request received" for an upgrade, empty for a reboot and a shutdown. */
    public val ack: String,
)
