/*
 * Copyright 2017-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENCE file.
 */
package kotlinx.io.files

import kotlinx.io.*
import kotlinx.io.unsafe.UnsafeBufferOperations
import System.IO.Directory as ClrDirectory
import System.IO.File as ClrFile
import System.IO.FileAccess
import System.IO.FileInfo
import System.IO.FileMode
import System.IO.FileShare
import System.IO.FileStream

/** kotlinx.io.files over System.IO. Its exceptions become kotlinx.io's, which are not related to .NET's IOException. */
public actual val SystemFileSystem: FileSystem = object : SystemFileSystemImpl() {
    override fun exists(path: Path): Boolean = isFile(path) || ClrDirectory.Exists(path.path)

    override fun delete(path: Path, mustExist: Boolean) {
        when {
            isFile(path) -> io("delete", path) { ClrFile.Delete(path.path) }
            // Not recursive, so this fails on a directory that is not empty.
            ClrDirectory.Exists(path.path) -> io("delete", path) { ClrDirectory.Delete(path.path) }
            mustExist -> throw FileNotFoundException("File does not exist: $path")
        }
    }

    override fun createDirectories(path: Path, mustCreate: Boolean) {
        if (exists(path)) {
            if (mustCreate) throw IOException("Path already exists: $path")
            if (isFile(path)) throw IOException("Path already exists and it's a file: $path")
            return
        }
        io("create", path) { ClrDirectory.CreateDirectory(path.path) }
    }

    /**
     * File.Move would copy the file when the paths are on different file systems, which is not atomic. File.Replace and
     * Directory.Move only rename, and fail there instead. Between them they cover an existing and a missing destination.
     */
    override fun atomicMove(source: Path, destination: Path) {
        if (!exists(source)) throw FileNotFoundException("Source does not exist: $source")
        io("move", source) {
            if (isFile(source) && isFile(destination)) {
                ClrFile.Replace(source.path, destination.path, null)
            } else {
                ClrDirectory.Move(source.path, destination.path)
            }
        }
    }

    override fun source(path: Path): RawSource {
        if (!exists(path)) throw FileNotFoundException("File does not exist: $path")
        return FileSource(path, open(path, FileMode.Open, FileAccess.Read))
    }

    override fun sink(path: Path, append: Boolean): RawSink =
        FileSink(path, open(path, if (append) FileMode.Append else FileMode.Create, FileAccess.Write))

    /** Devices and pipes count as regular files here, because .NET does not tell them apart. */
    override fun metadataOrNull(path: Path): FileMetadata? = when {
        isFile(path) -> FileMetadata(isRegularFile = true, isDirectory = false, size = sizeOf(path))
        ClrDirectory.Exists(path.path) -> FileMetadata(isRegularFile = false, isDirectory = true, size = -1L)
        else -> null
    }

    override fun resolve(path: Path): Path {
        if (!exists(path)) throw FileNotFoundException("File does not exist: $path")
        return io("resolve", path) { Path(realPath(path.path)) }
    }

    override fun list(directory: Path): Collection<Path> {
        if (!exists(directory)) throw FileNotFoundException("Directory does not exist: $directory")
        if (!ClrDirectory.Exists(directory.path)) throw IOException("Not a directory: $directory")
        val children = ArrayList<Path>()
        for (entry in entries(directory)) {
            children.add(Path(directory, Path(entry).name))
        }
        return children
    }
}

public actual val SystemTemporaryDirectory: Path
    get() = Path(System.IO.Path.GetTempPath())

public actual open class FileNotFoundException actual constructor(message: String?) : IOException(message)

/** Unlike File.Exists, false for a link to nothing, as on the other platforms. */
private fun isFile(path: Path): Boolean {
    if (!ClrFile.Exists(path.path)) return false
    if (FileInfo(path.path).LinkTarget == null) return true
    return try {
        ClrFile.ResolveLinkTarget(path.path, true)!!.Exists
    } catch (_: Exception) {
        false // A loop of links.
    }
}

/** FileInfo.Length of a link is the length of the link itself. */
private fun sizeOf(path: Path): Long = io("read the size of", path) {
    val file = FileInfo(path.path)
    if (file.LinkTarget == null) file.Length else FileInfo(ClrFile.ResolveLinkTarget(path.path, true)!!.FullName).Length
}

