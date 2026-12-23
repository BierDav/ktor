/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */
package io.ktor.client.engine.dotnet

import io.ktor.client.call.*
import io.ktor.client.engine.*
import io.ktor.client.network.sockets.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.sse.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.util.date.*
import io.ktor.utils.io.*
import io.ktor.utils.io.locks.*
import kotlinx.coroutines.*
import kotlinx.io.IOException
import kotlin.coroutines.CoroutineContext
import System.Net.Http.ByteArrayContent
import System.Net.Http.HttpClient
import System.Net.Http.HttpCompletionOption
import System.Net.Http.HttpContent
import System.Net.Http.HttpMethod
import System.Net.Http.HttpRequestMessage
import System.Net.Http.HttpResponseMessage
import System.Net.Http.SocketsHttpHandler
import System.Threading.CancellationTokenSource
import System.TimeSpan

/** `HttpClient(Dotnet) { ... }`: ktor client over System.Net.Http.HttpClient. Also what `HttpClient { }` uses. */
public data object Dotnet : HttpClientEngineFactory<DotnetEngineConfig> {
    override fun create(block: DotnetEngineConfig.() -> Unit): HttpClientEngine =
        DotnetEngine(DotnetEngineConfig().apply(block))
}

public class DotnetEngineConfig : HttpClientEngineConfig() {
    /** Size of the chunks the response body is copied in. */
    public var bufferSize: Int = 8192

    internal var handlerConfig: SocketsHttpHandler.() -> Unit = {}

    /** Configures every System.Net.Http.SocketsHttpHandler the engine creates, for example its TLS options. */
    public fun configureHandler(block: SocketsHttpHandler.() -> Unit) {
        val previous = handlerConfig
        handlerConfig = {
            previous()
            block()
        }
    }
}

/**
 * Redirects, cookies and the request timeout belong to ktor's plugins, so the handler does none of them. The
 * connect and socket timeouts of [HttpTimeout] are applied here. Request bodies are buffered before they are sent.
 */
@OptIn(InternalAPI::class)
internal class DotnetEngine(override val config: DotnetEngineConfig) : HttpClientEngineBase("ktor-dotnet") {
    override val supportedCapabilities: Set<HttpClientEngineCapability<*>> =
        setOf(HttpTimeoutCapability, WebSocketCapability, SSECapability)

    // SocketsHttpHandler.ConnectTimeout is per handler, so there is one client (connection pool) per connect timeout.
    private val lock = SynchronizedObject()
    private val clients = HashMap<Long?, HttpClient>()

    init {
        coroutineContext.job.invokeOnCompletion {
            val created = synchronized(lock) { clients.values.toList().also { clients.clear() } }
            for (client in created) client.Dispose()
        }
    }

    private fun clientFor(connectTimeout: Long?): HttpClient = synchronized(lock) {
        clients.getOrPut(connectTimeout) {
            val handler = SocketsHttpHandler()
            handler.AllowAutoRedirect = false
            handler.UseCookies = false
            if (connectTimeout != null) handler.ConnectTimeout = TimeSpan.FromMilliseconds(connectTimeout.toDouble())
            config.proxy?.let { handler.Proxy = System.Net.WebProxy(it.url.toUri()) }
            config.handlerConfig(handler)
            // The timeouts go through CancellationTokens instead of HttpClient.Timeout.
            HttpClient(handler).also { it.Timeout = System.Threading.Timeout.InfiniteTimeSpan }
        }
    }

    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val callContext = callContext()
        if (data.isUpgradeRequest()) return connectWebSocket(data, callContext)

        val requestTime = GMTDate()
        val timeouts = data.getCapabilityOrNull(HttpTimeoutCapability)
        val message = HttpRequestMessage(HttpMethod(data.method.value), data.url.toUri())
        val content = data.body.toByteArrayOrNull(callContext)?.let { ByteArrayContent(it.asUByteArray()) }
        if (content != null) message.Content = content
        mergeHeaders(data.headers, data.body) { name, value -> message.addHeader(content, name, value) }

        val call = CancellableCall(callContext, timeouts?.socketTimeoutMillis.finiteOrNull())
        val response = try {
            clientFor(timeouts?.connectTimeoutMillis.finiteOrNull()).let { client ->
                call.run { client.SendAsync(message, HttpCompletionOption.ResponseHeadersRead, it).await() }
            }
        } catch (cause: Throwable) {
            val failure = call.failure(cause, data)
            message.Dispose()
            call.close()
            throw failure
        }

        val body = CoroutineScope(callContext).writer(Dispatchers.Default) {
            val buffer = ByteArray(config.bufferSize)
            val clrBuffer = buffer.asUByteArray()
            try {
                val stream = call.run { response.Content.ReadAsStreamAsync(it).await() }
                while (true) {
                    val read = call.run { stream.ReadAsync(clrBuffer, 0, clrBuffer.size, it).await() }
                    if (read <= 0) break
                    channel.writeFully(buffer, 0, read)
                    channel.flush()
                }
            } catch (cause: Throwable) {
                throw call.failure(cause, data)
            } finally {
                response.Dispose()
                message.Dispose()
                call.close()
            }
        }.also { writer ->
            // Cancelling the body's reader has to interrupt a pending read as well.
            writer.job.invokeOnCancelling { call.cancel() }
        }.channel

