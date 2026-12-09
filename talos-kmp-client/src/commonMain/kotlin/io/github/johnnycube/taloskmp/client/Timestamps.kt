package io.github.johnnycube.taloskmp.client

import kotlin.time.Instant

/**
 * The time a protobuf `Timestamp` from a node names, or null when it names none. Talos sends Go's zero time
 * (0001-01-01T00:00:00Z) for a time that has not happened, such as the last health change of a service that has not
 * been checked yet; it is handed out as null, never as a date. A time at or before the Unix epoch is null too: no node
 * runs then, and a clock that says so has not been set.
 */
internal fun com.squareup.wire.Instant.toTimeOrNull(): Instant? {
    val seconds = getEpochSecond()
    val nanos = getNano()
    if (seconds < 0 || (seconds == 0L && nanos == 0)) return null
    return Instant.fromEpochSeconds(seconds, nanos)
}
