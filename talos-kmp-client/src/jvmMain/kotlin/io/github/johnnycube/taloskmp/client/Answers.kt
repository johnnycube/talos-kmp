package io.github.johnnycube.taloskmp.client

import com.squareup.wire.FieldEncoding
import com.squareup.wire.GrpcCall
import com.squareup.wire.GrpcClient
import com.squareup.wire.GrpcMethod
import com.squareup.wire.ProtoAdapter
import com.squareup.wire.ProtoReader
import com.squareup.wire.ProtoWriter
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.IOException
import okio.Source
import okio.Timeout
import okio.buffer
import java.net.ProtocolException

/*
 * What the client takes as an answer, in two layers around Wire. Whatever either refuses is an AnswerRefusedException,
 * which GrpcTalosClient reports as TalosException.Protocol (a write as an unknown outcome): the endpoint did answer, so no
 * other one is asked. AnswersTest holds both.
 *
 * - CheckedAnswers, an interceptor, looks at the frames before Wire reads them: Wire takes a message of any size, whole, and
 *   unpacks a compressed one without a limit, on a thread of OkHttp, where running out of memory ends an Android app.
 * - CheckedGrpcClient makes every failure to decode an IOException: in a call for one message Wire catches nothing else, so
 *   any other is thrown on that thread too, and the call learns nothing of it.
 */

/**
 * The largest message the client reads, 32 MiB: Talos's own limit (`constants.GRPCMaxMessageSize` of 1.12 to 1.14 and
 * v1.15.0-rc.0), which `talosctl` has for what it receives and apid for what it passes on from a node.
 */
internal const val MAX_MESSAGE_BYTES: Long = 32L * 1024 * 1024

/**
 * Asks for no compressed answer, in gRPC's way or in HTTP's, and refuses one that comes all the same, and a message that
 * announces more than [MAX_MESSAGE_BYTES]. An application interceptor: OkHttp unpacks HTTP's gzip below it, and only when it
 * asked for it itself, which it does for a request that says nothing about it.
 *
 * Nothing is lost with the compression: gRPC's server in Go answers compressed only when the request was, or when the
 * server sets it, and Talos v1.14.7 does not.
 */
internal object CheckedAnswers : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request().newBuilder().removeHeader("grpc-accept-encoding").header("Accept-Encoding", "identity").build()
        val response = chain.proceed(request)
        val body = response.body
        return response.newBuilder()
            .body(CheckedFrames(body.source()).buffer().asResponseBody(body.contentType(), body.contentLength()))
            .build()
    }
}

/**
 * The body of a gRPC answer as it is, with the header of each message looked at before anything of the message is passed on:
 * one byte that says whether it is compressed, and its length in four.
 */
private class CheckedFrames(private val body: BufferedSource) : Source {
    /** What is left of the message whose header was checked last, its header included. */
    private var left = 0L

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (left == 0L) {
            // A body that ends within a header goes on as it is: Wire sees the end.
            if (!body.request(HEADER_BYTES)) return body.read(sink, byteCount)
            if (body.buffer[0] != 0.toByte()) throw AnswerRefusedException("the answer is compressed, which nobody asked for")
            val length = (1L..4L).fold(0L) { sum, index -> (sum shl 8) or (body.buffer[index].toLong() and 0xff) }
            if (length > MAX_MESSAGE_BYTES) {
                throw AnswerRefusedException("a message of $length bytes is more than the $MAX_MESSAGE_BYTES a message may have")
            }
            left = HEADER_BYTES + length
        }
        val read = body.read(sink, minOf(byteCount, left))
        if (read > 0) left -= read
        return read
    }

    override fun timeout(): Timeout = body.timeout()

    override fun close() = body.close()

    private companion object {
        const val HEADER_BYTES = 5L
    }
}

/** [client] with the answers of every method decoded by a [CheckedAdapter]. */
internal class CheckedGrpcClient(private val client: GrpcClient) : GrpcClient() {
    private fun <S : Any, R : Any> checked(method: GrpcMethod<S, R>) =
        GrpcMethod(method.path, method.requestAdapter, CheckedAdapter(method.responseAdapter))

    override fun <S : Any, R : Any> newCall(method: GrpcMethod<S, R>): GrpcCall<S, R> = CheckedCall(client.newCall(checked(method)))

    override fun <S : Any, R : Any> newStreamingCall(method: GrpcMethod<S, R>) = client.newStreamingCall(checked(method))

    override fun <S : Any, R : Any> newClientStreamingCall(method: GrpcMethod<S, R>) = client.newClientStreamingCall(checked(method))

    override fun <S : Any, R : Any> newServerStreamingCall(method: GrpcMethod<S, R>) = client.newServerStreamingCall(checked(method))
}

/**
 * A call for one message. Wire says with a [ProtocolException] that the answer has none, or more than one. OkHttp throws one too,
 * for a proxy that answers CONNECT with something else than HTTP: nothing was sent then, and the endpoint answered nothing.
 */
private class CheckedCall<S : Any, R : Any>(private val call: GrpcCall<S, R>) : GrpcCall<S, R> by call {
    override suspend fun execute(request: S): R = try {
        call.execute(request)
    } catch (e: IOException) {
        val causes = generateSequence<Throwable>(e) { it.cause }.take(MAX_CAUSES).toList()
        if (causes.none { it is ProtocolException } || causes.any { it is RequestNotSentException }) throw e
        throw AnswerRefusedException("the answer is not one message", e)
    }
}

/**
 * [adapter] with every `Exception` from decoding as an [AnswerRefusedException]: Wire's for bytes that are no protobuf, and
 * what a generated type throws for a value out of its range, as a time is. The whole message has arrived by then, so a
 * connection that broke is never among them.
 */
private class CheckedAdapter<T : Any>(private val adapter: ProtoAdapter<T>) :
    ProtoAdapter<T>(FieldEncoding.LENGTH_DELIMITED, adapter.type, adapter.typeUrl, adapter.syntax, adapter.identity, adapter.sourceFile) {
    override fun decode(reader: ProtoReader): T = try {
        adapter.decode(reader)
    } catch (e: Exception) {
        throw AnswerRefusedException("the answer cannot be decoded: ${e::class.simpleName}", e)
    }

    override fun encode(writer: ProtoWriter, value: T) = adapter.encode(writer, value)

    override fun encodedSize(value: T): Int = adapter.encodedSize(value)

    override fun redact(value: T): T = adapter.redact(value)
}