        val responseHeaders = response.toHeaders()
        return HttpResponseData(
            statusCode = HttpStatusCode(System.Convert.ToInt32(response.StatusCode as Any), response.ReasonPhrase ?: ""),
            requestTime = requestTime,
            headers = responseHeaders,
            version = when (response.Version.ToString()) {
                "1.0" -> HttpProtocolVersion.HTTP_1_0
                "2.0" -> HttpProtocolVersion.HTTP_2_0
                "3.0" -> HttpProtocolVersion.QUIC
                else -> HttpProtocolVersion.HTTP_1_1
            },
            body = data.attributes.getOrNull(ResponseAdapterAttributeKey)
                ?.adapt(data, HttpStatusCode.fromValue(System.Convert.ToInt32(response.StatusCode as Any)), responseHeaders, body, data.body, callContext)
                ?: body,
            callContext = callContext,
        )
    }
}

internal fun Long?.finiteOrNull(): Long? = this?.takeIf { it != HttpTimeoutConfig.INFINITE_TIMEOUT_MS }

/** Runs .NET operations that end when [context]'s job is cancelled or one of them outlasts [socketTimeout]. */
internal class CancellableCall(private val context: CoroutineContext, private val socketTimeout: Long?) {
    private val lock = SynchronizedObject()
    private val source = CancellationTokenSource()
    private val handle = context[Job]?.invokeOnCancelling { cancel() }
    private var closed = false
    private var cancelled = false

    suspend fun <T> run(operation: suspend (System.Threading.CancellationToken) -> T): T {
        if (socketTimeout != null) source.CancelAfter(TimeSpan.FromMilliseconds(socketTimeout.toDouble()))
        val result = operation(source.Token)
        if (socketTimeout != null) source.CancelAfter(System.Threading.Timeout.InfiniteTimeSpan)
        return result
    }

    fun cancel(): Unit = synchronized(lock) {
        cancelled = true
        if (!closed) source.Cancel()
    }

    fun close() {
        handle?.dispose()
        synchronized(lock) {
            closed = true
            source.Dispose()
        }
    }

    /** What to throw for [cause]. .NET reports a timeout and a cancellation alike, as OperationCanceledException. */
    @OptIn(InternalCoroutinesApi::class)
    fun failure(cause: Throwable, data: HttpRequestData): Throwable = when {
        cancelled -> context[Job]?.takeIf { it.isCancelled }?.getCancellationException()
            ?: CancellationException("The HTTP call was cancelled", cause)
        cause is System.OperationCanceledException ->
            if (source.IsCancellationRequested) SocketTimeoutException(data, cause) else ConnectTimeoutException(data, cause)
        cause is IOException -> cause
        else -> IOException("${data.method.value} ${data.url} failed: ${cause.message}", cause)
    }
}

/** Calls [handler] as soon as the job is cancelled, not only once its children have finished. */
@OptIn(InternalCoroutinesApi::class)
internal fun Job.invokeOnCancelling(handler: () -> Unit): DisposableHandle =
    invokeOnCompletion(onCancelling = true) { cause -> if (cause != null) handler() }

@OptIn(DelicateCoroutinesApi::class)
private suspend fun OutgoingContent.toByteArrayOrNull(callContext: CoroutineContext): ByteArray? = when (this) {
    is OutgoingContent.NoContent -> null
    is OutgoingContent.ByteArrayContent -> bytes()
    is OutgoingContent.ReadChannelContent -> readFrom().toByteArray()
    is OutgoingContent.WriteChannelContent -> GlobalScope.writer(callContext) { writeTo(channel) }.channel.toByteArray()
    is OutgoingContent.ContentWrapper -> delegate().toByteArrayOrNull(callContext)
    is OutgoingContent.ProtocolUpgrade -> throw UnsupportedContentTypeException(this)
}

private fun HttpRequestMessage.addHeader(content: HttpContent?, name: String, value: String) {
    // ByteArrayContent sets Content-Length itself; .NET keeps content headers apart from request headers.
    if (name.equals(HttpHeaders.ContentLength, ignoreCase = true)) return
    if (!Headers.TryAddWithoutValidation(name, value)) content?.Headers?.TryAddWithoutValidation(name, value)
}

private fun HttpResponseMessage.toHeaders(): Headers = headers {
    for (source in listOf(this@toHeaders.Headers, this@toHeaders.Content.Headers)) {
        // Not `for (entry in source)`: ilemit cannot emit Kotlin's iterator over KeyValuePair.
        val entries = source.GetEnumerator()
        while ((entries as System.Collections.IEnumerator).MoveNext()) {
            val entry = entries.Current
            for (value in entry.Value) append(entry.Key, value)
        }
    }
}

/** The address for .NET. ktor takes an IPv6 host with and without brackets, System.Uri only with them. */
internal fun Url.toUri(): System.Uri =
    System.Uri(if (':' in host && !host.startsWith('[')) URLBuilder(this).also { it.host = "[$host]" }.buildString() else toString())
