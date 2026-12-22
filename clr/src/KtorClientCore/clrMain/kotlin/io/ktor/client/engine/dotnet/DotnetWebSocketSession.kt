/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */
package io.ktor.client.engine.dotnet

import io.ktor.client.engine.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.util.date.*
import io.ktor.utils.io.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.*
import kotlin.coroutines.CoroutineContext
import System.ArraySegment
import System.Net.WebSockets.ClientWebSocket
import System.Net.WebSockets.WebSocketCloseStatus
import System.Net.WebSockets.WebSocketMessageType
import System.Net.WebSockets.WebSocketState
import System.Threading.CancellationToken

/** Connects a System.Net.WebSockets.ClientWebSocket; the response body is the [WebSocketSession]. */
@OptIn(InternalAPI::class)
internal suspend fun connectWebSocket(data: HttpRequestData, callContext: CoroutineContext): HttpResponseData {
    val requestTime = GMTDate()
    val socket = ClientWebSocket()
    // Without this, a refused handshake loses its HTTP status.
    socket.Options.CollectHttpResponseDetails = true
    mergeHeaders(data.headers, data.body) { name, value ->
        // ClientWebSocket writes the handshake headers itself.
        if (!name.startsWith("Sec-WebSocket-", ignoreCase = true) && !handshakeHeaders.any { it.equals(name, ignoreCase = true) }) {
            socket.Options.SetRequestHeader(name, value)
        }
    }

    val connectTimeout = data.getCapabilityOrNull(HttpTimeoutCapability)?.connectTimeoutMillis.finiteOrNull()
    val call = CancellableCall(callContext, connectTimeout)
    val status = try {
        call.run { socket.ConnectAsync(System.Uri(data.url.toString()), it).await() }
        HttpStatusCode.SwitchingProtocols
    } catch (cause: Throwable) {
        val refused = System.Convert.ToInt32(socket.HttpStatusCode as Any)
        val failure = when (val mapped = call.failure(cause, data)) {
            is io.ktor.client.network.sockets.SocketTimeoutException -> ConnectTimeoutException(data, cause)
            else -> mapped
        }
        socket.Dispose()
        if (refused == 0 || refused == HttpStatusCode.SwitchingProtocols.value) throw failure
        HttpStatusCode.fromValue(refused)
    } finally {
        call.close()
    }

    return HttpResponseData(
        statusCode = status,
        requestTime = requestTime,
        headers = Headers.Empty,
        version = HttpProtocolVersion.HTTP_1_1,
        body = if (status == HttpStatusCode.SwitchingProtocols) DotnetWebSocketSession(socket, callContext) else ByteReadChannel.Empty,
        callContext = callContext,
    )
}

private val handshakeHeaders = listOf(HttpHeaders.Upgrade, HttpHeaders.Connection, HttpHeaders.ContentLength)

/**
 * .NET answers pings and sends its own keep-alives, and it has no API to send a ping. So a ping frame fails: leave
 * `pingInterval` of the WebSockets plugin unset with this engine.
 */
