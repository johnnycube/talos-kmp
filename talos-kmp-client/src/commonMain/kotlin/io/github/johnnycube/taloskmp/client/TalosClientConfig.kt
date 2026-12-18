package io.github.johnnycube.taloskmp.client

import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The settings of a client, set in the block of `TalosClients.create` and `TalosClients.fromContext`:
 *
 * ```
 * TalosClients.create(endpoints, caPem, identity) { callTimeout = 10.seconds }
 * ```
 *
 * A setting left out has its default. They are read once, when the block has run: a client does not change afterwards.
 * A default may change in a minor release, with a note; set what your code depends on.
 *
 * A [connectTimeout] that is set must be below [callTimeout], set or not. That is checked when the block has run, so the
 * order of the two lines does not matter; no client is built otherwise (`IllegalArgumentException`). One that is not set
 * follows [callTimeout] and needs no check.
 *
 * Better keep [connectTimeout] well under half of [callTimeout]. Connecting and the TLS handshake may take it each, once
 * more for every further address of a host name. When they use up [callTimeout], the call ends there
 * ([TalosException.DeadlineExceeded]) and the next endpoint is never asked: a first endpoint that takes the connection and
 * stays silent is enough. Looking up a host name is bounded by [callTimeout] only.
 */
public class TalosClientConfig internal constructor() {
    /**
     * How long one endpoint may take to answer a call, 15 seconds unless set: the time from connecting to the whole
     * answer. It bounds each endpoint attempt, not the whole call: an endpoint that cannot be reached and is tried
     * before the one that answers costs its own time, [connectTimeout] at most for connecting and for the handshake. When it is up the call
     * is [TalosException.DeadlineExceeded], a write [TalosException.UnknownOutcome].
     *
     * The client runs 64 reads at a time, for all endpoints and nodes together. A further one waits until another ends, and
     * the wait counts too. A write never waits.
     *
     * A followed log stream has none; one that is not followed may pause for this
     * long, and waits this long for a place ([maxLogStreams]).
     *
     * @throws IllegalArgumentException for less than a millisecond or more than a day.
     */
    public var callTimeout: Duration = GrpcTalosClient.DEFAULT_CALL_TIMEOUT
        set(value) {
            field = checked(value, "callTimeout")
        }

    /**
     * How long connecting to an address of an endpoint, and the TLS handshake with it, may each take before the call
     * moves on. Unless set it is a third of [callTimeout], 5 seconds at most and a millisecond at least: 5 seconds with
     * the default [callTimeout]. One that is set must be below [callTimeout], see [TalosClientConfig].
     *
     * Read inside the block it is the value set so far, else the one that follows from [callTimeout] as it is at that
     * moment; a line further down may still change it.
     *
     * @throws IllegalArgumentException for less than a millisecond or more than a day.
     */
    public var connectTimeout: Duration
        get() = connectTimeoutSet ?: (callTimeout / CONNECT_SHARE).coerceIn(SHORTEST, LONGEST_DEFAULT_CONNECT)
        set(value) {
            connectTimeoutSet = checked(value, "connectTimeout")
        }

    private var connectTimeoutSet: Duration? = null

    /**
     * How many log streams ([TalosClient.logs], [TalosClient.dmesg]) run at a time, 64 unless set; a further one waits
     * for a place. Each holds one thread while it runs. They share the connections of the other calls but not the limit
     * of concurrent reads, see [callTimeout], so streams never hold up the other calls.
     *
     * @throws IllegalArgumentException for less than 1.
     */
    public var maxLogStreams: Int = GrpcTalosClient.DEFAULT_MAX_LOG_STREAMS
        set(value) {
            require(value > 0) { "maxLogStreams must be positive" }
            field = value
        }

    /** Checks what holds between the settings, once the block has run. */
    internal fun complete(): TalosClientConfig {
        connectTimeoutSet?.let { connect ->
            require(connect < callTimeout) { "connectTimeout ($connect) must be below callTimeout ($callTimeout)" }
        }
        return this
    }

    private fun checked(value: Duration, name: String): Duration {
        // The transport counts whole milliseconds in an Int and takes 0 for "no timeout".
        require(value in SHORTEST..1.days) { "$name must be from a millisecond to a day" }
        return value
    }

    private companion object {
        val SHORTEST = 1.milliseconds
        val LONGEST_DEFAULT_CONNECT = 5.seconds

        /** Connecting and the handshake take a share each, and one is left for the answer. */
        const val CONNECT_SHARE = 3
    }
}
