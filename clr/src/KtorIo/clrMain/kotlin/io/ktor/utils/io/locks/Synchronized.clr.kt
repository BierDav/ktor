/*
 * Copyright 2014-2025 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */
package io.ktor.utils.io.locks

import io.ktor.utils.io.*
import System.Threading.Monitor

// Same shape as ktor's posix actuals, on CLR monitors (reentrant) instead of atomicfu locks.
@InternalAPI
public actual open class SynchronizedObject {
    public fun lock(): Unit = Monitor.Enter(this)

    public fun tryLock(): Boolean = Monitor.TryEnter(this)

    public fun unlock(): Unit = Monitor.Exit(this)
}

@InternalAPI
public actual typealias ReentrantLock = SynchronizedObject

@InternalAPI
public actual fun reentrantLock(): ReentrantLock = ReentrantLock()

@InternalAPI
public actual inline fun <T> ReentrantLock.withLock(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}

@InternalAPI
public actual inline fun <T> synchronized(lock: SynchronizedObject, block: () -> T): T {
    lock.lock()
    try {
        return block()
    } finally {
        lock.unlock()
    }
}
