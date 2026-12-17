# ktor client on the CLR (DotKt)

Builds ktor 3.6.2's client stack to .NET IL with [DotKt](https://github.com/tmyt/dotkt), following
the `tmyt/dotktx.compose` porting pattern: upstream common sources compiled unchanged from this
repository (`../ktor-*/common/src`) through `DotKt.Sdk.Mpp`, plus CLR actuals in `src/<Module>/clrMain`.

| Project | Assembly / package | Upstream | Status |
|---|---|---|---|
| `src/KotlinxIoBytestring` | `DotKtX.Kotlinx.Io.Bytestring` | kotlinx-io-bytestring 0.9.3 | builds |
| `src/KotlinxIo` | `DotKtX.Kotlinx.Io` | kotlinx-io-core 0.9.3 (no `kotlinx.io.files`) | builds |
| `src/KtorIo` | `DotKtX.Io.Ktor.Utils.Io` | ktor-io | builds, channels run |
| `src/KtorClientDotnet` | `DotKtX.Io.Ktor.Client.Engine.Dotnet.Transport` | new: HttpClient transport | builds, GET passes |
| `src/KtorUtils` | `DotKtX.Io.Ktor.Util` | ktor-utils | not yet compiling |
| `src/KtorHttp`, `KtorHttpCio`, `KtorEvents`, `KtorWebsockets`, `KtorSerialization`, `KtorWebsocketSerialization`, `KtorSse` | `DotKtX.Io.Ktor.*` | ktor-http, -http-cio, -events, -websockets, -serialization, -websocket-serialization, -sse | not yet compiling |
| `src/KtorClientCore`, `KtorClientContentNegotiation`, `KtorClientAuth`, `KtorClientLogging` | `DotKtX.Io.Ktor.Client*` | client core and plugins | not yet compiling |
| `src/KtorClientDotnetEngine` | `DotKtX.Io.Ktor.Client.Engine.Dotnet` | new: `HttpClient(Dotnet)` | not yet compiling |

Upstream ktor sources carry a few `// DotKt:` workarounds (ktor-io `ByteChannel.kt`,
`ByteReadChannelOperations.kt`); they keep the same behaviour on the other platforms.

kotlinx-io is not on the DotKt feed, so it is built here from upstream sources fetched by
`scripts/fetch-deps.sh` (tag 0.9.3).

Build: `clr/scripts/build.sh` (needs the .NET 10 SDK). CI: `.github/workflows/clr.yml`, which publishes
the packages to the rolling prerelease `ci-clr-dotkt` (versions end in `-bierdav.<run number>`).

Notes on DotKt limits found while porting: `docs/clr-notes.md`.
