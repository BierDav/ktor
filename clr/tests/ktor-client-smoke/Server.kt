import kotlinx.coroutines.*
import System.ArraySegment
import System.Net.HttpListener
import System.Net.HttpListenerContext
import System.Net.IPAddress
import System.Net.IPEndPoint
import System.Net.Sockets.TcpListener
import System.Net.WebSockets.WebSocket
import System.Net.WebSockets.WebSocketCloseStatus
import System.Net.WebSockets.WebSocketMessageType
import System.Threading.CancellationToken

/**
 * A System.Net.HttpListener on a free loopback port. It accepts with the blocking GetContext() on a thread of its
 * own: awaiting GetContextAsync() in a loop returned the first request again with DotKt 0.9.37 (docs/clr-notes.md).
 */
class TestServer(private val scope: CoroutineScope) {
    private val port = freePort()
    private val listener = HttpListener()
    val base = "http://127.0.0.1:$port"
    val requests = System.Collections.Concurrent.ConcurrentQueue<String>()

    fun start() {
        listener.Prefixes.Add("$base/")
        listener.Start()
        val thread = System.Threading.Thread({ _: Any? -> accept() })
        thread.IsBackground = true
        thread.Start(null)
    }

    fun stop() = listener.Stop()

    private fun accept() {
        while (listener.IsListening) {
            val context = try { listener.GetContext() } catch (_: Throwable) { return }
            requests.Enqueue("${context.Request.HttpMethod} ${context.Request.Url!!.AbsolutePath}")
            scope.launch(Dispatchers.Default) { try { handle(context) } catch (_: Throwable) { } }
        }
    }

    private suspend fun handle(context: HttpListenerContext) {
        val request = context.Request
        when (request.Url!!.AbsolutePath) {
            "/hello" -> respond(context, 200, "hello from HttpListener")
            "/json" -> respond(context, 200, """{"name":"quay","episodes":3,"unknown":true}""", "application/json")
            "/echo" -> respond(context, 200, "${request.HttpMethod} type=${request.ContentType} body=${readBody(context)}")
            "/echo-json" -> respond(context, 200, readBody(context), "application/json")
            "/cached" -> {
                context.Response.AddHeader("ETag", "\"v1\"")
                context.Response.AddHeader("Cache-Control", "no-cache")
                if (request.Headers.Get("If-None-Match") == "\"v1\"") {
                    context.Response.StatusCode = 304
                    context.Response.Close()
                    requests.Enqueue("revalidated")
                } else respond(context, 200, "cached text")
            }
            "/multipart" -> respond(context, 200, "--xyz\r\nContent-Disposition: form-data; name=\"title\"\r\n\r\nhéllo\r\n--xyz\r\n" +
                "Content-Disposition: form-data; name=\"file\"; filename=\"a.txt\"\r\nContent-Type: text/plain\r\n\r\nfile text\r\n--xyz--\r\n",
                "multipart/form-data; boundary=xyz")
            "/headers" -> respond(context, 200, "x=${request.Headers.Get("X-Test")} agent=${request.Headers.Get("User-Agent")} query=${request.Url!!.Query}")
            "/redirect" -> {
                context.Response.AddHeader("Location", "/hello")
                respond(context, 302, "moved")
            }
            "/secure" -> if (request.Headers.Get("Authorization") == "Bearer fresh") respond(context, 200, "welcome") else {
                context.Response.AddHeader("WWW-Authenticate", "Bearer realm=\"quay\"")
                respond(context, 401, "unauthorized")
            }
            "/flaky" -> respond(context, if (flaky.next() % 3 == 0) 200 else 503, "attempt")
            "/text" -> respond(context, 200, longText)
            "/slow" -> { delay(5_000); respond(context, 200, "too late") }
            "/chunks" -> chunks(context, count = 5, pauseMillis = 200)
            "/stall" -> chunks(context, count = 2, pauseMillis = 5_000)
            "/large" -> respondBytes(context, 200, largeBody, "application/octet-stream")
            "/huge" -> huge(context)
            "/socket" -> socket(context)
            "/socket-refused" -> respond(context, 401, "no")
            else -> respond(context, 404, "not found")
        }
    }

    private suspend fun readBody(context: HttpListenerContext): String =
        System.IO.StreamReader(context.Request.InputStream).ReadToEndAsync().await()

    private suspend fun respond(context: HttpListenerContext, status: Int, text: String, type: String = "text/plain; charset=utf-8") =
        respondBytes(context, status, text.encodeToByteArray(), type)

    private suspend fun respondBytes(context: HttpListenerContext, status: Int, body: ByteArray, type: String) {
        val response = context.Response
        response.StatusCode = status
        response.ContentType = type
        response.ContentLength64 = body.size.toLong()
        response.OutputStream.WriteAsync(body.asUByteArray(), 0, body.size).await()
        response.Close()
    }

    private suspend fun chunks(context: HttpListenerContext, count: Int, pauseMillis: Long) {
        val response = context.Response
        response.StatusCode = 200
        // A fixed length: HttpClient rejects the managed HttpListener's chunk framing after a flush.
        response.ContentLength64 = 6L * count
        for (i in 0 until count) {
            if (i > 0) delay(pauseMillis)
            response.OutputStream.WriteAsync("part$i;".encodeToByteArray().asUByteArray(), 0, 6).await()
            response.OutputStream.FlushAsync().await()
        }
        response.Close()
    }

