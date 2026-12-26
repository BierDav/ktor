/*
 * Copyright 2014-2024 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.serialization.kotlinx

import io.ktor.serialization.kotlinx.json.*
import io.ktor.util.reflect.*
import io.ktor.utils.io.*
import kotlinx.serialization.json.*

/**
 * Kotlin/Native registers the JSON extensions from an `@EagerInitialization` hook and the JVM through ServiceLoader.
 * The CLR has neither, so both modules are one assembly and the provider is referenced directly, which also
 * survives trimming and NativeAOT.
 */
@OptIn(InternalAPI::class)
internal actual val providers: List<KotlinxSerializationExtensionProvider> =
    listOf(KotlinxSerializationJsonExtensionProvider())
