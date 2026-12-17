/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */
package io.ktor.utils.io

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

// The CLR thread pool backs Dispatchers.Default; blocking IO goes through .NET async APIs instead.
public actual fun ioDispatcher(): CoroutineDispatcher = Dispatchers.Default
