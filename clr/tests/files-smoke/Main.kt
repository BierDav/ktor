import asserts.*
import kotlinx.io.*
import kotlinx.io.files.*

private val fs = SystemFileSystem

private fun write(path: Path, text: String, append: Boolean = false) = fs.sink(path, append).buffered().use { it.writeString(text) }
private fun read(path: Path): String = fs.source(path).buffered().use { it.readString() }
private fun names(directory: Path): Set<String> = fs.list(directory).map { it.name }.toSet()

fun main() {
    kotlinx.io.files.runUpstreamTests()

    val root = Path(tempFileName())
    fs.createDirectories(root)

    test("download: write a part file, append, replace the old file") {
        val part = Path(root, "video.mp4.part")
        val target = Path(root, "video.mp4")
        write(target, "old content that is longer")
        write(part, "first ")
        write(part, "second", append = true)
        fs.atomicMove(part, target)
        assertEquals("first second", read(target))
        assertFalse(fs.exists(part))
        assertEquals(12L, fs.metadataOrNull(target)!!.size)
    }
    test("move to a missing directory fails and keeps the source") {
        val source = Path(root, "keep")
        write(source, "kept")
        assertFailsWith<IOException> { fs.atomicMove(source, Path(root, "missing", "keep")) }
        assertEquals("kept", read(source))
    }
    test("move to another file system fails and keeps the source") {
        val shm = Path("/dev/shm")
        if (fs.exists(shm)) {
            for (existing in listOf(false, true)) {
                val source = Path(root, "cross")
                val target = Path(shm, "files-smoke-cross-${System.Environment.ProcessId}")
                write(source, "crossing")
                if (existing) write(target, "other")
                try {
                    assertFailsWith<IOException> { fs.atomicMove(source, target) }
                    assertEquals("crossing", read(source))
                    assertEquals(existing, fs.exists(target))
                } finally {
                    fs.delete(target, mustExist = false)
                }
            }
        } else {
            println("skipped: no /dev/shm")
        }
    }
    test("missing files") {
        val missing = Path(root, "none")
        assertFalse(fs.exists(missing))
        assertNull(fs.metadataOrNull(missing))
        assertTrue(failureOf { fs.source(missing) } is FileNotFoundException)
        assertTrue(failureOf { fs.source(missing) } is IOException)
        assertFailsWith<IOException> { fs.sink(Path(missing, "child")) }
        assertFailsWith<FileNotFoundException> { fs.source(Path(missing, "child")) }
        fs.delete(missing, mustExist = false)
    }
    test("a file where a directory should be") {
        val file = Path(root, "file")
        write(file, "x")
        assertFailsWith<IOException> { fs.createDirectories(Path(file, "a", "b")) }
        assertFailsWith<IOException> { fs.sink(Path(file, "a")) }
    }
    test("non-ASCII names") {
        val directory = Path(root, "Käse und Späße", "日本語", "😀 emoji")
        fs.createDirectories(directory)
        val wanted = listOf("ß.txt", "Folge 1 – „Anfang“.mkv", "Привет", "한국어 파일", "a b\tc")
        for (name in wanted) write(Path(directory, name), name)
        assertEquals(wanted.toSet(), names(directory))
        for (path in fs.list(directory)) assertEquals(path.name, read(path))
        fs.atomicMove(Path(directory, wanted[0]), Path(directory, "Äpfel"))
        assertEquals("ß.txt", read(Path(directory, "Äpfel")))
        assertEquals("😀 emoji", fs.resolve(directory).name)
        assertEquals("日本語", fs.resolve(directory).parent!!.name)
    }
    test("20 MB in many writes") {
        val file = Path(root, "large")
        val chunk = ByteArray(65_521) { (it * 31).toByte() }
        fs.sink(file).buffered().use { sink -> repeat(320) { sink.write(chunk) } }
        assertEquals(320L * chunk.size, fs.metadataOrNull(file)!!.size)
        var chunks = 0
        fs.source(file).buffered().use { source ->
            while (!source.exhausted()) {
                assertArrayEquals(chunk, source.readByteArray(chunk.size))
                chunks++
            }
        }
        assertEquals(320, chunks)
        val copy = Path(root, "copy")
        fs.source(file).buffered().use { source -> fs.sink(copy).buffered().use { it.transferFrom(source) } }
        assertEquals(320L * chunk.size, fs.metadataOrNull(copy)!!.size)
    }
    test("data is in the file after flush") {
        val file = Path(root, "flushed")
        val sink = fs.sink(file).buffered()
        sink.writeString("visible")
        sink.flush()
        assertEquals("visible", read(file))
        sink.close()
    }
    if (!System.OperatingSystem.IsWindows()) {
        test("symbolic links") {
            val real = Path(root, "real", "inner")
            fs.createDirectories(real)
            write(Path(real, "file"), "linked")
            System.IO.File.CreateSymbolicLink(Path(root, "link").toString(), Path("real", ".", "inner").toString())
            System.IO.File.CreateSymbolicLink(Path(root, "absolute").toString(), Path(root, "link").toString())
            System.IO.File.CreateSymbolicLink(Path(root, "dangling").toString(), "nowhere")
            assertEquals("linked", read(Path(root, "absolute", "file")))
            assertEquals(Path(fs.resolve(real), "file"), fs.resolve(Path(root, "absolute", "file")))
            // As in realpath(3), ".." leaves the directory the link points to.
            assertEquals(fs.resolve(Path(root, "real")), fs.resolve(Path(root, "link", "..")))
            System.IO.File.CreateSymbolicLink(Path(root, "file-link").toString(), Path(real, "file").toString())
            assertEquals(6L, fs.metadataOrNull(Path(root, "file-link"))!!.size)
            assertFalse(fs.exists(Path(root, "dangling")))
            assertNull(fs.metadataOrNull(Path(root, "dangling")))
            assertFailsWith<FileNotFoundException> { fs.resolve(Path(root, "dangling")) }
            fs.delete(Path(root, "absolute"))
            assertEquals("linked", read(Path(real, "file")))
        }
    }
    test("paths") {
        assertEquals("a/b", Path("a/b//").toString())
        assertEquals("a", Path("a//b").parent.toString())
        assertEquals("/", Path("/a").parent.toString())
        assertEquals("b.txt", Path("/a//b.txt/").name)
        assertEquals(Path("/a/b"), Path(Path("/a"), "b"))
        assertEquals(1, setOf(Path("/a/b"), Path("/a", "b"), Path("/a/b/")).size)
    }

    System.IO.Directory.Delete(root.toString(), true)
    println("$passed passed, $failed failed")
    println(if (failed == 0) "FILES SMOKE PASSED" else "FILES SMOKE FAILED")
    if (failed != 0) System.Environment.Exit(1)
}
