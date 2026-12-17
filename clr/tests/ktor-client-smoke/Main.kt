import io.ktor.client.*
import io.ktor.client.engine.dotnet.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.auth.*
import io.ktor.client.plugins.auth.providers.*
import io.ktor.client.plugins.logging.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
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

private suspend fun respond(context: HttpListenerContext, status: Int, text: String, contentType: String = "text/plain; charset=utf-8") {
    val response = context.Response
    response.StatusCode = status
    response.ContentType = contentType
    val bytes = text.encodeToByteArray().asUByteArray()
    response.ContentLength64 = bytes.size.toLong()
    response.OutputStream.WriteAsync(bytes, 0, bytes.size).await()
    response.Close()
}

private suspend fun handle(context: HttpListenerContext) {
    val request = context.Request
    when (request.Url!!.AbsolutePath) {
        "/hello" -> respond(context, 200, "hello from HttpListener")
        "/json" -> respond(context, 200, """{"name":"quay","episodes":3}""", "application/json")
        "/echo" -> {
            val body = System.IO.StreamReader(request.InputStream).ReadToEndAsync().await()
            respond(context, 200, "echo ${request.HttpMethod} type=${request.ContentType} body=$body")
        }
        "/secure" -> {
            val auth = request.Headers.Get("Authorization")
            if (auth == "Bearer token-1") {
                respond(context, 200, "welcome")
            } else {
                context.Response.AddHeader("WWW-Authenticate", "Bearer realm=\"quay\"")
                respond(context, 401, "unauthorized")
            }
        }
        "/slow" -> {
            delay(5_000)
            respond(context, 200, "too late")
        }
        else -> respond(context, 404, "not found")
    }
}

private var failures = 0

private fun check(name: String, ok: Boolean, detail: Any?) {
    println("${if (ok) "PASS" else "FAIL"} $name: $detail")
    if (!ok) failures++
}

fun main() = runBlocking {
    val port = freePort()
    val base = "http://127.0.0.1:$port"
    val listener = HttpListener()
    listener.Prefixes.Add("$base/")
    listener.Start()
    val server = launch(Dispatchers.Default) {
        while (isActive) {
            val context = try { listener.GetContextAsync().await() } catch (_: Throwable) { break }
            launch { try { handle(context) } catch (_: Throwable) { } }
        }
    }

    val logLines = ArrayList<String>()
    val client = HttpClient(Dotnet) {
        install(Logging) {
            level = LogLevel.INFO
            logger = object : Logger {
                override fun log(message: String) { synchronized(logLines) { logLines += message } }
            }
        }
        install(Auth) {
            bearer { loadTokens { BearerTokens("token-1", "refresh-1") } }
        }
        install(HttpTimeout)
    }

    val hello = client.get("$base/hello")
    check("GET status", hello.status == HttpStatusCode.OK, hello.status)
    check("GET body", hello.bodyAsText() == "hello from HttpListener", hello.bodyAsText())

    val json = client.get("$base/json")
    check("GET content type", json.contentType()?.match(ContentType.Application.Json) == true, json.contentType())
    check("GET json text", json.bodyAsText() == """{"name":"quay","episodes":3}""", json.bodyAsText())

    val echo = client.post("$base/echo") {
        contentType(ContentType.Text.Plain)
        setBody("ping")
    }
    check("POST", echo.bodyAsText() == "echo POST type=text/plain; charset=UTF-8 body=ping", echo.bodyAsText())

    val secure = client.get("$base/secure")
    check("Auth bearer", secure.status == HttpStatusCode.OK && secure.bodyAsText() == "welcome", "${secure.status} ${secure.bodyAsText()}")

    val timeout = runCatching {
        client.get("$base/slow") { timeout { requestTimeoutMillis = 300 } }
    }.exceptionOrNull()
    check("HttpTimeout", timeout is HttpRequestTimeoutException, timeout)

    check("Logging", logLines.any { it.contains("/hello") }, logLines.take(3))

    client.close()
    server.cancel()
    listener.Stop()
    println(if (failures == 0) "ALL PASSED" else "$failures FAILED")
    if (failures != 0) System.Environment.Exit(1)
}
