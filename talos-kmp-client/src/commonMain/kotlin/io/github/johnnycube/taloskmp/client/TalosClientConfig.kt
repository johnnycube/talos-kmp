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
 * Keep [connectTimeout] well under half of [callTimeout]. Connecting and the TLS handshake may take it each, once more for
 * every further address of a host name. When they use up [callTimeout], the call ends there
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
     * An upgrade has a timeout of its own. A followed log stream has none; one that is not followed may pause for this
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
     * moves on, 5 seconds unless set. Lower it together with [callTimeout], see [TalosClientConfig].
     *
     * @throws IllegalArgumentException for less than a millisecond or more than a day.
     */
    public var connectTimeout: Duration = 5.seconds
        set(value) {
            field = checked(value, "connectTimeout")
        }

    /**
     * How many log streams ([TalosClient.logs], [TalosClient.dmesg]) run at a time, 64 unless set; a further one waits
     * for a place. Each holds one thread while it runs. They share the connections of the other calls but not the limit
     * of five concurrent calls per endpoint, so streams never hold up the other calls.
     *
     * @throws IllegalArgumentException for less than 1.
     */
    public var maxLogStreams: Int = GrpcTalosClient.DEFAULT_MAX_LOG_STREAMS
        set(value) {
            require(value > 0) { "maxLogStreams must be positive" }
            field = value
        }

    private fun checked(value: Duration, name: String): Duration {
        // The transport counts whole milliseconds in an Int and takes 0 for "no timeout".
        require(value in 1.milliseconds..1.days) { "$name must be from a millisecond to a day" }
        return value
    }
}
