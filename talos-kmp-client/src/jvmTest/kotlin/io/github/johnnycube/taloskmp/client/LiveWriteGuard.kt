package io.github.johnnycube.taloskmp.client

/**
 * Whether [LiveTalosTest] may send writes (reboot, shutdown, upgrade) to a cluster: only where Talos refuses every
 * one of them before it acts, whatever the role of the talosconfig.
 *
 * - Every node runs in docker: its `Version` reports the platform `container`, where Talos refuses reboot, shutdown
 *   and upgrade with `FAILED_PRECONDITION`. The role does not count: Talos 1.6 to 1.11 run apid without RBAC unless it
 *   is turned on, and then an `os:reader` certificate may do what `os:admin` may.
 * - Every node reports Talos 1.12 or newer, the versions this library supports and whose rules the test expects.
 */
internal object LiveWriteGuard {
    /** Null when the writes may be sent to these nodes (address to its `Version` answer), otherwise why not. */
    fun refusal(nodes: Map<String, TalosVersion>): String? {
        if (nodes.isEmpty()) return "no node to check"
        val outside = nodes.filterValues { it.platform != "container" }
        if (outside.isNotEmpty()) {
            return "not every node runs in docker (${outside.map { "${it.key}: ${it.value.platform.ifEmpty { "no platform" }}" }}): " +
                "a write could change a real machine"
        }
        val older = nodes.filterValues { !atLeast112(it.tag) }
        if (older.isNotEmpty()) return "not every node runs Talos 1.12 or newer (${older.map { "${it.key}: ${it.value.tag}" }})"
        return null
    }

    private fun atLeast112(tag: String): Boolean {
        val match = Regex("""^v(\d+)\.(\d+)\.\d+""").find(tag) ?: return false
        val (major, minor) = match.destructured
        val majorNumber = major.toIntOrNull() ?: return false
        val minorNumber = minor.toIntOrNull() ?: return false
        return majorNumber > 1 || (majorNumber == 1 && minorNumber >= 12)
    }
}
