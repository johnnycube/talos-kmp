package io.github.johnnycube.taloskmp.client

/**
 * One line of a log stream ([TalosClient.logs], [TalosClient.dmesg]), without its line end.
 *
 * The text is what the node sent, decoded as UTF-8; bytes that are not UTF-8 become U+FFFD. It is not cleaned: a
 * service may log ANSI escapes and control characters.
 */
public class LogLine(
    public val text: String,
    /** The line was longer than [LogLimits.maxLineBytes]: [text] is its beginning, the rest is gone. */
    public val truncated: Boolean = false,
    /**
     * Lines dropped right before this one because the collector was slower than the stream, see
     * [LogLimits.maxBufferedBytes]. Zero when nothing is missing.
     */
    public val skippedBefore: Int = 0,
) {
    override fun equals(other: Any?): Boolean = other is LogLine &&
        other.text == text &&
        other.truncated == truncated &&
        other.skippedBefore == skippedBefore

    override fun hashCode(): Int = hashOf(text, truncated, skippedBefore)

    override fun toString(): String = "LogLine(text=$text, truncated=$truncated, skippedBefore=$skippedBefore)"
}

/**
 * Where a log lives on a node, what `talosctl logs --namespace` selects. Not public yet: it comes back together with
 * a call that lists the containers, see docs/ROADMAP.md.
 */
internal enum class LogNamespace {
    /**
     * Logs Talos keeps itself: the services (`kubelet`, `etcd`, `apid`, ...) and a few more (`controller-runtime`,
     * `dns-resolve-cache`, ...). [TalosClient.logIds] lists them.
     */
    SYSTEM,

    /**
     * Logs of Kubernetes containers, read on the node through the CRI (`talosctl logs --namespace cri`), which
     * works when the Kubernetes API does not. The id is the container's as `talosctl containers --namespace cri`
     * shows it, `namespace/pod:container:id`. A line is as the CRI wrote it: `time stream tag text`.
     */
    KUBERNETES,
}

/**
 * Bounds of a log stream, in bytes of UTF-8 text as the node sent it. What the lines take on the heap is more: a
 * string of text that is not Latin-1 takes two bytes per character, so about double for such a log.
 *
 * @property maxLineBytes the longest line delivered whole, 4 bytes to 1 MiB. A longer one is cut there (never inside
 *   a character) and marked [LogLine.truncated]; a line without an end cannot grow without bound.
 * @property maxBufferedBytes how much text may wait for a slow collector, each line counting as its bytes plus 64.
 *   Beyond that the oldest waiting lines are dropped and the next line delivered says how many
 *   ([LogLine.skippedBefore]). The newest line is always kept. This holds for every stream, also for one that is
 *   not followed: to read a whole log without a gap, make this as large as what is asked for.
 */
public class LogLimits(
    public val maxLineBytes: Int = DEFAULT_MAX_LINE_BYTES,
    public val maxBufferedBytes: Int = DEFAULT_MAX_BUFFERED_BYTES,
) {
    init {
        require(maxLineBytes in MIN_LINE_BYTES..MAX_LINE_BYTES) { "maxLineBytes must be $MIN_LINE_BYTES to $MAX_LINE_BYTES" }
        require(maxBufferedBytes > 0) { "maxBufferedBytes must be positive" }
    }

    override fun equals(other: Any?): Boolean =
        other is LogLimits && other.maxLineBytes == maxLineBytes && other.maxBufferedBytes == maxBufferedBytes

    override fun hashCode(): Int = maxLineBytes * 31 + maxBufferedBytes

    override fun toString(): String = "LogLimits(maxLineBytes=$maxLineBytes, maxBufferedBytes=$maxBufferedBytes)"

    public companion object {
        /** 16 KiB, the longest line the CRI writes to a container log. */
        public val DEFAULT_MAX_LINE_BYTES: Int = 16 * 1024

        /**
         * 4 MiB. A node keeps about 1 MiB of one service log; with what a waiting line counts on top of its text
         * that fits unless the lines are shorter than about 20 bytes on average.
         */
        public val DEFAULT_MAX_BUFFERED_BYTES: Int = 4 * 1024 * 1024

        /** What a waiting line counts on top of its text, so that a flood of empty lines is bounded too. */
        internal const val LINE_OVERHEAD_BYTES: Int = 64

        /** The smallest [maxLineBytes]: room for one UTF-8 character. */
        internal const val MIN_LINE_BYTES: Int = 4

        /** The largest [maxLineBytes]. A line is held whole while it is read. */
        internal const val MAX_LINE_BYTES: Int = 1024 * 1024

        // Below the two it is made of: they have to be initialized first.

        /** The defaults. */
        public val DEFAULT: LogLimits = LogLimits()
    }
}
