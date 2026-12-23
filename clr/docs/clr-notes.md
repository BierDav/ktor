# Notes from porting ktor's client to the CLR with DotKt 0.9.41

## The engine

`HttpClient { }` needs no engine argument. Kotlin/Native finds engines through an `@EagerInitialization` hook and the
JVM through ServiceLoader; the CLR has neither. So the engine `Dotnet` (over `System.Net.Http.HttpClient`) is part of
the ktor-client-core assembly, and `HttpClient { }` refers to it directly when nothing is registered in `engines`.
A direct reference survives trimming and NativeAOT. JSON is solved the same way: ktor-serialization-kotlinx and its
`-json` module are one assembly, whose `providers` list names the JSON provider.

- Redirects and cookies are off in the `SocketsHttpHandler`, because ktor's plugins handle them.
- The request timeout is `HttpTimeout`'s own: it cancels the call. The connect timeout is
  `SocketsHttpHandler.ConnectTimeout`, with one `HttpClient` per value. The socket timeout limits each wait for .NET:
  sending the request up to the response headers, then every read of the body.
- Request bodies are buffered before they are sent. Streaming them needs a Kotlin subclass of `HttpContent`.
- The CLR build of `ktor-utils` uses `ContentEncodersNative.kt`. Both `GZipEncoder` and `DeflateEncoder` delegate
  to `Identity`. They pass compressed responses through unchanged. Two InnerTubeX tests in `RestrictedHttpCompressionTest`
  fail with build 6 because the caller expects decoded bytes and applies its size limit to those bytes.
- WebSockets use `ClientWebSocket`. It has no API for sending a ping, so leave `pingInterval` unset; .NET sends its
  own keep-alives. WebSocket extensions are not supported.

## Lines changed in upstream sources (marked `// DotKt:`)

DotKt 0.9.41 compiles the first five without an error and gets them wrong at run time. `scripts/find-dotkt-bugs.py`
finds these patterns in the compiler's input, and CI fails on them.

1. **`Int + Long` inside a comparison** gets the type of its left operand (`InvalidCastException`):
   `ByteChannel.awaitContent`, `ByteReadChannel.readPacket`. The wider operand goes first.
2. **A suspend call in a `try` in a loop** runs once, and later iterations reuse its result:
   `ByteReadChannel.copyToBoth`. The whole `try` moved into a suspend function. This bug was also why awaiting
   `HttpListener.GetContextAsync()` in a loop returned the first request again and again.
3. **`Long? ?: String`** prints garbage: `contentRangeHeaderValue`.
4. **`substring(start)` passed directly as a `CharSequence`**: no site in ktor today.
5. **A reference to the constructor of a private nested class** (`Slot::Read`) is emitted where the constructor is
   inaccessible (`MethodAccessException`): `ByteChannel`. A lambda works. The script does not look for this one.
6. **`suspendCancellableCoroutine` with a capturing lambda in an inline suspend function**, and a closure in a reified
   one, stop bir2cir and ilemit: `ByteChannel.sleepWhile`. The helper is neither inline nor reified.
