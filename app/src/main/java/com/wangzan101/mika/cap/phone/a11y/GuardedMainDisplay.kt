package com.wangzan101.mika.cap.phone.a11y

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * Exclusive ownership of the physical main display during a scoped cloud assignment. A
 * previous standalone splash watcher, including one that already selected a node or point,
 * must not actuate even after the assignment finishes. One already-in-flight legacy gesture
 * is drained before the lease is issued. No periodic polling.
 */
internal object GuardedMainDisplay {
    private val lock = Mutex()
    private val epoch = AtomicLong()
    @Volatile private var guarded = false

    suspend fun acquire(): AutoCloseable {
        lock.lock()
        epoch.incrementAndGet()
        guarded = true
        val closed = AtomicBoolean()
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                epoch.incrementAndGet()
                guarded = false
                lock.unlock()
            }
        }
    }

    fun guardedEpoch(): Long? = epoch.get().takeIf { guarded }
    fun standaloneEpoch(): Long? = epoch.get().takeUnless { guarded }

    suspend fun standaloneAction(expected: Long, action: suspend () -> Boolean): Boolean {
        if (!lock.tryLock()) return false
        try {
            currentCoroutineContext().ensureActive()
            // Once issued, wait for the bounded native gesture callback even if the old watcher is cancelled.
            return !guarded && epoch.get() == expected && withContext(NonCancellable) { action() }
        } finally {
            lock.unlock()
        }
    }
}
