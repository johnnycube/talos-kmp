package io.github.johnnycube.taloskmp.client

import okio.IOException
import kotlin.coroutines.cancellation.CancellationException

/**
 * Why a Talos API call failed. Messages come from this library or the server's status message, never from
 * credentials.
 */
public sealed class TalosException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    init {
        require(cause !is CancellationException) { "cancellation is not a Talos failure" }
    }

    /**
     * No endpoint could be reached, or TLS failed (for example an untrusted server certificate).
     *
     * One case has its own type, [TlsVersionUnsupported]; test for it before this one. When every endpoint failed,
     * this is the failure of one of them (a [TlsVersionUnsupported] if there is one, otherwise the last), and those
     * of the others are its suppressed exceptions.
     */
    @SubclassOptInRequired(TalosExceptionSubclass::class)
    public open class Unavailable(message: String, cause: Throwable? = null) : TalosException(message, cause)

    /**
     * The endpoint does not speak TLS 1.3, the only TLS version the client offers and accepts: it refused the
     * handshake with a `protocol_version` alert, or answered with an older version. Talos's apid speaks TLS 1.3, so
     * this is a server that is not apid, or something in between (a proxy or load balancer) that speaks only TLS 1.2
     * or older. A retry does not help.
     *
     * It is an [Unavailable], so a consumer that does not know this type treats it as one. Like any [Unavailable],
     * it moves the call on to the next endpoint; when every endpoint fails and one of them was this, this is the
     * failure, with those of the other endpoints as suppressed exceptions.
     */
    @OptIn(TalosExceptionSubclass::class)
    public class TlsVersionUnsupported(message: String, cause: Throwable? = null) : Unavailable(message, cause)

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

    /** The server answered with something this library cannot decode. */
    public class Protocol(message: String, cause: Throwable? = null) : TalosException(message, cause)

    /**
     * A write ([TalosClient.reboot], [TalosClient.shutdown], [TalosClient.upgrade]) may have been carried out, or
     * not: the request may have reached the node, and no answer says what became of it.
     *
     * - A timeout: [status] and [cause] are null.
     * - A call that broke after its request may have left, or that OkHttp would have sent a second time: [status]
     *   is null, [cause] the [Unavailable] a read would have reported.
     * - A status that is not a refusal given before the node acted (see "Writes" in [TalosClient]): [status] is its
     *   name, for example `UNAVAILABLE`, `DEADLINE_EXCEEDED` or `INTERNAL`, [cause] the failure a read would have
     *   reported.
     * - An answer that cannot be trusted (none, more than one message, an error in its metadata): [status] is null,
     *   [cause] the [Protocol] or [Failed].
     *
     * Neither success nor failure. The library never repeats a write; a consumer that does so blindly may reboot a
     * node twice. Look at the node first: see "Writes" in [TalosClient]. [status] comes first, as in [Failed].
     */
    public class UnknownOutcome(public val status: String?, message: String, cause: Throwable? = null) :
        TalosException(message, cause)

    /**
     * A write that was certainly not sent, because the caller's check (`SendCheck` of `talos-kmp-writes`) refused
     * it: right before an endpoint attempt was to leave, the check said no, or threw. That attempt did not leave and
     * no further endpoint was tried, so nothing of the write reached any node. Endpoints tried before the refusal
     * were unreachable, which also means they received nothing.
     *
     * The check is asked again before every endpoint attempt, and its last answer counts: a write that was allowed
     * when it began and is refused at a later endpoint is not sent. The library never retries it; the caller decides
     * whether to ask again.
     *
     * [cause] is what the check threw, if it threw; null when it answered false.
     */
    public class NotSent(message: String, cause: Throwable? = null) : TalosException(message, cause)
}

/**
 * Subclassing [TalosException.Unavailable] and [TalosException.NotFound], which are open only for this library's own
 * kinds of them: the marker is internal, so no one else can opt in.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
internal annotation class TalosExceptionSubclass

/**
 * A transport's word for a TLS handshake the server refused for its version (TLS 1.3 is the only one offered); the
 * client turns it into [TalosException.TlsVersionUnsupported]. The JVM transport throws it.
 */
internal class TlsVersionRefusedException(cause: Throwable) : okio.IOException("the server does not speak TLS 1.3", cause)

/**
 * A transport's word that a call failed before its request went out: no connection, or its TLS handshake failed.
 * Only then does a write move on to the next endpoint, see [TalosException.UnknownOutcome]. The JVM transport throws
 * it; with a transport that does not, every transport failure of a write is an unknown outcome.
 */
internal class RequestNotSentException(cause: IOException) : okio.IOException(cause.message ?: cause::class.simpleName, cause)
