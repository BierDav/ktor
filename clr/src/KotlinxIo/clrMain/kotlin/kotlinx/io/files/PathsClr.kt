/*
 * Copyright 2017-2026 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENCE file.
 */
package kotlinx.io.files

import kotlinx.io.*

// The same shape as kotlinx-io's native and Node.js actuals.
public actual class Path internal constructor(
    rawPath: String,
    @Suppress("UNUSED_PARAMETER") any: Any?
) {
    internal val path: String = removeTrailingSeparators(rawPath)

    public actual val parent: Path?
        get() {
            val last = lastSeparator(path)
            if (last < 0) return null
            var end = last
            while (end > 0 && isSeparator(path[end - 1])) end--
            // The root keeps its separator: "/" and "C:\".
            if (end == 0 || isWindows && end == 2 && path[1] == ':') end++
            val parent = path.substring(0, end)
            return if (parent == path) null else Path(parent)
        }

    public actual val name: String
        get() = path.substring(lastSeparator(path) + 1, path.length)

    public actual val isAbsolute: Boolean
        get() = path.isNotEmpty() && isSeparator(path[0]) ||
            isWindows && path.length > 2 && path[1] == ':' && isSeparator(path[2])

    public actual override fun toString(): String = path

    actual override fun equals(other: Any?): Boolean = other is Path && path == other.path

    actual override fun hashCode(): Int = path.hashCode()
}

public actual val SystemPathSeparator: Char = if (isWindows) WindowsPathSeparator else UnixPathSeparator

public actual fun Path(path: String): Path = Path(path, null)

internal fun isSeparator(char: Char): Boolean = char == UnixPathSeparator || isWindows && char == WindowsPathSeparator

private fun lastSeparator(path: String): Int {
    var index = path.length - 1
    while (index >= 0 && !isSeparator(path[index])) index--
    return index
}
