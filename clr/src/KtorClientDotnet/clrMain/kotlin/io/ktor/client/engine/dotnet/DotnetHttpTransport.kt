/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */
package io.ktor.client.engine.dotnet

import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.io.IOException
import System.Net.Http.ByteArrayContent
import System.Net.Http.HttpClient
import System.Net.Http.HttpCompletionOption
import System.Net.Http.HttpContent
import System.Net.Http.HttpMethod
import System.Net.Http.HttpRequestMessage
import System.Net.Http.SocketsHttpHandler
import System.Threading.CancellationTokenSource
import System.TimeSpan

/** Settings of [DotnetHttpTransport]; the engine config maps ktor's HttpTimeout onto these. */
public class DotnetHttpConfig {
    /** Time to establish a connection (SocketsHttpHandler.ConnectTimeout); null = .NET default. */
    public var connectTimeoutMillis: Long? = null

    /** Time for the whole exchange, including reading the response body; null = no limit. */
    public var requestTimeoutMillis: Long? = null

    public var followRedirects: Boolean = true

    /** Size of the chunks the response body is copied in. */
    public var bufferSize: Int = 8192
}

/** Request body as the transport sees it. */
public sealed class DotnetRequestBody {
    public object Empty : DotnetRequestBody()
    public class Bytes(public val bytes: ByteArray) : DotnetRequestBody()
    public class Channel(public val channel: ByteReadChannel) : DotnetRequestBody()
}

public class DotnetHttpRequest(
    public val method: String,
    public val url: String,
    public val headers: List<Pair<String, String>>,
    public val body: DotnetRequestBody = DotnetRequestBody.Empty,
)

public class DotnetHttpResponse(
    public val status: Int,
    public val reasonPhrase: String,
    /** "1.0", "1.1", "2.0" or "3.0" (System.Version.ToString()). */
    public val version: String,
    /** Response and content headers, one entry per value. */
    public val headers: List<Pair<String, String>>,
    /** Streams the body: bytes become readable as HttpClient receives them. */
    public val body: ByteReadChannel,
)

/** Thrown when [DotnetHttpConfig.requestTimeoutMillis] elapses. */
public class DotnetHttpTimeoutException(message: String, cause: Throwable?) : IOException(message, cause)

/**
 * HTTP over System.Net.Http.HttpClient for coroutines: the response is returned once its headers
 * arrive and the body streams through a [ByteReadChannel]. Cancelling the calling coroutine (or the
 * body reader) cancels the .NET request through a CancellationToken.
 */
public class DotnetHttpTransport(public val config: DotnetHttpConfig = DotnetHttpConfig()) : AutoCloseable {
    private val handler: SocketsHttpHandler = SocketsHttpHandler().also { handler ->
        handler.AllowAutoRedirect = config.followRedirects
        config.connectTimeoutMillis?.let { handler.ConnectTimeout = TimeSpan.FromMilliseconds(it.toDouble()) }
    }

    // Timeouts are enforced per request through the CancellationToken, not HttpClient.Timeout.
    private val client: HttpClient = HttpClient(handler).also {
        it.Timeout = System.Threading.Timeout.InfiniteTimeSpan
    }

    /** Sends [request]; the body is read in [scope], which bounds the body's lifetime. */
    public suspend fun execute(request: DotnetHttpRequest, scope: CoroutineScope): DotnetHttpResponse {
        val cts = CancellationTokenSource()
        val timeout = config.requestTimeoutMillis
        if (timeout != null) cts.CancelAfter(TimeSpan.FromMilliseconds(timeout.toDouble()))
        val callerJob = currentCoroutineContext()[Job]
        val callerHandle = callerJob?.invokeOnCompletion { cause -> if (cause != null) cts.Cancel() }

        fun timedOut(): Boolean = timeout != null && cts.IsCancellationRequested && callerJob?.isCancelled != true

        val message = HttpRequestMessage(HttpMethod(request.method), request.url)
        val content: HttpContent? = when (val body = request.body) {
            is DotnetRequestBody.Empty -> null
            is DotnetRequestBody.Bytes -> ByteArrayContent(body.bytes.asUByteArray())
            // TODO: stream request bodies (needs a Kotlin System.IO.Stream subclass); buffered for now.
            is DotnetRequestBody.Channel -> ByteArrayContent(body.channel.toByteArray().asUByteArray())
        }
        if (content != null) message.Content = content
        for ((name, value) in request.headers) {
            if (!message.Headers.TryAddWithoutValidation(name, value)) {
                content?.Headers?.TryAddWithoutValidation(name, value)
            }
        }

        val response = try {
            client.SendAsync(message, HttpCompletionOption.ResponseHeadersRead, cts.Token).await()
        } catch (cause: Throwable) {
            callerHandle?.dispose()
            message.Dispose()
            cts.Dispose()
            throw mapFailure(cause, timedOut(), request)
        }

        val headers = ArrayList<Pair<String, String>>()
        collectHeaders(response.Headers, headers)
        collectHeaders(response.Content.Headers, headers)
        val status = System.Convert.ToInt32(response.StatusCode as Any)
        val reason = response.ReasonPhrase ?: ""
        val version = response.Version.ToString()

        val stream = try {
            response.Content.ReadAsStreamAsync(cts.Token).await()
        } catch (cause: Throwable) {
            callerHandle?.dispose()
            response.Dispose()
            cts.Dispose()
            throw mapFailure(cause, timedOut(), request)
        }

        val bufferSize = config.bufferSize
        val body = scope.writer(Dispatchers.Default) {
            val readerHandle = coroutineContext[Job]?.invokeOnCompletion { cause -> if (cause != null) cts.Cancel() }
            val buffer = ByteArray(bufferSize)
            val clrBuffer = buffer.asUByteArray()
            try {
                while (true) {
                    val read = try {
                        stream.ReadAsync(clrBuffer, 0, bufferSize, cts.Token).await()
                    } catch (cause: Throwable) {
                        throw mapFailure(cause, timedOut(), request)
                    }
                    if (read <= 0) break
                    channel.writeFully(buffer, 0, read)
                    channel.flush()
                }
            } finally {
                readerHandle?.dispose()
                callerHandle?.dispose()
                stream.Dispose()
                response.Dispose()
                message.Dispose()
                cts.Dispose()
            }
        }.channel

        return DotnetHttpResponse(status, reason, version, headers, body)
    }

    override fun close() {
        client.Dispose()
    }

    private fun mapFailure(cause: Throwable, timedOut: Boolean, request: DotnetHttpRequest): Throwable = when {
        // Checked first: on the CLR, CancellationException may be the OperationCanceledException .NET throws.
        timedOut -> DotnetHttpTimeoutException(
            "Request timeout has expired [url=${request.url}, request_timeout=${config.requestTimeoutMillis} ms]",
            cause,
        )
        cause is CancellationException -> cause
        cause is System.OperationCanceledException -> CancellationException("HTTP request was cancelled", cause)
        cause is IOException -> cause
        else -> IOException("HTTP request to ${request.url} failed: ${cause.message}", cause)
    }
}

private fun collectHeaders(source: System.Net.Http.Headers.HttpHeaders, into: MutableList<Pair<String, String>>) {
    val entries = source.GetEnumerator()
    while (entries.MoveNext()) {
        val entry = entries.Current
        val values = entry.Value.GetEnumerator()
        while (values.MoveNext()) into.add(entry.Key to values.Current)
    }
}
