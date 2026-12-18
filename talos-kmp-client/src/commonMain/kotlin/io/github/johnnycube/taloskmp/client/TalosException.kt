package io.github.johnnycube.taloskmp.client

import okio.IOException
import kotlin.coroutines.cancellation.CancellationException

/**
 * Why a Talos API call failed. Messages come from this library or the server's status message, never from
 * credentials.
 *
 * Its direct kinds are fixed: [Unavailable], [Unauthenticated], [PermissionDenied], [NotFound], [DeadlineExceeded],
 * [Failed], [Protocol], [UnknownOutcome] and [NotSent]. A `when` over them needs no `else`, and a later version adds a
 * failure only as a subtype of one of them, as [ClientClosed] is one of [Unavailable].
 */
public sealed class TalosException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    init {
        require(cause !is CancellationException) { "cancellation is not a Talos failure" }
    }

    /**
     * No endpoint could be reached, or TLS failed (for example an untrusted server certificate); or an endpoint answered
     * with the gRPC status `UNAVAILABLE`, for example because it cannot reach the node. That status is an answer like any
     * other: no other endpoint is tried then, and [cause] is null.
     *
     * Three cases have their own type, [TlsVersionUnsupported], [ServerNameMismatch] and [ClientClosed]; test for them
     * before this one. When every endpoint failed, this is the failure of one of them (the first [TlsVersionUnsupported] if there is
     * one, else the first [ServerNameMismatch], otherwise the last), and those of the others are its suppressed
     * exceptions.
     */
    @SubclassOptInRequired(TalosExceptionSubclass::class)
    public open class Unavailable(message: String, cause: Throwable? = null) : TalosException(message, cause)

    /**
     * The endpoint does not speak TLS 1.3, the only TLS version the client offers and accepts: it refused the
     * handshake with a `protocol_version` alert, or answered with an older version. Talos's apid speaks TLS 1.3, so
     * this is a server that is not apid, or something in between (a proxy or load balancer) that speaks only TLS 1.2
     * or older. A retry does not help. Nothing was sent: a version alert after the request was written is a failure
     * like any other after sending, for a write an [UnknownOutcome].
     *
     * It is an [Unavailable], so a consumer that does not know this type treats it as one. Like any [Unavailable],
     * it moves the call on to the next endpoint; when every endpoint fails and one of them was this, this is the
     * failure, with those of the other endpoints as suppressed exceptions.
     */
    @OptIn(TalosExceptionSubclass::class)
    public class TlsVersionUnsupported(
        /** The endpoint dialled, whose server or whatever stands before it is the one to look at. */
        public val endpoint: TalosEndpoint,
        message: String,
        cause: Throwable? = null,
    ) : Unavailable(message, cause)

    /**
     * The certificate of [endpoint] does not name its host, [TalosEndpoint.host]: the hostname check failed after the
     * certificate itself was found to chain to the CA. Talos puts the node's addresses and `machine.certSANs` into
     * apid's certificate, so this is an endpoint at another name or address, a load balancer, a port forward or a
     * DNS name, that `certSANs` lacks. Adding it there fixes it; a retry does not. Nothing was sent.
     *
     * It is an [Unavailable], so a consumer that does not know this type treats it as one. Like any [Unavailable], it
     * moves the call on to the next endpoint, a write too; when every endpoint fails it is the failure reported
     * unless one of them was a [TlsVersionUnsupported], with those of the other endpoints as suppressed exceptions.
     */
    @OptIn(TalosExceptionSubclass::class)
    public class ServerNameMismatch(
        /** The endpoint dialled; its [TalosEndpoint.host] is the name the certificate lacks. */
        public val endpoint: TalosEndpoint,
        /**
         * The names the certificate has, its DNS names and IP addresses in its order, at most 16, IP addresses as
         * RFC 5952 text; empty when it has none. Not secret, but text of the server's certificate: show it as
         * untrusted text.
         */
        public val certificateNames: List<String>,
        message: String,
        cause: Throwable? = null,
    ) : Unavailable(message, cause)

    /**
     * The client was closed ([TalosClient.close]): the call was refused before it sent anything, or the close cut it
     * short. Not a failure of the node or the network, so there is nothing to tell the user and nothing to retry.
     *
     * - A read or a log stream that the close kept from its answer ends with it, whatever broke first. An answer that
     *   had arrived is still the answer, also when it is a refusal.
     * - A write that was refused, or stopped between two endpoint attempts, ends with it: nothing reached a node. A
     *   write that was under way ends with [UnknownOutcome], and this is its cause.
     *
     * The failures of the endpoints tried before are its suppressed exceptions. It is an [Unavailable], so a consumer
     * that does not know this type treats it as one.
     */
    @OptIn(TalosExceptionSubclass::class)
    public class ClientClosed(message: String, cause: Throwable? = null) : Unavailable(message, cause)

    /** The server did not accept the client certificate. */
    public class Unauthenticated(message: String) : TalosException(message)

    /** The client certificate's role does not allow the call, for example a write with `os:reader`. */
    public class PermissionDenied(message: String) : TalosException(message)

    /**
     * The resource or node does not exist.
     *
     * One case has its own type, [UnknownResourceType]; test for it before this one.
     */
    @SubclassOptInRequired(TalosExceptionSubclass::class)
    public open class NotFound(message: String) : TalosException(message)

    /**
     * The node does not know the resource type [type] ([TalosClient.resource], [TalosClient.resources], and the
     * calls of a typed resource): a type of another Talos version, or one misspelt. The type is the full one,
     * `Disks.block.talos.dev`; an alias such as `disks` is unknown too.
     *
     * It is a [NotFound], so a consumer that does not know this type treats it as one.
     */
    @OptIn(TalosExceptionSubclass::class)
    public class UnknownResourceType(public val type: String, message: String) : NotFound(message)

    /** The call took longer than its deadline. */
    public class DeadlineExceeded(message: String) : TalosException(message)

    /** Any other gRPC status. [status] is the gRPC status name, for example `INTERNAL`. */
    public class Failed(public val status: String, message: String) : TalosException(message)

    /**
     * The server answered with something this library cannot read or does not take: bytes it cannot decode, a value out of
     * its range, a compressed answer, a message or a list of more than 32 MiB. No other endpoint is asked.
     */
    public class Protocol(message: String, cause: Throwable? = null) : TalosException(message, cause)

    /**
     * A write of the client's writer ([TalosClient.writer]: reboot, shutdown) may have been carried out, or
     * not: the request may have reached the node, and no answer says what became of it.
     *
     * - A timeout: [status] and [cause] are null.
     * - A client closed while the write was under way: [status] is null, [cause] a [ClientClosed]. It may come although
     *   the request had not left yet: the client cannot always tell, and does not guess.
     * - A call that broke after its request may have left, or that the transport would have sent a second time:
     *   [status] is null, [cause] the [Unavailable] a read would have reported.
     * - A status that is not a refusal given before the node acted (see "Writes" in `TalosWriter`): [status] is its
     *   name, for example `UNAVAILABLE`, `DEADLINE_EXCEEDED` or `INTERNAL`, [cause] the failure a read would have
     *   reported.
     * - An answer that cannot be read or trusted (none, more than one message, an error in its metadata): [status] is null,
     *   [cause] the [Protocol] or [Failed].
     *
     * Neither success nor failure. The library never repeats a write; a consumer that does so blindly may reboot a
     * node twice. Look at the node first: see "Writes" in `TalosWriter`. [status] comes first, as in [Failed].
     */
    public class UnknownOutcome(public val status: String?, message: String, cause: Throwable? = null) :
        TalosException(message, cause)

    /**
     * A write was not sent: the caller's last-moment check (`SendCheck` of talos-kmp-writes) refused an endpoint
     * attempt, or threw, right before it would have left. Nothing of that attempt left the device, and no earlier
     * attempt of the same call had reached a node either, since a write moves on to another endpoint only after one
     * that certainly received nothing. So the call as a whole changed nothing, and the outcome is certain: no look at
     * the node is needed to learn it.
     *
     * Strict and final: the check is asked before every endpoint attempt, also after the earlier endpoints could not
     * be reached, and a refusal at any of those moments ends the call here. The client never sends that attempt
     * anyway and tries no further endpoint. Whether to ask the user again is the caller's decision, with a new check.
     *
     * The failures of the endpoints tried before the refusal, each a [Unavailable], are its suppressed exceptions.
     *
     * A check that throws an [Error] (an `AssertionError`, a `TODO()`) gives no [NotSent]: the error leaves the call
     * unchanged, and as with a refusal nothing of that attempt is sent and no further endpoint is tried.
     *
     * The message names the reason and the attempt, never the request.
     */
    public class NotSent(
        /** Why the attempt was not sent. */
        public val reason: NotSentReason,
        /**
         * The endpoint attempt that was stopped, from 1. Above 1 the endpoints before it could not be reached, and the
         * check refused after those attempts.
         */
        public val attempt: Int,
        /** What the check threw, for [NotSentReason.CHECK_FAILED]. Never a [CancellationException]. */
        cause: Throwable? = null,
    ) : TalosException("Not sent (${reason.name.lowercase()}, attempt $attempt)", cause) {
        init {
            require(attempt >= 1) { "attempt counts from 1" }
        }
    }
}

