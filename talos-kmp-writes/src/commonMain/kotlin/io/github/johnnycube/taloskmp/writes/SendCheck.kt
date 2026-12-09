package io.github.johnnycube.taloskmp.writes

/**
 * The caller's last word on a write, asked by the client right before each endpoint attempt of it.
 *
 * When it is asked, for every write of a [TalosWriter]:
 * - after the client has chosen the endpoint of the attempt and right before it hands the call to that endpoint's
 *   transport;
 * - before every further endpoint attempt, so also after the earlier endpoints could not be reached (a write moves
 *   on only from an endpoint that certainly received nothing), with that endpoint and the next
 *   [OutgoingWrite.attempt].
 *
 * Reads never ask it.
 *
 * [allows] gets exactly what is about to leave, see [OutgoingWrite]. False ends the call with `TalosException.NotSent`
 * (`REFUSED`): nothing of that attempt is sent, nothing of an earlier attempt had reached a node, and the client tries
 * no further endpoint. A check that throws counts as false (`CHECK_FAILED`); a cancellation it throws stays a
 * cancellation. There is no grace: a check that turns false between two endpoint attempts stops the write, also when
 * it was true for the first one.
 *
 * It runs on the write's coroutine, synchronously, so it must be quick and must not block. It is not `suspend` on
 * purpose: a check answers yes or no about the request in front of it. It cannot start a login, ask the user or fetch
 * a credential, so a write leaves with the session the client already has, or not at all.
 *
 * What is left after the check, before the request is on the wire:
 * - the transport's own queue. The JVM client of `TalosClients` runs reboot and shutdown on the OkHttp dispatcher of
 *   its other calls, which runs at most five calls per endpoint at a time: with five reads running to that endpoint,
 *   the write waits there until one of them ends, within the write's own timeout. An upgrade runs on the dispatcher
 *   of the long calls, which has no such limit. A transport built elsewhere may queue as it likes;
 * - the TCP connect and the TLS handshake of the attempt, bounded by the connect timeout.
 *
 * A check that must hold at the instant the request leaves cannot rely on being asked later than this.
 *
 * The library knows nothing of why a write is allowed: no tickets, windows or confirmations. A caller binds those
 * here, for example by comparing [OutgoingWrite.endpoint], [OutgoingWrite.action] and [OutgoingWrite.node] with what
 * the user confirmed.
 */
public fun interface SendCheck {
    /** True to let [write] leave now; false, or a throw, to stop it with nothing sent. */
    public fun allows(write: OutgoingWrite): Boolean

    /** The check for callers without a policy of their own. */
    public companion object {
        /** Allows every write: what the write calls of talos-kmp 0.2.0 did. */
        public val Always: SendCheck = SendCheck { true }
    }
}
