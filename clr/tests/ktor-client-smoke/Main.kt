import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.network.sockets.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.auth.*
import io.ktor.client.plugins.cache.HttpCache
import io.ktor.client.plugins.auth.providers.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.logging.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.cio.*
import io.ktor.http.content.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.utils.io.*
import io.ktor.utils.io.charsets.*
import io.ktor.utils.io.core.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.TimeSource

@Serializable
data class Show(val name: String, val episodes: Int, val tags: List<String> = emptyList(), val watched: Boolean = false)

@Serializable
enum class Status { OPEN, @SerialName("finished") DONE }

@Serializable
data class Order(val id: Long, val status: Status, val shows: List<Show>, val note: String? = null)

@Serializable
data class Page<T>(val items: List<T>, val total: Int)

@Serializable
sealed class Event {
    @Serializable @SerialName("started") data class Started(val name: String) : Event()
    @Serializable @SerialName("stopped") data class Stopped(val position: Long) : Event()
}

private var failures = 0

private suspend fun check(name: String, block: suspend () -> Any?) {
    val started = TimeSource.Monotonic.markNow()
    val result = try {
        withTimeoutOrNull(15_000) { block() } ?: "no result within 15 s"
    } catch (cause: Throwable) {
        cause.stackTraceToString()
    }
    val ok = result == true
    if (!ok) failures++
    println("${if (ok) "PASS" else "FAIL"} $name (${started.elapsedNow().inWholeMilliseconds} ms)" + if (ok) "" else ": $result")
}

private fun same(actual: Any?, expected: Any?): Any = if (actual == expected) true else "expected <$expected> but was <$actual>"

private suspend fun failureOf(block: suspend () -> Any?): Throwable? =
    try { block(); null } catch (cause: Throwable) { cause }

private suspend fun <T> timed(limitMillis: Long, block: suspend () -> T): T {
    val started = TimeSource.Monotonic.markNow()
    return block().also {
        val elapsed = started.elapsedNow().inWholeMilliseconds
        check(elapsed < limitMillis) { "took $elapsed ms, more than $limitMillis ms" }
    }
}