private class DotnetWebSocketSession(
    private val socket: ClientWebSocket,
    callContext: CoroutineContext,
) : WebSocketSession {
    private val socketJob = Job(callContext[Job])
    private val _incoming = Channel<Frame>(Channel.UNLIMITED)
    private val _outgoing = Channel<Frame>()

    override val coroutineContext: CoroutineContext = callContext + socketJob + Dispatchers.Default + CoroutineName("dotnet-websocket")
    override val incoming: ReceiveChannel<Frame> get() = _incoming
    override val outgoing: SendChannel<Frame> get() = _outgoing
    override val extensions: List<WebSocketExtension<*>> get() = emptyList()
    override var maxFrameSize: Long = Long.MAX_VALUE
    override var masking: Boolean
        get() = true
        set(_) {}

    init {
        // Abort also ends a pending ReceiveAsync or SendAsync, which no CancellationToken could do cleanly.
        socketJob.invokeOnCancelling { socket.Abort() }
        val receiver = launch { receiveFrames() }
        val sender = launch { sendFrames() }
        launch {
            receiver.join()
            sender.join()
            socket.Dispose()
            socketJob.complete()
        }
    }

    private suspend fun receiveFrames() {
        val buffer = ByteArray(RECEIVE_BUFFER_SIZE)
        val segment = buffer.asSegment()
        try {
            while (true) {
                val result = socket.ReceiveAsync(segment, CancellationToken.None).await()
                if (result.MessageType == WebSocketMessageType.Close) {
                    _incoming.send(closeFrame())
                    break
                }
                if (result.Count > maxFrameSize) throw FrameTooBigException(result.Count.toLong())
                val data = buffer.copyOf(result.Count)
                val frame = if (result.MessageType == WebSocketMessageType.Text) {
                    Frame.Text(result.EndOfMessage, data)
                } else {
                    Frame.Binary(result.EndOfMessage, data)
                }
                _incoming.send(frame)
            }
            _incoming.close()
        } catch (cause: Throwable) {
            _incoming.close(if (socketJob.isCancelled) null else cause)
        }
    }

    private fun closeFrame(): Frame.Close {
        val status = socket.CloseStatus ?: return Frame.Close()
        val code = System.Convert.ToInt32(status as Any)
        // 1005 means that the peer sent no status.
        return if (code == NO_STATUS) Frame.Close() else Frame.Close(CloseReason(code.toShort(), socket.CloseStatusDescription ?: ""))
    }

    private suspend fun sendFrames() {
        try {
            for (frame in _outgoing) {
                when (frame) {
                    is Frame.Text -> send(frame, WebSocketMessageType.Text)
                    is Frame.Binary -> send(frame, WebSocketMessageType.Binary)
                    is Frame.Close -> {
                        sendClose(frame.readReason())
                        break
                    }
                    is Frame.Ping -> throw UnsupportedOperationException("System.Net.WebSockets.ClientWebSocket cannot send ping frames")
                    is Frame.Pong -> {}
                }
            }
            _outgoing.close()
        } catch (cause: Throwable) {
            _outgoing.close(if (socketJob.isCancelled) null else cause)
        }
        // Nothing drains the channel from here on; unblock senders that are already waiting.
        while (_outgoing.tryReceive().isSuccess) Unit
    }

    private suspend fun send(frame: Frame, type: WebSocketMessageType) {
        socket.SendAsync(frame.data.asSegment(), type, frame.fin, CancellationToken.None).await()
    }

    private suspend fun sendClose(reason: CloseReason?) {
        if (socket.State != WebSocketState.Open && socket.State != WebSocketState.CloseReceived) return
        val code = (reason?.code?.toInt() ?: NORMAL_CLOSURE) and 0xFFFF
        val statusType = (WebSocketCloseStatus.NormalClosure as Any as System.Object).GetType()
        val status = System.Enum.ToObject(statusType, code) as WebSocketCloseStatus
        socket.CloseOutputAsync(status, reason?.message, CancellationToken.None).await()
    }

    override suspend fun flush() {}

    @Deprecated("Use cancel() instead.", ReplaceWith("cancel()", "kotlinx.coroutines.cancel"), level = DeprecationLevel.ERROR)
    override fun terminate() {
        socketJob.cancel()
    }

    private companion object {
        const val RECEIVE_BUFFER_SIZE = 16 * 1024
        const val NORMAL_CLOSURE = 1000
        const val NO_STATUS = 1005
    }
}

/** The same storage as a CLR `byte[]`; for the compiler a UByteArray is no Array<UByte>, but at run time it is. */
@Suppress("UNCHECKED_CAST")
private fun ByteArray.asSegment(): ArraySegment<UByte> = ArraySegment(asUByteArray() as Any as Array<UByte>)
