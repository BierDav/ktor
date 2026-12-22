/*
 * Copyright 2014-2021 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.util.pipeline

import kotlin.coroutines.*

/**
 * CLR replacement for ktor-utils' StackTraceRecover.kt. Upstream calls the internal
 * `kotlinx.coroutines.internal.recoverStackTrace`, which another CLR assembly cannot see. Outside the JVM that
 * function returns the exception unchanged, so this does too.
 */
@Suppress("UNUSED_PARAMETER")
internal fun recoverStackTraceBridge(exception: Throwable, continuation: Continuation<*>): Throwable = exception
