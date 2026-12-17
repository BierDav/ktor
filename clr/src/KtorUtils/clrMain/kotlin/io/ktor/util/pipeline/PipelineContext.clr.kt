/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */
package io.ktor.util.pipeline

internal actual val DISABLE_SFG: Boolean = System.Environment.GetEnvironmentVariable("KTOR_INTERNAL_DISABLE_SFG") == "true"
