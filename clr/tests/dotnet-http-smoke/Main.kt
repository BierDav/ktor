import io.ktor.client.engine.dotnet.*
import io.ktor.utils.io.*
import io.ktor.utils.io.core.readText
import kotlinx.coroutines.*
import System.Net.HttpListener
import System.Net.HttpListenerContext
import System.Net.IPAddress
import System.Net.IPEndPoint
import System.Net.Sockets.TcpListener

private fun freePort(): Int {
    val probe = TcpListener(IPAddress.Loopback, 0)
    probe.Start()
    val port = (probe.LocalEndpoint as IPEndPoint).Port
    probe.Stop()
    return port
}

private suspend fun respond(context: HttpListenerContext, text: String, chunks: Int = 1, chunkDelayMillis: Long = 0) {
    val response = context.Response
    response.StatusCode = 200
    response.ContentType = "text/plain; charset=utf-8"
    response.AddHeader("X-Server", "HttpListener")
    val parts = (0 until chunks).map { i -> (if (chunks > 1) "$text$i;" else text).encodeToByteArray().asUByteArray() }
    // Fixed length: HttpClient rejects the managed HttpListener's chunk framing after a flush.
    response.ContentLength64 = parts.sumOf { it.size }.toLong()
    val out = response.OutputStream
    for (bytes in parts) {
        out.WriteAsync(bytes, 0, bytes.size).await()
        out.FlushAsync().await()
        if (chunkDelayMillis > 0) delay(chunkDelayMillis)
    }
    response.Close()
}

private suspend fun handle(context: HttpListenerContext) {
    val request = context.Request
    when (request.Url!!.AbsolutePath) {
        "/hello" -> respond(context, "hello from HttpListener")
        "/echo" -> {
            println("server: /echo ${request.HttpMethod} length=${request.ContentLength64}")
            val body = System.IO.StreamReader(request.InputStream).ReadToEndAsync().await()
            println("server: read body '$body'")
            respond(context, "echo ${request.HttpMethod} x-test=${request.Headers.Get("X-Test")} body=$body")
        }
        "/stream" -> respond(context, "part", chunks = 5, chunkDelayMillis = 50)
        "/slow" -> {
            delay(5_000)
            respond(context, "too late")
        }
        else -> {
            context.Response.StatusCode = 404
            context.Response.Close()
        }
    }
}

private fun check(name: String, ok: Boolean, detail: Any?) {
    println("${if (ok) "PASS" else "FAIL"} $name: $detail")
    if (!ok) failures++
}

private var failures = 0

fun main() = runBlocking {
    try { body() } catch (e: Throwable) { println("FAIL unexpected: " + e.stackTraceToString()); System.Environment.Exit(2) }
}

private suspend fun CoroutineScope.body() {
    // ktor-io alone, before any HTTP.
    val fixed = runCatching { ByteReadChannel("abc").readRemaining().readText() }
    check("ktor-io fixed channel", fixed.getOrNull() == "abc", fixed.exceptionOrNull()?.stackTraceToString() ?: fixed.getOrNull())
    val written = runCatching {
        writer(Dispatchers.Default) { channel.writeFully("xyz".encodeToByteArray(), 0, 3); channel.flush() }.channel.readRemaining().readText()
    }
    check("ktor-io writer channel", written.getOrNull() == "xyz", written.exceptionOrNull()?.stackTraceToString() ?: written.getOrNull())
    val port = freePort()
    val base = "http://127.0.0.1:$port"
    val listener = HttpListener()
    listener.Prefixes.Add("$base/")
    listener.Start()
    val server = launch(Dispatchers.Default) {
        while (isActive) {
            println("server: waiting for a request")
            val context = try { listener.GetContextAsync().await() } catch (_: Throwable) { break }
            println("server: accepted ${context.Request.HttpMethod} ${context.Request.Url}")
            launch { try { handle(context) } catch (_: Throwable) { } }
        }
    }

    println("step: server on $base")
    val transport = DotnetHttpTransport()
    println("step: transport")

    // GET
    val get = transport.execute(DotnetHttpRequest("GET", "$base/hello", listOf("Accept" to "text/plain")), this)
    println("step: GET headers ${get.status}")
    val getBody = get.body.readRemaining().readText()
    check("GET status", get.status == 200, get.status)
    check("GET body", getBody == "hello from HttpListener", getBody)
    check("GET header", get.headers.any { it.first == "X-Server" && it.second == "HttpListener" }, get.headers)
    check("GET content-type", get.headers.any { it.first == "Content-Type" && it.second.startsWith("text/plain") }, get.headers)

    // POST with a byte body and a custom header
    println("step: POST")
    val post = transport.execute(
        DotnetHttpRequest(
            "POST", "$base/echo",
            listOf("X-Test" to "42", "Content-Type" to "text/plain"),
            DotnetRequestBody.Bytes("ping".encodeToByteArray()),
        ),
        this,
    )
    println("step: POST headers ${post.status}")
    val postBody = post.body.readRemaining().readText()
    check("POST bytes", postBody == "echo POST x-test=42 body=ping", postBody)

    // POST with a channel body
    val postChannel = transport.execute(
        DotnetHttpRequest("PUT", "$base/echo", emptyList(), DotnetRequestBody.Channel(ByteReadChannel("from a channel"))),
        this,
    )
    val postChannelBody = postChannel.body.readRemaining().readText()
    check("PUT channel", postChannelBody == "echo PUT x-test= body=from a channel", postChannelBody)

    // Streaming: chunks arrive one by one
    val stream = transport.execute(DotnetHttpRequest("GET", "$base/stream", emptyList()), this)
    val first = stream.body.readRemaining().readText()
    check("stream body", first == "part0;part1;part2;part3;part4;", first)

    // Request timeout through the CancellationToken
    val timeoutTransport = DotnetHttpTransport(DotnetHttpConfig().apply { requestTimeoutMillis = 300 })
    val timeoutResult = runCatching {
        timeoutTransport.execute(DotnetHttpRequest("GET", "$base/slow", emptyList()), this)
    }
    check("timeout", timeoutResult.exceptionOrNull() is DotnetHttpTimeoutException, timeoutResult.exceptionOrNull())

    // Cancelling the coroutine cancels the .NET request
    val started = System.Diagnostics.Stopwatch.StartNew()
    val cancelResult = runCatching {
        withTimeout(300) { transport.execute(DotnetHttpRequest("GET", "$base/slow", emptyList()), this) }
    }
    val elapsed = started.ElapsedMilliseconds
    check(
        "cancel",
        cancelResult.exceptionOrNull() is kotlin.coroutines.cancellation.CancellationException && elapsed < 3_000,
        "${cancelResult.exceptionOrNull()} after $elapsed ms",
    )

    transport.close()
    timeoutTransport.close()
    server.cancel()
    listener.Stop()
    println(if (failures == 0) "ALL PASSED" else "$failures FAILED")
    if (failures != 0) System.Environment.Exit(1)
}
