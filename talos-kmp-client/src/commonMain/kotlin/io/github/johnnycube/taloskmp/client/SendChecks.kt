package io.github.johnnycube.taloskmp.client

import io.github.johnnycube.taloskmp.writes.OutgoingWrite
import io.github.johnnycube.taloskmp.writes.SendCheck
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration

// What every writer does around its check, the client's and a test's fake alike, so that the two cannot differ.

/**
 * Asks the check about [outgoing]. A refusal, or a check that throws an [Exception], becomes
 * [TalosException.NotSent], with the failures of the endpoints tried before as its suppressed exceptions. A
 * cancellation stays a cancellation, and an [Error] (an `AssertionError`, a `TODO()`) is not caught at all: it
 * leaves the write unchanged, with nothing sent and no further endpoint tried.
 */
internal fun SendCheck.ask(outgoing: OutgoingWrite, unreachable: List<TalosException.Unavailable>) {
    val allowed = try {
        allows(outgoing)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw TalosException.NotSent(NotSentReason.CHECK_FAILED, outgoing.attempt, e).suppressing(unreachable)
    }
    if (!allowed) throw TalosException.NotSent(NotSentReason.REFUSED, outgoing.attempt).suppressing(unreachable)
}

/** The failure of a call whose client is closed, after the [unreachable] endpoints tried before. */
internal fun clientClosed(
    unreachable: List<TalosException.Unavailable> = emptyList(),
    cause: Throwable? = null,
): TalosException.ClientClosed =
    TalosException.ClientClosed("the client was closed", cause).suppressing(unreachable)

private fun <T : Throwable> T.suppressing(unreachable: List<TalosException.Unavailable>): T =
    apply { unreachable.forEach(::addSuppressed) }

/**
 * The `node` metadata of a call to [node]: printable ASCII without a comma, a name or an address, never a list.
 * Anything else could not even be sent as gRPC metadata, and a write would fail after it had been counted as sent.
 */
internal fun nodeMetadata(node: String): Map<String, String> {
    require(node.isNotEmpty() && node.all { it in '!'..'~' && it != ',' }) { "invalid node name" }
    // apid proxies the call to this one node. "nodes" (plural) would fan out and aggregate.
    return mapOf("node" to node)
}

/** The arguments of an upgrade the node does not get to see when they are wrong. */
internal fun requireUpgrade(image: String, timeout: Duration) {
    require(image.isNotBlank()) { "the image must not be blank" }
    require(timeout.isPositive()) { "the timeout must be positive" }
}
