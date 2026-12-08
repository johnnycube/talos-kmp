package io.github.johnnycube.taloskmp.client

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
