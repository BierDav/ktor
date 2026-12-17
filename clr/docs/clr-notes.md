# Notes from porting ktor's client to the CLR with DotKt 0.9.37

## State (2026-12-17)

Verified locally with `dotnet build`/`dotnet run` (.NET 10, macOS arm64):
- `KotlinxIoBytestring`, `KotlinxIo`, `KtorIo`, `KtorClientDotnet` (transport) build.
- `tests/dotnet-http-smoke`: ktor-io channels (fixed and `writer {}`) pass; GET through
  `DotnetHttpTransport` against a local `System.Net.HttpListener` passes (status, body streamed into a
  `ByteReadChannel`, response and content headers). The next request (POST) stalls before the
  HttpListener sees it: either the second `GetContextAsync().await()` in the server loop or the
  client's `SendAsync` on the reused connection never completes (not diagnosed yet).
  **Wave 2 finding (w2-ktor-post, local run, not fixed):** the POST never stalls in the client.
  The server's accept loop
  `while (isActive) { val ctx = listener.GetContextAsync().await(); launch { handle(ctx) } }`
  gets the *same* `GET /hello` context again and again (1003 "accepted GET /hello" lines before the
  client failed; with `response.KeepAlive = false` 6,206,788 in 150 s). Every re-delivery writes
  another body into the one connection, so the client fails with "Received an invalid status line:
  'hello from HttpListenerhello from HttpListener…HTTP/1.1 200 OK'" (this run failed the GET too;
  wave 1 apparently got the first GET through before the flood). Since keep-alive off changes
  nothing, the suspect is `GetContextAsync().await()` resuming immediately with a stale result in a
  loop: DotKtX.Coroutines `Task<T>.await()` on a second `Task<HttpListenerContext>`, or DotKt
  reusing a suspend-loop local/state slot. Next step: a 10-line repro calling
  `GetContextAsync()` twice and comparing `ReferenceEquals`/`Task.Id`, then the same loop with
  `GetContextAsync().Result` on a thread (no `await`) to put the bug in DotKtX.Coroutines or kotc.
  Local repro: `scripts/fetch-deps.sh` (needs only its kotlinx-io clone; its `gh release download`
  fails while the API is rate limited), then `dotnet run -c Release` in tests/dotnet-http-smoke.
- Not yet compiled: ktor-utils and everything above it (projects exist; CI builds them and writes
  per-project errors to the job summary and to `clr-build-summary.md` on the `ci-clr-dotkt` release).

## DotKt 0.9.37 bugs hit (with workarounds in upstream sources, marked `// DotKt:`)

1. **Missing-return false positive** after an inline call whose lambdas always return non-locally
   (kotlinx-io `Buffer.indexOf(ByteString)`; patch `patches/kotlinx-io-0.9.3.patch`). Repro:
   ```kotlin
   inline fun <T> twice(block: () -> T): T { block(); return block() }
   fun f(): Long { twice { return 1L } }   // kotc: "missing return statement"
   ```
2. **`callsInPlace` contracts are lost across CLR assemblies**: definite assignment inside
   `UnsafeBufferOperations.readFromHead { }` (kotlinx-io, other assembly) fails with
   "variable 'result' must be initialized" (`ByteReadChannel.read`).
3. **bir2cir cannot splice `suspendCancellableCoroutine`** when called with a capturing lambda inside an
   inline suspend function (`inline splice: ... lambda param '__inls11$block' in a non-invoke position ...
   MC:stray-local`). Workaround: call it from a non-inline helper.
4. **ilemit: "unresolved CIR type generic parameter at index 1"** for a closure created inside a
   reified inline suspend function inlined into a state machine (`ByteChannel.sleepWhile`).
   Workaround: make the helper non-inline and non-reified.
5. **Wrong code for a mixed Int/Long comparison in a captured closure**:
   `{ intProp + longProp < capturedIntParam }` throws `InvalidCastException: Int64 to Int32` at run time
   (`ByteChannel.awaitContent`). Workaround: convert to Long outside the closure.
6. **Constructor reference to a private nested class** (`Slot::Read`) is emitted as a top-level
   synthetic method that cannot access the private constructor (`MethodAccessException`).
   Workaround: a lambda `{ Slot.Read(it) }`.
7. `kotlinx.coroutines.CancellationException` and `kotlin.coroutines.cancellation.CancellationException`
   are reported as ambiguous when both are imported via star imports; import one explicitly.
8. `IEnumerator<T>.MoveNext()` is not visible (inherited from non-generic `IEnumerator`); iterate .NET
   `IEnumerable<T>` with Kotlin `for` instead.

## Interop facts used

- `kotlin.ByteArray` is `System.SByte[]`; .NET `byte[]` is `UByteArray`. `asUByteArray()` shares storage.
- `Task`/`Task<T>` are awaited with `.await()`; enums convert with `System.Convert.ToInt32(e as Any)`.
- kotlinx-io is not on the DotKt feed; `src/KotlinxIo*` build it from upstream 0.9.3 (`kotlinx.io.files`
  left out). Its sources need `-Xreturn-value-checker=check`. Segment pooling is off (as on wasm).
- ktor-io: locks on `System.Threading.Monitor` (atomicfu's CLR `SynchronizedObject` has no `lock()`),
  `DefaultPool` from ktor's posix sources, charsets UTF-8/ISO-8859-1 in Kotlin plus `System.Text.Encoding`.
- ktor's `Platform` has no CLR case; `PlatformUtils.platform` reports `Platform.Native`.
- The managed `HttpListener` on Unix sends chunk framing that `HttpClient` rejects after `FlushAsync`;
  the smoke server sets `ContentLength64`.