fun main() = runBlocking {
    val server = TestServer(this)
    server.start()
    val base = server.base
    val log = System.Collections.Concurrent.ConcurrentQueue<String>()

    // No engine argument anywhere: the client has to find the Dotnet engine itself.
    val client = HttpClient {
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        install(HttpTimeout)
        install(WebSockets)
        install(Logging) {
            level = LogLevel.HEADERS
            logger = object : Logger { override fun log(message: String) { log.Enqueue(message) } }
        }
    }

    check("default engine") { same(client.engine.toString().contains("Dotnet"), true) }
    check("GET") {
        val response = client.get("$base/hello")
        same(Triple(response.status, response.bodyAsText(), response.contentType()?.contentType), Triple(HttpStatusCode.OK, "hello from HttpListener", "text"))
    }
    check("query, request header, user agent") {
        same(client.get("$base/headers") { header("X-Test", "42"); parameter("q", "a b&c"); parameter("on", true) }.bodyAsText(), "x=42 agent=ktor-client query=?q=a+b%26c&on=true")
    }
    check("404") { same(client.get("$base/missing").status, HttpStatusCode.NotFound) }
    check("expectSuccess") { same(failureOf { client.get("$base/missing") { expectSuccess = true } } is ClientRequestException, true) }

    // JSON.
    check("GET JSON") { same(client.get("$base/json").body<Show>(), Show("quay", 3)) }
    val show = Show("Käse", 2, listOf("a", "b"), watched = true)
    check("POST JSON text") {
        same(client.post("$base/echo") { contentType(ContentType.Application.Json); setBody(show) }.bodyAsText(),
            """POST type=application/json body={"name":"Käse","episodes":2,"tags":["a","b"],"watched":true}""")
    }
    check("POST JSON round trip") {
        same(client.post("$base/echo-json") { contentType(ContentType.Application.Json); setBody(listOf(show, Show("x", 0))) }.body<List<Show>>(), listOf(show, Show("x", 0)))
    }
    // A generated client passes its bodies as Any, so ktor finds the serializer through the object's class.
    val untyped: Any = Order(7, Status.OPEN, listOf(show))
    check("POST JSON of static type Any") {
        same(client.post("$base/echo-json") { contentType(ContentType.Application.Json); setBody(untyped) }.body<Order>(), untyped)
    }
    check("POST JSON list of static type Any") {
        val list: Any = listOf(show, show)
        same(client.post("$base/echo-json") { contentType(ContentType.Application.Json); setBody(list) }.body<List<Show>>(), list)
    }
    check("POST JSON map of static type Any?") {
        val map: Any? = mapOf("a" to 1, "b" to 2)
        same(client.post("$base/echo-json") { contentType(ContentType.Application.Json); setBody(map) }.body<Map<String, Int>>(), map)
    }
    check("POST JSON enum and generic") {
        val page = Page(listOf(Status.OPEN, Status.DONE), 2)
        same(client.post("$base/echo-json") { contentType(ContentType.Application.Json); setBody(page) }.body<Page<Status>>(), page)
    }
    check("POST JSON sealed") {
        val events = listOf(Event.Started("a"), Event.Stopped(3L))
        same(client.post("$base/echo-json") { contentType(ContentType.Application.Json); setBody<List<Event>>(events) }.body<List<Event>>(), events)
    }
    check("repeated POST on one connection") {
        same((1..20).map { client.post("$base/echo-json") { contentType(ContentType.Application.Json); setBody(Show("n", it)) }.body<Show>().episodes }, (1..20).toList())
    }

    // Other bodies.
    check("POST text") { same(client.post("$base/echo") { setBody("ping") }.bodyAsText(), "POST type=text/plain; charset=UTF-8 body=ping") }
    check("PUT channel body") { same(client.put("$base/echo") { setBody(ByteReadChannel("from a channel")) }.bodyAsText().endsWith("body=from a channel"), true) }
    check("POST written body") {
        same(client.post("$base/echo") {
            setBody(object : OutgoingContent.WriteChannelContent() {
                override suspend fun writeTo(channel: ByteWriteChannel) { repeat(3) { channel.writeStringUtf8("w$it;"); channel.flush() } }
            })
        }.bodyAsText().endsWith("body=w0;w1;w2;"), true)
    }
    check("POST form") {
        same(client.submitForm("$base/echo", parameters { append("a", "1 2"); append("b", "ü") }).bodyAsText().endsWith("body=a=1+2&b=%C3%BC"), true)
    }
    check("POST multipart form") {
        val body = client.submitFormWithBinaryData("$base/echo", formData {
            append("title", "first")
            append("data", InputProvider { buildPacket { writeText("second part") } }, Headers.build { append(HttpHeaders.ContentDisposition, "filename=a.txt") })
            append("more", InputProvider { buildPacket { writeText("third part") } }, Headers.build { append(HttpHeaders.ContentDisposition, "filename=b.txt") })
            append("last", "fourth")
            append("flag", true)
        }).bodyAsText()
        same(listOf("first", "second part", "third part", "fourth", "\r\n\r\ntrue\r\n").map { body.split(it).size }, listOf(2, 2, 2, 2, 2))
    }
    check("DELETE without body") { same(client.delete("$base/echo").bodyAsText(), "DELETE type=null body=") }

    // Streaming.
    check("streaming download") {
        val started = TimeSource.Monotonic.markNow()
        client.prepareGet("$base/chunks").execute { response ->
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(1024)
            val first = channel.readAvailable(buffer)
            val firstAt = started.elapsedNow().inWholeMilliseconds
            val text = StringBuilder(buffer.decodeToString(0, first))
            while (true) {
                val read = channel.readAvailable(buffer)
                if (read < 0) break
                text.append(buffer.decodeToString(0, read))
            }
            val lastAt = started.elapsedNow().inWholeMilliseconds
            if (lastAt - firstAt < 500) "first chunk after $firstAt ms, last after $lastAt ms: not streamed" else same(text.toString(), "part0;part1;part2;part3;part4;")
        }
    }
    check("5 MB download") { same(client.get("$base/large").bodyAsBytes().contentEquals(TestServer.largeBody), true) }
    check("5 MB streamed download") {
        client.prepareGet("$base/large").execute { response ->
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(64 * 1024)
            var offset = 0
            while (true) {
                val read = channel.readAvailable(buffer)
                if (read < 0) break
                for (i in 0 until read) if (buffer[i] != TestServer.largeBody[offset + i]) return@execute "differs at ${offset + i}"
                offset += read
            }
            same(offset, TestServer.largeBody.size)
        }
    }
    check("300 MB body is streamed, not collected") {
        // Live objects, so garbage that is not collected yet does not count.
        val before = System.GC.GetTotalMemory(true)
        var highest = Long.MIN_VALUE
        var sentDuringPause = 0L
        var received = 0L
        client.prepareGet("$base/huge").execute { response ->
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(64 * 1024)
            var nextSample = 1L
            while (true) {
                val read = channel.readAvailable(buffer)
                if (read < 0) break
                received += read
                if (received < nextSample) continue
                if (nextSample == 1L) {
                    delay(700)
                    sentDuringPause = server.hugeSent
                }
                highest = maxOf(highest, System.GC.GetTotalMemory(true) - before)
                nextSample = received + 30_000_000L
            }
        }
        println("300 MB download: live memory changed by at most ${highest / 1024} KB; the server sent ${sentDuringPause / 1024} KB while the reader paused")
        if (received != TestServer.HUGE) "received $received" else same(highest < 5_000_000L && sentDuringPause < 30_000_000L, true)
    }
    check("leaving a streamed response early") { timed(2_000) { same(client.prepareGet("$base/stall").execute { it.status }, HttpStatusCode.OK) } }
    check("50 requests at once") {
        same((1..50).map { async(Dispatchers.Default) { client.get("$base/headers") { header("X-Test", it) }.bodyAsText().substringBefore(" agent") } }.awaitAll(), (1..50).map { "x=$it" })
    }

    // Loops that DotKt 0.9.41 miscompiled in upstream's form (docs/clr-notes.md).
    HttpClient { install(HttpRequestRetry) { retryOnServerErrors(maxRetries = 5); constantDelay(millis = 10, randomizationMs = 1) } }.use { retrying ->
        check("retry succeeds the third time") {
            server.requests.Clear()
            val status = retrying.get("$base/flaky").status
            same(status to server.requests.ToArray().count { it == "GET /flaky" }, HttpStatusCode.OK to 3)
        }
        check("retry again on the same client") { same(retrying.get("$base/flaky").status, HttpStatusCode.OK) }
    }
    val bodies = System.Collections.Concurrent.ConcurrentQueue<String>()
    HttpClient {
        install(Logging) {
            level = LogLevel.ALL
            logger = object : Logger { override fun log(message: String) { bodies.Enqueue(message) } }
        }
    }.use { logging ->
        check("body logged and delivered") {
            val delivered = logging.get("$base/text").bodyAsText() == TestServer.longText
            delay(300)
            same(delivered to bodies.ToArray().any { it.contains("line 1\n") && it.contains("line 10000") }, true to true)
        }
    }
    check("readPacket over many chunks") {
        client.prepareGet("$base/large").execute { response ->
            val channel = response.bodyAsChannel()
            var total = 0
            repeat(50) {
                val packet = channel.readPacket(100_000).readByteArray()
                for (i in packet.indices) if (packet[i] != TestServer.largeBody[total + i]) return@execute "differs at ${total + i}"
                total += packet.size
            }
            same(total, 5_000_000)
        }
    }
    check("Content-Range text") { same(listOf(contentRangeHeaderValue(0L..9L, 100L, RangeUnits.Bytes), contentRangeHeaderValue(0L..9L, null, RangeUnits.Bytes)), listOf("bytes 0-9/100", "bytes 0-9/*")) }

    // Redirects belong to ktor's plugin.
    check("redirect followed") { same(client.get("$base/redirect").bodyAsText(), "hello from HttpListener") }
    HttpClient { followRedirects = false }.use { plain ->
        check("redirect not followed") { same(plain.get("$base/redirect").let { it.status to it.headers[HttpHeaders.Location] }, HttpStatusCode.Found to "/hello") }
    }

    // Timeouts.
    check("request timeout") {
        timed(3_000) { same(failureOf { client.get("$base/slow") { timeout { requestTimeoutMillis = 300 } } } is HttpRequestTimeoutException, true) }
    }
    check("request timeout in the body") {
        timed(3_000) { same(failureOf { client.get("$base/stall") { timeout { requestTimeoutMillis = 500 } }.bodyAsText() } is HttpRequestTimeoutException, true) }
    }
    check("socket timeout before the headers") {
        timed(3_000) { same(failureOf { client.get("$base/slow") { timeout { socketTimeoutMillis = 300 } } } is SocketTimeoutException, true) }
    }
    check("socket timeout in the body") {
        timed(3_000) {
            val failure = failureOf { client.prepareGet("$base/stall") { timeout { socketTimeoutMillis = 500 } }.execute { it.bodyAsText() } }
            // Reading a body wraps the cause, on every platform (CloseToken.wrapCause).
            if (failure is IOException && failure.cause is SocketTimeoutException) true else failure?.stackTraceToString()
        }
    }
    check("socket timeout allows a slow stream") { same(client.get("$base/chunks") { timeout { socketTimeoutMillis = 600 } }.bodyAsText().length, 30) }
    check("connect timeout") {
        // 192.0.2.0/24 is reserved for documentation, so nothing answers.
        timed(3_000) {
            val failure = failureOf { client.get("http://192.0.2.1/") { timeout { connectTimeoutMillis = 300 } } }
            if (failure is ConnectTimeoutException) true else failure?.stackTraceToString()
        }
    }
    check("connection refused") {
        val failure = failureOf { client.get("http://127.0.0.1:${TestServer.freePort()}/") }
        if (failure is IOException) true else failure?.stackTraceToString()
    }

    // Cancellation.
    check("cancel before the headers") {
        timed(2_000) {
            val call = async(Dispatchers.Default) { client.get("$base/slow").status }
            delay(300)
            call.cancelAndJoin()
            same(call.isCancelled, true)
        }
    }
    check("cancel in the body") {
        timed(2_000) {
            val call = async(Dispatchers.Default) { client.prepareGet("$base/stall").execute { it.bodyAsText() } }
            delay(500)
            call.cancelAndJoin()
            same(call.isCancelled, true)
        }
    }
    check("withTimeout") { timed(2_000) { same(failureOf { withTimeout(300) { client.get("$base/slow") } } is CancellationException, true) } }
    check("client works after cancellations") { same(client.get("$base/hello").status, HttpStatusCode.OK) }

    // Auth.
    HttpClient {
        install(Auth) { bearer { loadTokens { BearerTokens("stale", "r1") }; refreshTokens { BearerTokens("fresh", "r2") } } }
    }.use { secured ->
        check("bearer refresh") { same(secured.get("$base/secure").bodyAsText(), "welcome") }
        check("bearer reuse") { same(secured.get("$base/secure").bodyAsText(), "welcome") }
    }

    // WebSockets.
    val socketBase = base.replace("http://", "ws://")
    check("WebSocket echo") {
        var received = emptyList<String>()
        client.webSocket("$socketBase/socket") {
            send("héllo")
            send(Frame.Binary(true, ByteArray(100_000) { it.toByte() }))
            val text = (incoming.receive() as Frame.Text).readText()
            val binary = (incoming.receive() as Frame.Binary).data
            received = listOf(text, if (binary.contentEquals(ByteArray(100_000) { it.toByte() })) "same bytes" else "other bytes")
            close(CloseReason(CloseReason.Codes.NORMAL, "done"))
        }
        delay(200)
        val closed = server.requests.ToArray().any { it == "socket closed: done" }
        same(received to closed, listOf("héllo", "same bytes") to true)
    }
    // ktor's engines on the JVM take an IPv6 address with and without brackets.
    val ipv6 = Ipv6Server(this)
    ipv6.start()
    for (host in listOf("::1", "[::1]")) {
        check("GET from $host") { same(client.get { url { this.host = host; port = ipv6.port } }.bodyAsText(), "hello IPv6") }
        check("WebSocket to $host") {
            var received = ""
            client.webSocket(host = host, port = ipv6.port, path = "/socket") { send("héllo"); received = (incoming.receive() as Frame.Text).readText() }
            same(received, "héllo")
        }
    }
    ipv6.stop()
    check("WebSocket closed by the server") {
        var reason: CloseReason? = null
        client.webSocket("$socketBase/socket") {
            send("close")
            for (frame in incoming) Unit
            reason = closeReason.await()
        }
        same(reason, CloseReason(1008, "revoked"))
    }
    check("WebSocket refused") {
        val failure = failureOf { client.webSocket("$socketBase/socket-refused") { } }
        if (failure is WebSocketException && failure.message!!.contains("401")) true else failure?.stackTraceToString()
    }
    check("WebSocket cancelled") {
        timed(3_000) {
            val session = launch(Dispatchers.Default) { client.webSocket("$socketBase/socket") { incoming.receive() } }
            delay(300)
            session.cancelAndJoin()
            true
        }
    }

    check("Multipart response") {
        val data = client.get("$base/multipart").body<MultiPartData>()
        val parts = ArrayList<String>()
        while (true) {
            val part = data.readPart() ?: break
            parts += when (part) {
                is PartData.FormItem -> "${part.name}=${part.value}"
                is PartData.FileItem -> "${part.name}/${part.originalFileName}/${part.contentType}=${part.provider().readRemaining().readText()}"
                else -> "other"
            }
            part.dispose()
        }
        same(parts, listOf("title=héllo", "file/a.txt/text/plain=file text"))
    }
    check("HTTP/1 parser") {
        val headers = (1..40).joinToString("") { "X-Header-$it: value $it\r\n" }
        val request = parseRequest(ByteReadChannel("GET /path?q=1 HTTP/1.1\r\nHost: example.com\r\n$headers\r\n"))!!
        val response = parseResponse(ByteReadChannel("HTTP/1.1 404 Not Found\r\n$headers\r\n"))!!
        val only = parseHeaders(ByteReadChannel("$headers\r\n"))
        same(
            listOf(request.method, request.uri.toString(), request.version.toString(), request.headers["Host"].toString(), request.headers["X-Header-40"].toString(),
                response.status, response.statusText.toString(), response.headers["x-header-1"].toString(), only["X-Header-17"].toString(), only["missing"]),
            listOf(HttpMethod.Get, "/path?q=1", "HTTP/1.1", "example.com", "value 40", 404, "Not Found", "value 1", "value 17", null),
        )
    }
    check("HttpCache revalidates") {
        val caching = HttpClient { install(HttpCache) }
        val texts = (1..3).map { caching.get("$base/cached").bodyAsText() }
        caching.close()
        same(texts to server.requests.ToArray().count { it == "revalidated" }, listOf("cached text", "cached text", "cached text") to 2)
    }
    check("Encoding a CharSequence that is not a String") {
        val text = StringBuilder("<héllo €>")
        val slice = object : CharSequence {
            override val length = 7
            override fun get(index: Int) = text[index + 1]
            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = text.substring(startIndex + 1, endIndex + 1)
            override fun toString() = text.substring(1, 8)
        }
        val encoder = Charsets.UTF_8.newEncoder()
        val whole = encoder.encode(slice, 0, slice.length).readByteArray().decodeToString()
        val latin = Charsets.ISO_8859_1.newEncoder().encode(slice, 1, 5).readByteArray().map { it.toInt() and 0xff }
        same(listOf(whole, encoder.encode(slice, 1, 3).readByteArray().decodeToString(), latin), listOf("héllo €", "él", listOf(0xe9, 0x6c, 0x6c, 0x6f)))
    }

    check("Logging") { log.ToArray().let { lines -> same(lines.any { it.contains("/hello") && it.contains("REQUEST") } && lines.any { it.contains("RESPONSE") }, true) } }

    check("close") {
        client.close()
        client.coroutineContext[Job]!!.join()
        true
    }
    server.stop()
    println(if (failures == 0) "ALL PASSED" else "$failures FAILED")
    System.Environment.Exit(if (failures == 0) 0 else 1)
}
