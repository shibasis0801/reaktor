@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package dev.shibasis.reaktor.work.graph.runtime

import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf
import kotlin.concurrent.atomics.AtomicReference

/** One drainer delivers whole publications, including reentrant submissions, in journal order. */
internal class DeliveryQueue<T : Any>(
    first: Long,
    private val onFailure: (T, Throwable) -> Unit,
    private val deliver: (T) -> Unit,
) {
    private enum class Phase { IDLE, DRAINING }
    private data class Pending<T>(
        val next: Long,
        val phase: Phase = Phase.IDLE,
        val values: PersistentMap<Long, T> = persistentHashMapOf(),
    )

    private val pending = AtomicReference(Pending<T>(first))

    fun reset(next: Long) {
        while (true) {
            val before = pending.load()
            if (pending.compareAndSet(before, Pending(next, before.phase))) return
        }
    }

    fun offer(sequence: Long, value: T) {
        while (true) {
            val before = pending.load()
            val after = before.copy(values = before.values.putting(sequence, value))
            if (pending.compareAndSet(before, after)) break
        }
        drain()
    }

    /** Neither a subscriber nor its diagnostic sink can fail an already published write. */
    fun observe(value: T, callback: () -> Unit) {
        try {
            callback()
        } catch (failure: Throwable) {
            runCatching { onFailure(value, failure) }
        }
    }

    private fun drain() {
        if (!beginDrain()) return
        while (true) {
            val value = takeNext() ?: return
            observe(value) { deliver(value) }
        }
    }

    private fun beginDrain(): Boolean {
        while (true) {
            val before = pending.load()
            if (before.phase == Phase.DRAINING) return false
            if (pending.compareAndSet(before, before.copy(phase = Phase.DRAINING))) return true
        }
    }

    private fun takeNext(): T? {
        while (true) {
            val before = pending.load()
            val value = before.values[before.next]
            if (value == null) {
                if (pending.compareAndSet(before, before.copy(phase = Phase.IDLE))) return null
            } else {
                val after = before.copy(next = before.next + 1, values = before.values.removing(before.next))
                if (pending.compareAndSet(before, after)) return value
            }
        }
    }
}
