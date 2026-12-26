# ktor client on the CLR (DotKt)

Builds the Ktor 3.7.0-SNAPSHOT client from this checkout to .NET IL with [DotKt](https://github.com/tmyt/dotkt) 0.9.42-bierdav.6, following the
`tmyt/dotktx.compose` porting pattern: upstream common sources from this repository (`../ktor-*/common/src`) through
`DotKt.Sdk.Mpp`, plus CLR actuals in `src/<Module>/clrMain`. Upstream lines that DotKt cannot compile correctly are
changed and marked `// DotKt:`; the changes keep the same behaviour elsewhere.

| Project | Assembly and package | Upstream |
|---|---|---|
| `src/KotlinxIoBytestring`, `src/KotlinxIo` | `DotKtX.Kotlinx.Io.Bytestring`, `DotKtX.Kotlinx.Io` | kotlinx-io 0.9.3; `kotlinx.io.files` works on `System.IO` |
| `src/KtorIo`, `KtorUtils` | `DotKtX.Io.Ktor.Utils.Io`, `DotKtX.Io.Ktor.Util` | ktor-io, ktor-utils |
| `src/KtorHttp`, `KtorHttpCio`, `KtorEvents`, `KtorSse`, `KtorWebsockets`, `KtorSerialization`, `KtorWebsocketSerialization` | `DotKtX.Io.Ktor.*` | the modules of the same name |
| `src/KtorSerializationKotlinxJson` | `DotKtX.Io.Ktor.Serialization.Kotlinx.Json` | ktor-serialization-kotlinx and its `-json` module |
| `src/KtorClientCore` | `DotKtX.Io.Ktor.Client` | ktor-client-core, with the engine `Dotnet` over `System.Net.Http.HttpClient` |
| `src/KtorClientContentNegotiation`, `KtorClientAuth`, `KtorClientLogging` | `DotKtX.Io.Ktor.Client.*` | the client plugins |

`HttpClient { }` uses the engine `Dotnet` without further setup; `HttpClient(Dotnet) { engine { … } }` configures it.
JSON needs the `DotKtX.Serialization.Json` package, which the serialization module brings along.

Memory:

- **Request bodies are buffered**: the engine collects the whole body before it sends it. That is fine for JSON, but not
  for uploading large files.
- **Response bodies are streamed** when the request is made with `prepareGet(...).execute { it.bodyAsChannel() }`: the
  engine reads on only when the reader has taken the data. `client.get(...)` keeps the whole body in memory, as on every
  platform.

- Build: `scripts/build.sh` (.NET 10 SDK, Java 21). It fetches the kotlinx-io sources and fails on code that DotKt is
  known to miscompile (`scripts/find-dotkt-bugs.py`).
- Test: `scripts/smoke.sh`. `tests/ktor-client-smoke` runs the client against a local `HttpListener`;
  `tests/files-smoke` runs kotlinx-io's own file tests and more on real files.
- NativeAOT: `scripts/aot-smoke.sh` runs the same test as a native executable (.NET 11 SDK).
- CI: `.github/workflows/clr.yml` publishes the packages to the rolling prerelease `ci-clr-dotkt`; versions end in
  `-bierdav.<run number>`.

DotKt's limits and other findings: `docs/clr-notes.md`.
