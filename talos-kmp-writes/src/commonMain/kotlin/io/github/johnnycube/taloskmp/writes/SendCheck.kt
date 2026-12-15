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
 * no further endpoint. A check that throws an `Exception` counts as false (`CHECK_FAILED`); a cancellation it throws
 * stays a cancellation. An `Error` it throws, such as an `AssertionError` or the `NotImplementedError` of `TODO()`, is
 * not caught: it leaves the write call unchanged, and nothing of that attempt is sent and no further endpoint tried.
 * There is no grace: a check that turns false between two endpoint attempts stops the write, also when it was true for
 * the first one.
 *
 * The contract of a check, the same in kube-kmp and talos-kmp: it may be asked more than once per attempt, and from
 * any thread, so it must be idempotent (the same answer for the same state, whatever it was asked before), free of
 * side effects (it does not count, log as an action or consume anything when asked), and thread-safe. A write is
 * sent only if every asking of its attempt said yes. (talos-kmp's own client asks once per attempt, on the write's
 * coroutine; a check must not rely on that.)
 *
 * It runs synchronously, so it must be quick and must not block. It is not `suspend` on purpose: a check answers yes
 * or no about the request in front of it. It cannot start a login, ask the user or fetch a credential, so a write
 * leaves with the session the client already has, or not at all.
 *
 * What is left after the check, before the request is on the wire, when the attempt needs a new connection:
 * - the DNS lookup of an endpoint given as a host name, bounded only by the write's own timeout (the call timeout,
 *   or the upgrade's);
 * - the TCP connect, once per address the name resolved to until one answers, and the TLS handshake, each bounded by
 *   the connect timeout.
 *
 * A new connection is needed when none to the endpoint is open, or when the open one already carries as many
 * concurrent streams as the server allows. The JVM client of `TalosClients` runs every write on a dispatcher that
 * queues no call, so a write never waits behind other calls after its check said yes.
 *
 * A check that must hold at the instant the request leaves cannot rely on being asked later than this.
 *
 * A check allows only what it names. It compares [OutgoingWrite.action] first, with the one action that was confirmed,
 * and refuses every other: a check that looks at the node alone allows a shutdown where a reboot was confirmed, and
 * would allow any write a later version adds.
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
        /** Allows every write. */
        public val Always: SendCheck = SendCheck { true }
    }
}
