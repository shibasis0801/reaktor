package dev.shibasis.reaktor.ffi.tier2.ring

import java.lang.foreign.MemorySegment
import java.lang.invoke.VarHandle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.LockSupport

internal data class Descriptor(
    val callId: Int,
    val code: Int,
    val kind: Int,
    val length: Int,
    val offset: Long,
    val expires: Long,
)

/** Arm before rechecking the condition. A bounded park covers a cross-process peer without a native wake hook. */
internal class Doorbells(private val memory: MemorySegment, private val identity: Long) {
    var nativeWake: ((MemorySegment) -> Unit)? = null
    var nativeWait: ((MemorySegment, Int, Int) -> Unit)? = null

    fun wake(offset: Long) {
        VarHandle.fullFence()
        val current = atomicInt.getAcquire(memory, offset) as Int
        if (current >= 0) return
        val wake = nativeWake
        if (wake != null) {
            wake(memory.asSlice(offset, 4L))
        } else {
            atomicInt.compareAndSet(memory, offset, current, (current + 1) and Int.MAX_VALUE)
        }
        LockSupport.unpark(waiters[identity xor offset])
    }

    fun await(offset: Long, spins: Int, deadline: Long, ready: () -> Boolean): Boolean {
        var remaining = spins.coerceIn(0, 8192)
        while (!ready()) {
            val left = deadline - System.nanoTime()
            if (left <= 0L) return false
            if (remaining-- > 0) {
                Thread.onSpinWait()
                continue
            }
            val armed = (atomicInt.getAndBitwiseOr(memory, offset, Int.MIN_VALUE) as Int) or Int.MIN_VALUE
            if (ready()) return true
            val wait = nativeWait
            if (wait == null) {
                park(offset, armed, left)
            } else {
                wait(memory.asSlice(offset, 4L), armed, (left / 1000L).coerceIn(1, 2000).toInt())
            }
        }
        return true
    }

    private fun park(offset: Long, armed: Int, left: Long) {
        val key = identity xor offset
        val thread = Thread.currentThread()
        waiters[key] = thread
        try {
            if (atomicInt.getAcquire(memory, offset) as Int == armed) LockSupport.parkNanos(minOf(500_000L, left))
        } finally {
            waiters.remove(key, thread)
        }
    }

    private companion object {
        val waiters = ConcurrentHashMap<Long, Thread>()
    }
}

/** A consumer retains head ownership through its last payload read. Reuse starts only on an empty ring. */
internal class Publication(
    private val mapping: Mapping,
    private val control: Long,
    private val ring: Long,
    private val bells: Doorbells,
) {
    private val memory = mapping.segment
    private val geometry = mapping.geometry
    private val head: Long get() = atomicLong.getAcquire(memory, control + 64L) as Long
    private val tail: Long get() = atomicLong.getAcquire(memory, control) as Long

    private fun slot(position: Long): Long = ring + (position and geometry.mask.toLong()) * 32L

    fun reserve(length: Int, spins: Int, deadline: Long): Long {
        var start = -1L
        val position = tail
        if (position !in 0L until 0xffffffffL || length !in 0..geometry.half) return -1
        val ready = bells.await(control + 192L, spins, deadline) {
            val retired = head
            start = if (position == retired) 0L else atomicLong.getAcquire(memory, control + 8L) as Long
            position - retired in 0L until geometry.entries.toLong() &&
                start and 7L == 0L && start in 0L..(geometry.half - length).toLong()
        }
        return if (ready) start else -1L
    }

    fun publish(descriptor: Descriptor) {
        val position = tail
        val at = slot(position)
        val ticket = ((position + 1) shl 32) or descriptor.offset
        memory.set(word, at, descriptor.callId)
        memory.set(word, at + 4, descriptor.code)
        memory.set(word, at + 8, descriptor.kind)
        memory.set(word, at + 12, descriptor.length)
        memory.set(wide, at + 16, ticket)
        memory.set(wide, at + 24, descriptor.expires)
        atomicLong.setRelease(memory, control + 8L, (descriptor.offset + descriptor.length + 7L) and 7L.inv())
        atomicLong.setRelease(memory, control, position + 1L)
        bells.wake(control + 128L)
    }

    fun peek(spins: Int, deadline: Long): Descriptor? {
        val position = head
        if (!bells.await(control + 128L, spins, deadline) { tail > position }) return null
        val at = slot(position)
        val ticket = memory.get(wide, at + 16L)
        val offset = if (ticket ushr 32 == position + 1L) ticket and 0xffffffffL else -1L
        return Descriptor(
            memory.get(word, at), memory.get(word, at + 4), memory.get(word, at + 8),
            memory.get(word, at + 12), offset, memory.get(wide, at + 24),
        )
    }

    fun valid(d: Descriptor): Boolean = d.callId != 0 && d.expires > 0 && d.offset and 7L == 0L &&
        d.length in 0..geometry.half && d.offset in 0L..(geometry.half - d.length).toLong()

    fun retire() {
        atomicLong.setRelease(memory, control + 64L, head + 1L)
        bells.wake(control + 192L)
    }
}
