/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */
package io.ktor.util

import io.ktor.util.collections.*

internal actual val PlatformUtils.isDevelopmentMode: Boolean
    get() = System.Environment.GetEnvironmentVariable("KTOR_DEVELOPMENT") == "true"

// ktor's Platform has no CLR variant; the CLR behaves like the non-JVM native targets.
public actual val PlatformUtils.platform: Platform
    get() = Platform.Native

public actual suspend fun generateNonceSuspend(length: Int): String = generateNonceBlocking(length)

public actual fun generateNonceBlocking(length: Int): String {
    val bytes = System.Security.Cryptography.RandomNumberGenerator.GetBytes(length / 2 + 1).asByteArray()
    return bytes.toHexString().substring(0, length)
}

public actual fun Digest(name: String): Digest = error("[Digest] is not supported on the CLR yet")

public actual fun sha1(bytes: ByteArray): ByteArray = Sha1().digest(bytes)

public actual fun sha256(bytes: ByteArray): ByteArray = Sha256().digest(bytes)