7. **The `name` of a function reference** stops bir2cir: `StackWalkingFailedFrame`. It is a literal now.
8. **A suspend function value converted to a fun interface** stops bir2cir ("SAM conversion has no projected CLR
   delegate target"): `forEachPart`. A lambda works.
9. **A suspend lambda in the arguments of `this(...)` or `super(...)`** stops bir2cir ("Unconsumed executable
   lowering node"): `PartData`. A top-level `val` works.

10. **A reference to a suspend member of a generic class** (`::proceed`) stops bir2cir ("Unconsumed lowering fact on
    BirCallInstance"). A lambda works. Small repros of this shape compile. The failing original is
    `ktor-client-core/common/src/io/ktor/client/plugins/HttpRequestLifecycle.kt:42` at 7108e4a09.
11. **A lambda inside a lambda that a reified inline function inlines into a suspend function** stops ilemit
    ("unresolved CIR type generic parameter at index 0"). The body moved to a function. Small repros compile here too.
    The failing original is `ktor-client-core/common/src/io/ktor/client/plugins/websocket/builders.kt:49` at 7108e4a09
    (`invokeOnClose { }` inside `body<DefaultClientWebSocketSession, Unit> { }`).
12. **A class that implements `MutableMap.MutableEntry<String, V>`**, one type argument fixed and one generic, does not
    load ("Method 'get_key' ... does not have an implementation"): `CaseInsensitiveMap`. Generic in both, it works; so
    does the read-only `Map.Entry<String, V>`.
13. **`for (entry in ...)` over .NET `KeyValuePair`s** stops ilemit ("matched 0 compile references"): the engine's
    response headers use `GetEnumerator()`.
14. **A companion whose initializer calls a function that reads the companion** gets `null` there
    (`TypeInitializationException`): `HttpStatusCode.allStatusCodes`. On the JVM the fields are static, so it works. The
    function takes the companion as its receiver now.
15. **`Any::class.serializer()`** returns the serializer of `Nothing` instead of failing (DotKtX.Serialization 0.1.0). So
    `setBody(x)` with `x: Any`, as generated clients do it, never got to `guessSerializer`, which looks at the object's
    class. `serializerForTypeInfo` now fails for `Any` as on the JVM.
16. **`Boolean` as text** is .NET's `True` and `False`, in `toString()` and in templates, and `2.0` becomes `2`. Request
    parameters, headers and form fields convert booleans themselves (`toText`). Logs and other text are unchanged.
17. **`for (x in f { ... })` over an array** that a generic inline function returns stops bir2cir ("Field has no
    value"): `SystemFileSystem.list`. The array comes from a function of its own.
18. **A class that implements `Appendable`** does not load: `Appendable` is the sealed class `System.Text.StringBuilder`.
    Passing such a class as an `Appendable` compiles to invalid code. This broke the whole HTTP/1 parser of ktor-http-cio,
    which multipart responses use.
19. **`dst.writeString(charSequence, from, to)`** calls the overload for `String` with whatever the `CharSequence` is.
20. **`runCatching { return x }.getOrDefault(y)`** has the type `Result<Nothing>` and becomes an invalid method call
    (`etagMatches`, used by `HttpCache`).
21. **`map?.get(k)` and other `?.` calls that return a nullable number or Boolean from generic code** give a wrong value.
    `val r: Long? = map?.get(k)` is wrong, too. `if (map == null) null else map.get(k)` works. No site in ktor.
22. **An expression that can leave a `for` loop runs once, before the loop**, in a suspend function that suspends and in
    any suspend lambda. It needs a `for` over an `IntRange`, `downTo` or an array, or `repeat`, without a suspend call in
    its body, and an expression such as `x ?: return`, `x!!`, `x ?: error("")`, `require(..)`, an exhaustive `when` used
    as a value, or `run { if (c) return@run a; b }`. If it uses the loop variable, the build fails. Separate statements
    (`if (x == null) return`), `while` and `for` over a `List` are right. No site in ktor.
23. **The same expressions run before the operands to their left**, also without a loop: `f(a(), b() ?: return)` calls
    `b()` first, and so does a suspend call. Reported as `look`, because it only matters if the order does. The sites in
    ktor only read properties or create an independent object first.
24. **`===` and `!==` on nullable enums, numbers, Booleans and Chars** are wrong: two different entries count as identical,
    and an entry is not identical to itself if only one side is nullable. An enum compared with an `Any` or a generic `T`
    is never identical. `==` is right. Enums with constructor parameters, members or interfaces are not affected. No site
    in ktor; `SingleInstancePool` and `CopyOnWriteHashMap` compare a generic value and are reported as `look`, but hold
    objects, not enums. For the same reason `compareAndSet` on an `AtomicReference` or `AtomicRef` that holds such an enum,
    a number or a Boolean always fails, and `update` never ends. No site in ktor either.
25. **A local function loses its write to a `var` of the function around it** when it is called with a suspend call in an
    argument or the receiver: `add(fetch())`. `val x = fetch(); add(x)` and lambdas are right. No site in ktor:
    `appendOrBuffer`, `bufferBytes` and `put` have this shape, but their arguments never suspend.

`scripts/find-dotkt-bugs.py` also finds 22 to 25, which ILVerify cannot see. `scripts/check-il.py` runs ILVerify over the
packages. It finds 3, 8 and 18 to 21, and CI fails on any finding.
`scripts/load-types.cs` loads every type and runs every static initializer first in a context of its own. It finds 18 and
objects that read themselves while they are created, which DotKt gets wrong (`TypeInitializationException`).

To see 10 and 11 at 7108e4a09, first apply the later fixes for `PartData` (9); ktor-http does not compile before that.

Replaced for the CLR instead: ktor-utils' `StackTraceRecover.kt` (`commonShim`), because it calls an internal function
of kotlinx.coroutines, which another assembly cannot see.

Left out: `jsonIo` (no port of kotlinx-serialization-json-io) and the converter's OpenAPI schemas (for servers).

Fixed since 0.9.37, so these workarounds are gone: the missing-return error in kotlinx-io, and `callsInPlace` contracts
across assemblies (`ByteReadChannel.read`).

## kotlinx.io.files

`FileSystemClr.kt` works on `System.IO`. Where .NET differs from the JVM and native:

- .NET's `IOException` is not kotlinx.io's, so every call is translated.
- `File.Move` copies between file systems. `atomicMove` uses `File.Replace` and `Directory.Move`, which only rename, and
  throws `IOException` there, as on native.
- `File.Exists` is true for a link to nothing, and `FileInfo.Length` is that of the link: both follow the link here.
- .NET resolves only the last component of a path, so `resolve` follows the links itself.

## NativeAOT

The client test runs as a NativeAOT executable in CI (linux-x64, .NET 11; the ilc of .NET 10 crashes on
DotKtX.Coroutines). The default engine needs nothing extra. An app that uses the client with JSON must

1. run AotRoots (BierDav/dotktx.compose.tizen, branch `clr/aot`, `samples/kotlin-hello/AotRoots`) over the directory with
   all Kotlin assemblies, and name the assembly with the model classes: `AotRoots <directory> roots.rd.xml MyModels`.
   Without the name, an enum as a type argument (`body<Page<Status>>()`) fails with "missing native code";
2. pass its output to ilc: `<RdXmlFile Include="roots.rd.xml" />`;
3. keep these assemblies whole:
   `<TrimmerRootAssembly Include="MyModels;DotKt.Stdlib;DotKtX.Serialization.Core;DotKtX.Serialization.Json" />`.
   Without `DotKt.Stdlib`, looking up `String` or `Int` by class fails with a `NullReferenceException`, for example for a
   `Map` sent as `Any`.

DotKt closes generic code at run time where a value has a star-projected or `out` type. NativeAOT lacks that code unless
something roots it. Two helpers of DotKt.Stdlib do it; search an assembly's metadata for their names:

- `starProjectionConstruct` creates an object of a generic class. AotRoots covers it from 9c15b8bb on
  (BierDav/dotktx.compose.tizen#12), not before. No ktor, coil, koin, haze or MaterialKolor assembly calls it (build 5); some
  of Compose, coroutines and serialization do.
- `starProjectionInvokeCapturedHelper` calls a generic method. AotRoots covers it. Callers: `serializerForTypeInfo` and
  `guessSerializer` (ktor's JSON), `TypeInfo.serializer` (ktor-utils), `FileMetadata.extra` (Okio) and
  `HazeEffectLifecycleScopeImpl.localsChanged` (haze).

## Interop facts used

- `kotlin.ByteArray` is `System.SByte[]`; .NET `byte[]` is `UByteArray`. `asUByteArray()` shares storage.
  Where .NET wants a `T[]` with `T` = `byte`, cast on: `asUByteArray() as Any as Array<UByte>`.
- `Task`/`Task<T>` are awaited with `.await()`; enums convert with `System.Convert.ToInt32(e as Any)` and back with
  `System.Enum.ToObject`.
- `invokeOnCompletion` runs only once a job has finished. To cancel a pending .NET call, use `onCancelling = true`.
- DotKt's stdlib has no global `synchronized`; ktor-io's `io.ktor.utils.io.locks.synchronized` works.
- `HttpClient` answers a connect timeout and a cancellation alike, with `OperationCanceledException`. The state of our
  own `CancellationTokenSource` tells them apart.
- kotlinx-io is not on the DotKt feed; `src/KotlinxIo*` build it from upstream 0.9.3.
  Its sources need `-Xreturn-value-checker=check`. Segment pooling is off (as on wasm).
- ktor-io: locks on `System.Threading.Monitor` (atomicfu's CLR `SynchronizedObject` has no `lock()`),
  `DefaultPool` from ktor's posix sources, charsets UTF-8/ISO-8859-1 in Kotlin plus `System.Text.Encoding`.
- ktor's `Platform` has no CLR case; `PlatformUtils.platform` reports `Platform.Native`.
- The managed `HttpListener` on Unix sends chunk framing that `HttpClient` rejects after `FlushAsync`; the test server
  sets `ContentLength64`.
- `kotlinx.coroutines.CancellationException` and `kotlin.coroutines.cancellation.CancellationException` are reported as
  ambiguous when both come from star imports; import one explicitly.
