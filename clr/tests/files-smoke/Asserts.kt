package asserts

import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.contracts.contract

var passed = 0
var failed = 0

fun test(name: String, block: () -> Unit) {
    try {
        block()
        passed++
        println("PASS $name")
    } catch (cause: Throwable) {
        failed++
        println("FAIL $name: ${cause.stackTraceToString()}")
    }
}

fun fail(message: String): Nothing = throw AssertionError(message)
fun assertTrue(actual: Boolean, message: String? = null) { if (!actual) fail(message ?: "expected true") }
fun assertFalse(actual: Boolean, message: String? = null) { if (actual) fail(message ?: "expected false") }
fun <T> assertEquals(expected: T, actual: T, message: String? = null) {
    if (expected != actual) fail("${message ?: "not equal"}: expected <$expected> but was <$actual>")
}
fun <T> assertNotEquals(illegal: T, actual: T) { if (illegal == actual) fail("unexpected <$actual>") }
fun assertNull(actual: Any?) { if (actual != null) fail("expected null but was <$actual>") }
fun assertNotNull(actual: Any?) {
    contract { returns() implies (actual != null) }
    if (actual == null) fail("expected a value")
}
fun assertArrayEquals(expected: ByteArray, actual: ByteArray) { if (!expected.contentEquals(actual)) fail("other bytes") }

inline fun <reified T : Throwable> assertFailsWith(message: String? = null, block: () -> Unit): T {
    val cause = failureOf(block)
    if (cause is T) return cause
    fail("${message ?: "wrong failure"}: ${cause?.stackTraceToString() ?: "none"}")
}

inline fun failureOf(block: () -> Unit): Throwable? {
    try {
        block()
    } catch (cause: Throwable) {
        return cause
    }
    return null
}

private var files = 0
fun tempFileName(): String = Path(SystemTemporaryDirectory, "files-smoke-${System.Environment.ProcessId}-${files++}").toString()
fun Char.repeat(count: Int): String = toString().repeat(count)
