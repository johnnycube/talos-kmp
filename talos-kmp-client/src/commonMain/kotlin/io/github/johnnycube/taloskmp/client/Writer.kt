package io.github.johnnycube.taloskmp.client

import io.github.johnnycube.taloskmp.writes.SendCheck
import io.github.johnnycube.taloskmp.writes.TalosWriteApi
import io.github.johnnycube.taloskmp.writes.TalosWriter

/**
 * The writes of this client: reboot, shutdown and upgrade, each of which asks [check] right before every endpoint
 * attempt leaves (see `SendCheck` and `TalosWriter` in talos-kmp-writes). Needs talos-kmp-writes on the caller's
 * compile classpath and an opt-in to [TalosWriteApi].
 *
 * One session, no second authentication. The writer is this client, not a new connection:
 * - it sends over this client's own transports and connections, to this client's endpoints, in its order;
 * - it presents this client's mutual-TLS identity and trusts only this client's CA;
 * - it takes nothing but [check]: no endpoint, credential, TLS setting or other parameter, and it needs no further
 *   authentication step. Whatever session the client has for reads, the writes use, and nothing else;
 * - it has no lifecycle of its own: once this client is closed, every write fails with
 *   [TalosException.Unavailable] before [check] is asked, with nothing sent; a write the close cuts short after its
 *   request left fails with [TalosException.UnknownOutcome]. Asking for a writer costs nothing, any number of times;
 * - its attempts describe this client's TLS trust to [check] (`OutgoingWrite.trust`); a [TalosFenceRefusedException]
 *   from a write is a fault of the library, with nothing sent.
 *
 * Without [check], every attempt is allowed ([SendCheck.Always]), as the writes of talos-kmp 0.2.0 were.
 *
 * @throws IllegalArgumentException for a client that is neither a [GrpcTalosClient] (every client of `TalosClients`
 *   is one) nor a [TalosWriterProvider]: such a client cannot write.
 */
@TalosWriteApi
public fun TalosClient.writer(check: SendCheck = SendCheck.Always): TalosWriter = when (this) {
    is GrpcTalosClient -> newWriter(check)
    is TalosWriterProvider -> writer(check)
    else -> throw IllegalArgumentException("${this::class.simpleName} cannot write: it is no TalosWriterProvider")
}

/**
 * A [TalosClient] of its own, a fake for tests for example, that writes: [TalosClient.writer] hands out what [writer]
 * returns. The same rule holds as for the library's own client: the writer is a view of this client's session, with
 * no endpoint, credential or authentication of its own, and it asks the check before every attempt.
 */
@TalosWriteApi
public interface TalosWriterProvider {
    /** This client's writer, which asks [check] before every attempt of a write. */
    public fun writer(check: SendCheck): TalosWriter
}