    /** [HUGE] bytes from one buffer; [hugeSent] says how many the network has taken so far. */
    private suspend fun huge(context: HttpListenerContext) {
        hugeSent = 0L
        val response = context.Response
        response.ContentLength64 = HUGE
        val chunk = ByteArray(64 * 1024) { it.toByte() }.asUByteArray()
        while (hugeSent < HUGE) {
            response.OutputStream.WriteAsync(chunk, 0, chunk.size).await()
            hugeSent += chunk.size
        }
        response.Close()
    }

    @kotlin.concurrent.Volatile
    var hugeSent = 0L

    /** Echoes text and binary messages. "close" makes the server close with 1008. */
    private suspend fun socket(context: HttpListenerContext) {
        val socket: WebSocket = context.AcceptWebSocketAsync(null).await().WebSocket
        val buffer = ByteArray(200_000)
        while (true) {
            var size = 0
            var text: Boolean
            while (true) {
                val result = socket.ReceiveAsync(buffer.segment(size, buffer.size - size), CancellationToken.None).await()
                if (result.MessageType == WebSocketMessageType.Close) {
                    requests.Enqueue("socket closed: ${socket.CloseStatusDescription}")
                    socket.CloseOutputAsync(WebSocketCloseStatus.NormalClosure, "bye", CancellationToken.None).await()
                    return
                }
                size += result.Count
                text = result.MessageType == WebSocketMessageType.Text
                if (result.EndOfMessage) break
            }
            if (text && buffer.decodeToString(0, size) == "close") {
                socket.CloseOutputAsync(WebSocketCloseStatus.PolicyViolation, "revoked", CancellationToken.None).await()
                return
            }
            val type = if (text) WebSocketMessageType.Text else WebSocketMessageType.Binary
            socket.SendAsync(buffer.segment(0, size), type, true, CancellationToken.None).await()
        }
    }

    private val flaky = Counter()

    companion object {
        const val HUGE: Long = 300L * 1024 * 1024
        val longText = (1..10_000).joinToString("\n") { "line $it" }
        val largeBody = ByteArray(5_000_000) { (it * 31 + it / 251).toByte() }

        fun freePort(): Int {
            val probe = TcpListener(IPAddress.Loopback, 0)
            probe.Start()
            val port = (probe.LocalEndpoint as IPEndPoint).Port
            probe.Stop()
            return port
        }
    }
}

/** Requests arrive one after another here, so it needs no lock. */
private class Counter {
    private var value = 0
    fun next(): Int = ++value
}

@Suppress("UNCHECKED_CAST")
private fun ByteArray.segment(offset: Int, size: Int): ArraySegment<UByte> = ArraySegment(asUByteArray() as Any as Array<UByte>, offset, size)

/** Answers on ::1, which HttpListener can't outside Windows: with a page, or with a WebSocket that sends its first message back. */
class Ipv6Server(private val scope: CoroutineScope) {
    private val listener = TcpListener(IPAddress.IPv6Loopback, 0)
    val port: Int get() = (listener.LocalEndpoint as IPEndPoint).Port

    fun start() {
        listener.Start()
        scope.launch(Dispatchers.Default) {
            while (true) {
                val client = accept() ?: break
                launch { try { client.GetStream().use { answer(it) } } catch (_: Throwable) { } }
            }
        }
    }

    fun stop() = listener.Stop()

    /** Null after [stop]. */
    private suspend fun accept() = try { listener.AcceptTcpClientAsync().await() } catch (_: Throwable) { null }

    private suspend fun answer(stream: System.Net.Sockets.NetworkStream) {
        val reader = System.IO.StreamReader(stream)
        var key: String? = null
        while (true) {
            val line = reader.ReadLineAsync().await() ?: return
            if (line.isEmpty()) break
            if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) key = line.substringAfter(':').trim()
        }
        if (key == null) return write(stream, "HTTP/1.1 200 OK\r\nContent-Length: 10\r\nConnection: close\r\n\r\nhello IPv6")
        val accept = System.Convert.ToBase64String(System.Security.Cryptography.SHA1.HashData((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encodeToByteArray().asUByteArray()))
        write(stream, "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n")
        val socket = WebSocket.CreateFromStream(stream, true, null, System.TimeSpan.Zero)
        val buffer = ByteArray(1000)
        val size = socket.ReceiveAsync(buffer.segment(0, 1000), CancellationToken.None).await().Count
        socket.SendAsync(buffer.segment(0, size), WebSocketMessageType.Text, true, CancellationToken.None).await()
        socket.CloseAsync(WebSocketCloseStatus.NormalClosure, "bye", CancellationToken.None).await()
    }

    private suspend fun write(stream: System.Net.Sockets.NetworkStream, text: String) {
        val bytes = text.encodeToByteArray()
        stream.WriteAsync(bytes.asUByteArray(), 0, bytes.size).await()
    }
}
