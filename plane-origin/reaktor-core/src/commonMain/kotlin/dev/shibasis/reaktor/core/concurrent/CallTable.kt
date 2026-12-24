package dev.shibasis.reaktor.core.concurrent

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/**
 * Thread-safe, multiplatform correlation table for in-flight RPC/transport calls keyed by [K].
 *
 * Guarantees:
 * - Registration before send eliminates response-before-register races.
 * - [close] atomically rejects all current and future registrations with its cause, preventing
 *   callers that race with transport shutdown from hanging indefinitely.
 * - [call] removes the entry in `finally` on cancellation, timeout, or send failure.
 */
class CallTable<K, V> {
    private val lock = SynchronizedObject()
    private val pending = LinkedHashMap<K, CompletableDeferred<V>>()
    private var closedCause: Throwable? = null

    val size: Int
        get() = synchronized(lock) { pending.size }

    val isClosed: Boolean
        get() = synchronized(lock) { closedCause != null }

    /** Registers a fresh [CompletableDeferred] under [key], failing immediately if already closed. */
    fun register(key: K): CompletableDeferred<V> {
        val deferred = CompletableDeferred<V>()
        val closed = synchronized(lock) {
            closedCause ?: run {
                val existing = pending.put(key, deferred)
                if (existing != null && !existing.isCompleted) {
                    existing.completeExceptionally(
                        IllegalStateException("Superseded pending call for key=$key"),
                    )
                }
                null
            }
        }
        if (closed != null) {
            deferred.completeExceptionally(closed)
        }
        return deferred
    }

    /** Completes the pending entry for [key] with [value]. Returns `true` if a live waiter existed. */
    fun complete(key: K, value: V): Boolean {
        val waiter = synchronized(lock) { pending.remove(key) } ?: return false
        return waiter.complete(value)
    }

    /** Completes the pending entry for [key] exceptionally with [cause]. */
    fun fail(key: K, cause: Throwable): Boolean {
        val waiter = synchronized(lock) { pending.remove(key) } ?: return false
        return waiter.completeExceptionally(cause)
    }

    /** Removes and cancels the pending entry for [key]. */
    fun cancel(key: K, cause: CancellationException? = null): Boolean {
        val waiter = synchronized(lock) { pending.remove(key) } ?: return false
        waiter.cancel(cause)
        return true
    }

    /** Removes [key] without completing it (or only removes if still pointing at [expected]). */
    fun remove(key: K, expected: CompletableDeferred<V>? = null): CompletableDeferred<V>? = synchronized(lock) {
        if (expected == null || pending[key] === expected) {
            pending.remove(key)
        } else {
            null
        }
    }

    /** Completes every currently pending call with [value] without permanently closing the table. */
    fun completeAll(value: V): Int {
        val waiters = synchronized(lock) {
            val snapshot = pending.values.toList()
            pending.clear()
            snapshot
        }
        waiters.forEach { it.complete(value) }
        return waiters.size
    }

    /** Fails every currently pending call with [cause] without permanently closing the table. */
    fun failAll(cause: Throwable): Int {
        val waiters = synchronized(lock) {
            val snapshot = pending.values.toList()
            pending.clear()
            snapshot
        }
        waiters.forEach { it.completeExceptionally(cause) }
        return waiters.size
    }

    /** Permanently closes the table and fails all pending and future calls with [cause]. */
    fun close(cause: Throwable): Int {
        val waiters = synchronized(lock) {
            if (closedCause == null) closedCause = cause
            val snapshot = pending.values.toList()
            pending.clear()
            snapshot
        }
        waiters.forEach { it.completeExceptionally(cause) }
        return waiters.size
    }

    /**
     * Registers [key], invokes [send], and awaits the correlated response. Cleans up [key]
     * if [send] throws or the awaiting coroutine is cancelled/timed out.
     */
    suspend fun call(key: K, send: suspend () -> Unit): V {
        val waiter = register(key)
        try {
            if (waiter.isCompleted) return waiter.await()
            send()
            return waiter.await()
        } catch (t: Throwable) {
            remove(key, waiter)
            throw t
        } finally {
            remove(key, waiter)
        }
    }
}
