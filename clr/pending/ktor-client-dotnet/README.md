# ktor-client-dotnet engine glue (not built yet)

`DotnetEngine.kt` is the `HttpClientEngine` over `DotnetHttpTransport`
(`src/KtorClientDotnet`). It needs ktor-client-core, which needs ktor-utils/ktor-http, which need
kotlinx-serialization-core on the CLR (workstream kotlinx-serialization). Move it into
`src/KtorClientDotnet/clrMain/kotlin/io/ktor/client/engine/dotnet/` once `src/KtorClientCore` builds.
