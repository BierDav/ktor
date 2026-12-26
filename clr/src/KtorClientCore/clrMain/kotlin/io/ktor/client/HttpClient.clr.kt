/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.client

import io.ktor.client.engine.*
import io.ktor.client.engine.dotnet.*
import io.ktor.utils.io.*

/**
 * Constructs an [HttpClient] with the engine registered in [engines] that has the highest priority, or with
 * [Dotnet] when none is registered.
 *
 * [Dotnet] is part of this assembly and referenced directly: the CLR has no eager initialization hook that could
 * register it, and a direct reference survives trimming and NativeAOT.
 */
public actual fun HttpClient(
    block: HttpClientConfig<*>.() -> Unit
): HttpClient = HttpClient(defaultEngineFactory(), block)

@OptIn(InternalAPI::class)
private fun defaultEngineFactory(): HttpClientEngineFactory<*> {
    val registered = engines.entries()
    return if (registered.isEmpty()) Dotnet else selectDefaultHttpClientEngine(registered)
}
