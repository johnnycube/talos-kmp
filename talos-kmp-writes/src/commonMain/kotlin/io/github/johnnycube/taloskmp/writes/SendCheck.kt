package io.github.johnnycube.taloskmp.writes

/**
 * The caller's last word on a write, asked by the writer right before each endpoint attempt leaves: after the
 * endpoint is chosen and every wait of the library is over, immediately before the call starts on that endpoint.
 * A write that moves on to the next endpoint (only after one that certainly received nothing) asks again, with that
 * endpoint and the next [OutgoingWrite.attempt].
 *
 * - `true` lets this attempt leave.
 * - `false` ends the write with `TalosException.NotSent`: this attempt did not leave, and no later endpoint is tried.
 *   Nothing of the write reached any node. The check is strict: a check that was true for an earlier attempt and is
 *   false now, for example because what allowed the write lapsed while an endpoint could not be reached, still ends
 *   the write as not sent.
 * - A check that throws counts as `false`; the exception becomes the cause of the `NotSent`. A
 *   `CancellationException` is rethrown as it is.
 *
 * It is called on the write's coroutine and must not block: compare and decide, do not wait. What it gets is a
 * description of what is about to leave; the check cannot change it.
 *
 * The library knows nothing of why a write is allowed: no tickets, windows or confirmations. A caller binds those
 * here, for example by comparing [OutgoingWrite.endpoint], [OutgoingWrite.action] and [OutgoingWrite.node] with what
 * the user confirmed.
 */
public fun interface SendCheck {
    /** Whether [write], the attempt about to leave, may leave. */
    public fun allows(write: OutgoingWrite): Boolean

    public companion object {
        /** Allows every attempt: the writes behave as if there were no check. */
        public val Always: SendCheck = SendCheck { true }
    }
}
