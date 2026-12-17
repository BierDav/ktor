/*
 * Copyright 2017-2024 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENCE file.
 */
package kotlinx.io

// Same shape as kotlinx-io's wasm/native actuals.
public actual open class IOException : Exception {
    public actual constructor() : super()
    public actual constructor(message: String?) : super(message)
    public actual constructor(cause: Throwable?) : super(cause)
    public actual constructor(message: String?, cause: Throwable?) : super(message, cause)
}

public actual open class EOFException : IOException {
    public actual constructor() : super()
    public actual constructor(message: String?) : super(message)
    public constructor(message: String?, cause: Throwable?) : super(message, cause)
}

public actual val SystemLineSeparator: String = System.Environment.NewLine

internal actual val isWindows: Boolean = System.OperatingSystem.IsWindows()

public actual interface RawSink : AutoCloseable {
    public actual fun write(source: Buffer, byteCount: Long)
    public actual fun flush()
    actual override fun close()
}

// No pooling: segments are plain GC objects (as on wasm). A thread-safe pool can come later.
internal actual object SegmentPool {
    actual val MAX_SIZE: Int = 0
    actual val byteCount: Int = 0
    actual fun take(): Segment = Segment.new()
    actual fun recycle(segment: Segment) {
    }
    actual fun tracker(): SegmentCopyTracker = AlwaysSharedCopyTracker
}

internal actual fun Short.reverseBytes(): Short = reverseBytesCommon()
internal actual fun Int.reverseBytes(): Int = reverseBytesCommon()
internal actual fun Long.reverseBytes(): Long = reverseBytesCommon()
