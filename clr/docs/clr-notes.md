# Notes from porting ktor's client to the CLR with DotKt 0.9.37

- kotlinx-io is not on the DotKt feed; `src/KotlinxIo*` build it from upstream 0.9.3 sources
  (`kotlinx.io.files` left out: it needs a file-system actual). Its sources need
  `-Xreturn-value-checker=check` (they use `@IgnorableReturnValue`).
- `kotlin.ByteArray` is `System.SByte[]` on the CLR; .NET `byte[]` parameters take a `UByteArray`.
  `ByteArray.asUByteArray()` shares the storage, so buffers pass to `Stream.ReadAsync` without copying.
- `Task`/`Task<T>` are awaited with `.await()` from suspend code.
- ktor-io actuals: locks and `DefaultPool` come unchanged from ktor's posix sources (atomicfu locks);
  `JvmSerializable`, `DEVELOPMENT_MODE` and `bits/ByteOrder` from its web sources; charsets use
  Kotlin UTF-8/ISO-8859-1 and fall back to `System.Text.Encoding` for other names.
- Segment pooling in kotlinx-io is off on the CLR (as on wasm) until a thread-safe pool is written.
