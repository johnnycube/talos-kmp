package io.github.johnnycube.taloskmp.client

/**
 * The path guard of a `TalosClients` transport refused a request of the client: a fault of the library; nothing was
 * sent; not retried.
 *
 * The transports of `TalosClients` let out only the read methods of the client, and the three writes only with the
 * write gate that the writer alone attaches. A call whose request the guard refuses ends with this exception: the
 * request never left the device, no further endpoint is tried, and the cause is a bug in talos-kmp, never the
 * network, the node or the caller's check. Nothing tries it again.
 *
 * Not a [TalosException], on purpose: a `catch (e: TalosException)` around a call must not take a bug of the library
 * for an answer of a node. An [IllegalStateException], as the refusal was before it had a type of its own, so a catch
 * of that still catches it. Show it as an internal error and report it; do not retry the call. kube-kmp has the same
 * type for its fence, `KubeFenceRefusedException`.
 *
 * A closed client is not this: it is [TalosException.Unavailable] before an endpoint attempt (nothing was sent), and
 * for a write under way [TalosException.UnknownOutcome].
 *
 * The message names the refused method path, never metadata or a message body.
 */
public class TalosFenceRefusedException(
    /** The method path the guard refused, as the request had it, for example `/machine.MachineService/Reset`. */
    public val path: String,
    cause: Throwable? = null,
) : IllegalStateException(
    "the transport refused $path, which this call may not send; nothing was sent. This is a fault of talos-kmp",
    cause,
)
