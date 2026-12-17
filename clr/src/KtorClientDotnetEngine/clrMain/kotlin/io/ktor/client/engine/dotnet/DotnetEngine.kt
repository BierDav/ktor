/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */
package io.ktor.client.engine.dotnet

import io.ktor.client.*
import io.ktor.client.engine.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.util.date.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*

/** `HttpClient(Dotnet) { ... }`: ktor client over System.Net.Http.HttpClient. */
public data object Dotnet : HttpClientEngineFactory<DotnetEngineConfig> {
    override fun create(block: DotnetEngineConfig.() -> Unit): HttpClientEngine =
        DotnetEngine(DotnetEngineConfig().apply(block))
}

public class DotnetEngineConfig : HttpClientEngineConfig() {
    public var followRedirects: Boolean = true
    public var bufferSize: Int = 8192
}

@OptIn(InternalAPI::class)
public class DotnetEngine(override val config: DotnetEngineConfig) : HttpClientEngineBase("ktor-dotnet") {
    override val supportedCapabilities: Set<HttpClientEngineCapability<*>> = setOf(HttpTimeoutCapability)

    // One transport (connection pool) per connect timeout, as SocketsHttpHandler.ConnectTimeout is per handler.
    private val transports = HashMap<Long?, DotnetHttpTransport>()

    init {
        coroutineContext.job.invokeOnCompletion {
            synchronized(transports) { transports.values.forEach { it.close() }; transports.clear() }
        }
    }

    private fun transport(connectTimeout: Long?, requestTimeout: Long?): DotnetHttpTransport {
        // The request timeout is per call, so it is not part of the cache key; see execute().
        return synchronized(transports) {
            transports.getOrPut(connectTimeout) {
                DotnetHttpTransport(DotnetHttpConfig().apply {
                    connectTimeoutMillis = connectTimeout?.takeIf { it != HttpTimeoutConfig.INFINITE_TIMEOUT_MS }
                    followRedirects = config.followRedirects
                    bufferSize = config.bufferSize
                })
            }
        }
    }

    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val timeouts = data.getCapabilityOrNull(HttpTimeoutCapability)
        val callContext = callContext()
        val requestTime = GMTDate()
        val headers = ArrayList<Pair<String, String>>()
        mergeHeaders(data.headers, data.body) { key, value -> headers += key to value }

        val body = when (val content = data.body) {
            is OutgoingContent.NoContent -> DotnetRequestBody.Empty
            is OutgoingContent.ByteArrayContent -> DotnetRequestBody.Bytes(content.bytes())
            is OutgoingContent.ReadChannelContent -> DotnetRequestBody.Channel(content.readFrom())
            is OutgoingContent.WriteChannelContent -> DotnetRequestBody.Channel(
                GlobalScope.writer(callContext) { content.writeTo(channel) }.channel
            )
            is OutgoingContent.ContentWrapper -> error("Unwrap ContentWrapper before the engine: ${content.delegate()}")
            is OutgoingContent.ProtocolUpgrade -> throw UnsupportedContentTypeException(content)
        }

        val request = DotnetHttpRequest(data.method.value, data.url.toString(), headers, body)
        val requestTimeout = timeouts?.requestTimeoutMillis?.takeIf { it != HttpTimeoutConfig.INFINITE_TIMEOUT_MS }
        val transport = transport(timeouts?.connectTimeoutMillis, requestTimeout)
        val scope = CoroutineScope(callContext)
        val response = try {
            if (requestTimeout == null) {
                transport.execute(request, scope)
            } else {
                withTimeoutOrNull(requestTimeout) { transport.execute(request, scope) }
                    ?: throw HttpRequestTimeoutException(data)
            }
        } catch (cause: DotnetHttpTimeoutException) {
            throw HttpRequestTimeoutException(data)
        }

        val responseHeaders = HeadersBuilder().apply {
            for ((name, value) in response.headers) append(name, value)
        }.build()
        return HttpResponseData(
            statusCode = HttpStatusCode(response.status, response.reasonPhrase),
            requestTime = requestTime,
            headers = responseHeaders,
            version = when (response.version) {
                "2.0" -> HttpProtocolVersion.HTTP_2_0
                "1.0" -> HttpProtocolVersion.HTTP_1_0
                "3.0" -> HttpProtocolVersion.QUIC
                else -> HttpProtocolVersion.HTTP_1_1
            },
            body = response.body,
            callContext = callContext,
        )
    }
}
