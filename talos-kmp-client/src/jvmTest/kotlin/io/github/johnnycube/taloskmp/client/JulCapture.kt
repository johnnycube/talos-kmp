package io.github.johnnycube.taloskmp.client

import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * Everything logged through `java.util.logging` while it is open, from every logger. Bouncy Castle's JSSE logs there,
 * and on Android that ends up in logcat.
 */
internal class JulCapture : AutoCloseable {
    private val root = Logger.getLogger("")
    private val bouncyCastle = Logger.getLogger("org.bouncycastle")
    private val previousLevel = bouncyCastle.level
    val records = CopyOnWriteArrayList<LogRecord>()
    private val handler = object : Handler() {
        override fun publish(record: LogRecord) {
            records += record
        }

        override fun flush() = Unit

        override fun close() = Unit
    }

    init {
        handler.level = Level.ALL
        // Bouncy Castle's FINE records too, so that a test sees what it does, not only what it complains about.
        bouncyCastle.level = Level.FINE
        root.addHandler(handler)
    }

    /** The records at [level] and above, one line each, without those of the test's own server. */
    fun atLeast(level: Level): List<String> = records.filter { it.level.intValue() >= level.intValue() && !it.isServers() }
        .map { "${it.level} ${it.loggerName}: ${it.message} ${it.thrown ?: ""}" }

    /**
     * Whether the test's server wrote it: `FakeApid` runs on Bouncy Castle's JSSE too, and it complains about a client
     * that leaves before it has answered the client's close_notify.
     */
    private fun LogRecord.isServers(): Boolean =
        loggerName.orEmpty().startsWith("mockwebserver3") || loggerName.orEmpty().endsWith(".ProvTlsServer") ||
            message.orEmpty().startsWith("[server #")

    override fun close() {
        root.removeHandler(handler)
        bouncyCastle.level = previousLevel
    }
}