/** Why a write was not sent, see [TalosException.NotSent]. A minor release may add a constant: give a `when` an `else`. */
public enum class NotSentReason {
    /** The check answered false. */
    REFUSED,

    /**
     * The check threw an `Exception`. A check that fails counts as a refusal: the write is not sent. An `Error` is
     * not caught; see [TalosException.NotSent].
     */
    CHECK_FAILED,
}

/**
 * Subclassing [TalosException.Unavailable] and [TalosException.NotFound], which are open only for this library's own
 * kinds of them: the marker is internal, so no one else can opt in.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
internal annotation class TalosExceptionSubclass

/**
 * A guarded transport's refusal of a request for [path] (see `TalosTransport.guarded`): a method not on the client's
 * read allow-list, or a write method without the write gate. Thrown before anything of the request leaves.
 */
internal class PathRefusedException(val path: String) : okio.IOException("the transport does not send $path for this call")

/**
 * A transport's word for a TLS handshake the server refused for its version (TLS 1.3 is the only one offered); the
 * client turns it into [TalosException.TlsVersionUnsupported]. Nothing was sent: the JVM transport throws it only for
 * a call that failed before its request was written.
 */
internal class TlsVersionRefusedException(cause: Throwable) : okio.IOException("the server does not speak TLS 1.3", cause)

/**
 * A transport's word for a server whose certificate, trusted otherwise, does not name the host dialled; the client
 * turns it into [TalosException.ServerNameMismatch]. Nothing was sent. The JVM transport throws it.
 */
internal class ServerNameRefusedException(val certificateNames: List<String>, cause: Throwable) :
    okio.IOException("the certificate does not name the host dialled", cause)

/**
 * A transport's word for an answer the client does not take: one it cannot decode, a compressed one, or one with a message
 * that is too large. The endpoint answered, so the client reports [TalosException.Protocol] and asks no other one; the outcome
 * of a write is unknown. The message never quotes the answer.
 */
internal class AnswerRefusedException(message: String, cause: Throwable? = null) : okio.IOException(message, cause)

/**
 * A transport's word that a call failed before its request went out: no connection, or its TLS handshake failed.
 * Only then does a write move on to the next endpoint, see [TalosException.UnknownOutcome]. The JVM transport throws
 * it; with a transport that does not, every transport failure of a write is an unknown outcome.
 */
internal class RequestNotSentException(cause: IOException) : okio.IOException(cause.message ?: cause::class.simpleName, cause)
