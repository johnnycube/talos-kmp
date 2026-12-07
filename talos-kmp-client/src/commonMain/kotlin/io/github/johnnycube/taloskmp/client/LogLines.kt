package io.github.johnnycube.taloskmp.client

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.Buffer
import okio.ByteString

/**
 * Cuts the bytes of a log stream into lines. Talos sends a log in chunks of up to 1024 bytes that end anywhere, also
 * inside a line or inside a UTF-8 character, so the bytes are split at the line feed first (a byte that is never part
 * of a longer UTF-8 sequence) and each line is decoded whole.
 *
 * A line longer than [maxLineBytes] is delivered cut, as soon as it is that long, and the rest of it up to its line
 * feed is skipped: what is held back never exceeds [maxLineBytes] plus one chunk. The carriage return of a line
 * that ends in CR LF is not text and does not count. Not thread-safe.
 */
internal class LineSplitter(private val maxLineBytes: Int) {
    private val pending = Buffer()

    /** How much of [pending] is known to hold no line feed. */
    private var scanned = 0L

    /** Inside a line whose beginning went out cut: everything up to the next line feed is dropped. */
    private var skipping = false

    /** Adds [bytes] and returns the lines they complete, oldest first. */
    fun feed(bytes: ByteString): List<SplitLine> {
        pending.write(bytes)
        var lines: MutableList<SplitLine>? = null
        while (true) {
            val lineFeed = pending.indexOf(LINE_FEED, scanned)
            if (skipping) {
                if (lineFeed < 0) {
                    pending.clear()
                    scanned = 0
                    break
                }
                pending.skip(lineFeed + 1)
                scanned = 0
                skipping = false
            } else if (lineFeed in 0..maxLineBytes || (lineFeed == maxLineBytes + 1L && endsInCarriageReturn(lineFeed))) {
                val line = pending.readByteString(lineFeed)
                pending.skip(1)
                scanned = 0
                lines = (lines ?: mutableListOf()).also { it += SplitLine(line.withoutCarriageReturn().utf8(), false, line.size) }
            } else if (lineFeed < 0 && pending.size == maxLineBytes + 1L && endsInCarriageReturn(pending.size)) {
                // As long as the limit, then a carriage return: whole if a line feed is next.
                scanned = pending.size
                break
            } else if (lineFeed > maxLineBytes || pending.size > maxLineBytes) {
                val line = pending.readByteString(characterBoundary())
                scanned = 0
                skipping = true
                lines = (lines ?: mutableListOf()).also { it += SplitLine(line.utf8(), true, line.size) }
            } else {
                scanned = pending.size
                break
            }
        }
        return lines ?: emptyList()
    }

    /** The stream ended: what is left without a line feed is the last line. */
    fun finish(): SplitLine? {
        val last = if (!skipping && pending.size > 0) {
            val line = pending.readByteString()
            SplitLine(line.withoutCarriageReturn().utf8(), false, line.size)
        } else {
            null
        }
        pending.clear()
        scanned = 0
        skipping = false
        return last
    }

    private fun endsInCarriageReturn(size: Long): Boolean = pending[size - 1] == CARRIAGE_RETURN

    /** Where to cut at or below [maxLineBytes] without splitting a UTF-8 character. */
    private fun characterBoundary(): Long {
        var cut = maxLineBytes.toLong()
        var steps = 0
        // A character has at most three continuation bytes (10xxxxxx). More than that is not UTF-8: cut at the limit.
        while (steps < MAX_CONTINUATION_BYTES && cut > 0 && pending[cut].toInt() and 0xC0 == 0x80) {
            cut--
            steps++
        }
        return if (pending[cut].toInt() and 0xC0 == 0x80) maxLineBytes.toLong() else cut
    }

    private fun ByteString.withoutCarriageReturn(): ByteString =
        if (size > 0 && this[size - 1] == CARRIAGE_RETURN) substring(0, size - 1) else this

    private companion object {
        const val LINE_FEED = '\n'.code.toByte()
        const val CARRIAGE_RETURN = '\r'.code.toByte()
        const val MAX_CONTINUATION_BYTES = 3
    }
}

/** A line as [LineSplitter] cut it: its text and how many bytes it had on the wire. */
internal class SplitLine(val text: String, val truncated: Boolean, val size: Int)

/**
 * What a log stream has read and its collector has not taken yet: at most [maxBytes], counted as each line's bytes
 * on the wire plus [LogLimits.LINE_OVERHEAD_BYTES]. When a line does not fit, the oldest go and the next line taken reports how
 * many. The stream is always read at the pace of the node, never at the pace of the collector: a stalled HTTP/2
 * stream would fill the flow-control window of its connection and stall every other call on it.
 */
internal class LineBuffer(private val maxBytes: Int) {
    private val mutex = Mutex()
    private val lines = ArrayDeque<Entry>()
    private var bytes = 0L
    private var dropped = 0
    private var ended = false
    private var failure: TalosException? = null
    private val changed = Channel<Unit>(Channel.CONFLATED)

    private class Entry(val text: String, val truncated: Boolean, val cost: Long)

    suspend fun add(added: List<SplitLine>) {
        if (added.isEmpty()) return
        mutex.withLock {
            for (line in added) {
                val entry = Entry(line.text, line.truncated, line.size.toLong() + LogLimits.LINE_OVERHEAD_BYTES)
                lines.addLast(entry)
                bytes += entry.cost
                while (bytes > maxBytes && lines.size > 1) {
                    bytes -= lines.removeFirst().cost
                    if (dropped < Int.MAX_VALUE) dropped++
                }
            }
        }
        changed.trySend(Unit)
    }

    /** No line follows. With a [failure] the collector gets it after the lines that still wait. */
    suspend fun end(failure: TalosException? = null) {
        mutex.withLock {
            ended = true
            this.failure = failure
        }
        changed.trySend(Unit)
    }

    /**
     * The next line, waiting for one. Null at the end of the stream.
     *
     * @throws TalosException when the stream failed, after its last line.
     */
    suspend fun take(): LogLine? {
        while (true) {
            mutex.withLock {
                val entry = lines.removeFirstOrNull()
                if (entry != null) {
                    bytes -= entry.cost
                    val skipped = dropped
                    dropped = 0
                    return LogLine(entry.text, entry.truncated, skipped)
                }
                if (ended) {
                    failure?.let { throw it }
                    return null
                }
            }
            changed.receive()
        }
    }
}
