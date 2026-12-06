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

    /** No endpoint could be reached, or TLS failed (for example an untrusted server certificate). */
    public class Unavailable(message: String, cause: Throwable? = null) : TalosException(message, cause)

    /** The server did not accept the client certificate. */
    public class Unauthenticated(message: String) : TalosException(message)

    /** The client certificate's role does not allow the call, for example a write with `os:reader`. */
    public class PermissionDenied(message: String) : TalosException(message)

    /** The resource or node does not exist. */
    public class NotFound(message: String) : TalosException(message)

    /** The call took longer than its deadline. */
    public class DeadlineExceeded(message: String) : TalosException(message)

    /** Any other gRPC status. [status] is the gRPC status name, for example `INTERNAL`. */
    public class Failed(public val status: String, message: String) : TalosException(message)

    /** The server answered with something this library cannot decode. */
    public class Protocol(message: String, cause: Throwable? = null) : TalosException(message, cause)
}
