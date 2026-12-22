/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */
package io.ktor.utils.io.charsets

import io.ktor.utils.io.core.*
import kotlinx.io.*

// Charsets on the CLR: UTF-8 and ISO-8859-1 are encoded in Kotlin (as on wasmJs); every other
// charset name that System.Text.Encoding knows is supported through it.
public actual abstract class Charset(internal val _name: String) {
    public actual abstract fun newEncoder(): CharsetEncoder
    public actual abstract fun newDecoder(): CharsetDecoder

    actual override fun equals(other: Any?): Boolean =
        this === other || (other is Charset && _name.equals(other._name, ignoreCase = true))

    actual override fun hashCode(): Int = _name.lowercase().hashCode()
    actual override fun toString(): String = _name

    public companion object {
        private fun getCharset(name: String): Charset? = when (name.replace('_', '-').lowercase()) {
            "utf8", "utf-8" -> Charsets.UTF_8
            "iso-8859-1", "latin1" -> Charsets.ISO_8859_1
            else -> try {
                CharsetImpl(System.Text.Encoding.GetEncoding(name).WebName.uppercase())
            } catch (_: Throwable) {
                null
            }
        }

        public fun forName(name: String): Charset =
            getCharset(name) ?: throw IllegalArgumentException("Charset $name is not supported")

        public fun isSupported(charset: String): Boolean = getCharset(charset) != null
    }
}

public actual fun Charsets.isSupported(name: String): Boolean = Charset.isSupported(name)
public actual fun Charsets.forName(name: String): Charset = Charset.forName(name)
public actual val Charset.name: String get() = _name

public actual abstract class CharsetEncoder(internal val _charset: Charset)
public actual abstract class CharsetDecoder(internal val _charset: Charset)

public actual val CharsetEncoder.charset: Charset get() = _charset
public actual val CharsetDecoder.charset: Charset get() = _charset

public actual fun CharsetEncoder.encodeToByteArray(input: CharSequence, fromIndex: Int, toIndex: Int): ByteArray =
    encodeToByteArrayImpl(input, fromIndex, toIndex)

private fun Charset.clrEncoding(): System.Text.Encoding = System.Text.Encoding.GetEncoding(_name)

public actual fun CharsetDecoder.decode(input: Source, dst: Appendable, max: Int): Int {
    val count = minOf(input.buffer.size, max.toLong())
    val array = input.readByteArray(count.toInt())
    val result = try {
        when (charset) {
            Charsets.UTF_8 -> array.decodeToString()
            Charsets.ISO_8859_1 -> buildString(array.size) { for (b in array) append((b.toInt() and 0xff).toChar()) }
            else -> charset.clrEncoding().GetString(array.asUByteArray())
        }
    } catch (cause: Throwable) {
        throw MalformedInputException("Failed to decode bytes: ${cause.message ?: "no cause provided"}")
    }
    dst.append(result)
    return result.length
}

private class CharsetImpl(name: String) : Charset(name) {
    override fun newEncoder(): CharsetEncoder = object : CharsetEncoder(this) {}
    override fun newDecoder(): CharsetDecoder = object : CharsetDecoder(this) {}
}

public actual object Charsets {
    public actual val UTF_8: Charset = CharsetImpl("UTF-8")
    public actual val ISO_8859_1: Charset = CharsetImpl("ISO-8859-1")
}

public actual open class MalformedInputException actual constructor(message: String) : IOException(message)

internal actual fun CharsetEncoder.encodeImpl(input: CharSequence, fromIndex: Int, toIndex: Int, dst: Sink): Int {
    require(fromIndex <= toIndex)
    return when (charset) {
        Charsets.ISO_8859_1 -> encodeISO88591(input, fromIndex, toIndex, dst)
        Charsets.UTF_8 -> {
            // DotKt: with a CharSequence, the call goes to the overload for String.
            dst.writeString(input.toString(), fromIndex, toIndex)
            toIndex - fromIndex
        }
        else -> {
            dst.write(charset.clrEncoding().GetBytes(input.subSequence(fromIndex, toIndex).toString()).asByteArray())
            toIndex - fromIndex
        }
    }
}

internal actual fun CharsetEncoder.encodeToByteArrayImpl(input: CharSequence, fromIndex: Int, toIndex: Int): ByteArray {
    if (fromIndex >= toIndex) return ByteArray(0)
    val dst = kotlinx.io.Buffer()
    encodeImpl(input, fromIndex, toIndex, dst)
    return dst.readByteArray()
}