// DotKt: a function, because `for (x in io { array })` stops bir2cir ("Field has no value").
private fun entries(directory: Path): Array<String> = io("list", directory) { ClrDirectory.GetFileSystemEntries(directory.path) }

private inline fun <T> io(action: String, path: Path, block: () -> T): T =
    try {
        block()
    } catch (cause: Exception) {
        throw translate(action, path, cause)
    }

private fun translate(action: String, path: Path, cause: Exception): IOException {
    // As Any: to the compiler, kotlin.Exception and .NET's file exceptions are unrelated.
    val any: Any = cause
    return when {
        any is IOException -> any
        any is System.IO.FileNotFoundException || any is System.IO.DirectoryNotFoundException ->
            FileNotFoundException("Failed to $action $path: ${cause.message}")
        else -> IOException("Failed to $action $path: ${cause.message}", cause)
    }
}

/** Without a buffer of its own: kotlinx-io's buffered() sources and sinks have one, and flush() has nothing to do. */
private fun open(path: Path, mode: FileMode, access: FileAccess): FileStream =
    io("open", path) { FileStream(path.path, mode, access, FileShare.ReadWrite, 0) }

/** realpath(3): .NET only resolves the last component of a path. */
private fun realPath(path: String): String {
    val absolute = if (Path(path).isAbsolute) path else ClrDirectory.GetCurrentDirectory() + SystemPathSeparator + path
    val root = System.IO.Path.GetPathRoot(absolute)!!
    val pending = ArrayList<String>()
    fun push(components: String) {
        for (component in components.split(UnixPathSeparator, SystemPathSeparator).asReversed()) pending.add(component)
    }
    push(absolute.substring(root.length, absolute.length))
    var current = root
    var links = 0
    while (pending.isNotEmpty()) {
        val component = pending.removeAt(pending.size - 1)
        if (component.isEmpty() || component == ".") continue
        if (component == "..") {
            current = Path(current).parent?.path ?: current
            continue
        }
        val next = if (isSeparator(current[current.length - 1])) current + component else current + SystemPathSeparator + component
        val target = FileInfo(next).LinkTarget
        if (target == null) {
            current = next
            continue
        }
        if (++links > MAX_LINKS) throw IOException("Too many levels of symbolic links: $path")
        if (Path(target).isAbsolute) {
            current = System.IO.Path.GetPathRoot(target)!!
            push(target.substring(current.length, target.length))
        } else {
            push(target)
        }
    }
    return current
}

private const val MAX_LINKS = 40

@OptIn(UnsafeIoApi::class)
private class FileSource(private val path: Path, private val stream: FileStream) : RawSource {
    private var closed = false

    override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
        checkByteCount(byteCount)
        check(!closed) { "Source is closed." }
        if (byteCount == 0L) return 0L
        val read = UnsafeBufferOperations.writeToTail(sink, 1) { bytes, startIndex, endIndex ->
            val limit = minOf((endIndex - startIndex).toLong(), byteCount).toInt()
            io("read", path) { stream.Read(bytes.asUByteArray(), startIndex, limit) }
        }
        return if (read == 0) -1L else read.toLong()
    }

    override fun close() {
        if (closed) return
        closed = true
        io("close", path) { stream.Dispose() }
    }
}

@OptIn(UnsafeIoApi::class)
private class FileSink(private val path: Path, private val stream: FileStream) : RawSink {
    private var closed = false

    override fun write(source: Buffer, byteCount: Long) {
        require(byteCount >= 0L) { "byteCount: $byteCount" }
        require(source.size >= byteCount) { "source.size=${source.size} < byteCount=$byteCount" }
        check(!closed) { "Sink is closed." }
        var remaining = byteCount
        while (remaining > 0L) {
            val written = UnsafeBufferOperations.readFromHead(source) { bytes, startIndex, endIndex ->
                val limit = minOf((endIndex - startIndex).toLong(), remaining).toInt()
                io("write", path) { stream.Write(bytes.asUByteArray(), startIndex, limit) }
                limit
            }
            remaining -= written
        }
    }

    override fun flush() {}

    override fun close() {
        if (closed) return
        closed = true
        io("close", path) { stream.Dispose() }
    }
}
