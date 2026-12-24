package dev.shibasis.reaktor.devtools

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.atomicfu.atomic
import kotlin.time.TimeSource

/**
 * A monotonic reading shared by every fact this process produces.
 *
 * Wall clocks on phones jump — timezone changes, NTP corrections, a user editing the date — and a
 * timeline built on them shows spans travelling backwards. The desktop learns the offset once at
 * handshake and works in this clock afterwards.
 */
object DevToolsClock {
    private val origin = TimeSource.Monotonic.markNow()

    fun nanos(): Long = origin.elapsedNow().inWholeNanoseconds
}

/**
 * A bounded, replayable stream of facts for one capability.
 *
 * Emission is lock-free and never suspends: facts are handed to a channel that drops rather than
 * blocks, and a single owner coroutine drains it into the retained buffer. An app that stutters
 * because a developer tool is slow is a worse outcome than a tool that admits it lost data, so the
 * drop is counted and reported as [FactPage.droppedSinceCursor] rather than hidden.
 */
class FactStream(
    val capability: String,
    private val capacity: Int = 512,
    private val policy: BufferPolicy = BufferPolicy.DropOldest,
    private val recentCapacity: Int = RecentCapacity,
    initialEnabled: Boolean = true,
) {
    private val sequence = atomic(0L)
    private val dropped = atomic(0L)

    /** Owner-only. Every read of it goes through [lock]; the emit path never touches it. */
    private val buffer = ArrayDeque<AgentFact>()
    private val lock = Mutex()

    private val inbox = Channel<AgentFact>(capacity, BufferOverflow.DROP_OLDEST) {
        dropped.incrementAndGet()
    }

    private val shared = MutableSharedFlow<AgentFact>(
        replay = 0,
        extraBufferCapacity = capacity,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Live facts, for a subscribed workbench. Late subscribers use [since] to catch up. */
    val facts: SharedFlow<AgentFact> = shared

    val subscribers: StateFlow<Int> get() = shared.subscriptionCount

    /**
     * A fixed ring of the most recent facts, readable without suspending or taking a lock.
     *
     * Allocated lazily on first retention so dormant streams consume zero ring memory.
     * Uses a 64-bit monotonic cursor to avoid 32-bit signed modulo overflow.
     */
    private val recentRef = atomic<Array<AgentFact?>?>(null)
    private val recentCursor = atomic(0L)

    /**
     * Whether anything is recorded at all.
     *
     * Backed by an atomic/volatile read on the emit path so disabling a stream is immediately
     * visible across all threads and allocates nothing.
     */
    private val enabledFlag = atomic(initialEnabled)
    var enabled: Boolean
        get() = enabledFlag.value
        set(value) { enabledFlag.value = value }

    fun start(scope: CoroutineScope): Job = scope.launch {
        for (fact in inbox) {
            lock.withLock { retain(fact) }
            shared.emit(fact)
        }
    }

    /**
     * Records a fact.
     *
     * The caller supplies a builder rather than a value so a disabled stream allocates nothing.
     */
    fun emit(build: (sequence: Long, monotonicNanos: Long) -> AgentFact) {
        if (!enabled) return
        inbox.trySend(build(sequence.incrementAndGet(), DevToolsClock.nanos()))
    }

    /** Facts newer than [sinceSequence], oldest first, with the count lost before them. */
    suspend fun since(sinceSequence: Long, limit: Int = capacity): FactPage = lock.withLock {
        FactPage(
            buffer.asSequence().filter { it.sequence > sinceSequence }.take(limit).toList(),
            dropped.value,
        )
    }

    suspend fun latest(limit: Int = capacity): FactPage = lock.withLock {
        FactPage(buffer.takeLast(limit), dropped.value)
    }

    suspend fun clear() = lock.withLock {
        buffer.clear()
        dropped.value = 0
    }

    /** Facts around a crash, newest last. Safe to call from a dying thread. */
    fun recentFacts(limit: Int = recentCapacity): List<AgentFact> {
        if (recentCapacity <= 0 || limit <= 0) return emptyList()
        val ring = recentRef.value ?: return emptyList()
        val end = recentCursor.value
        if (end <= 0L) return emptyList()
        val available = minOf(end, recentCapacity.toLong())
        val count = minOf(limit.toLong(), available).toInt()
        val start = end - count
        val out = ArrayList<AgentFact>(count)
        for (offset in 0 until count) {
            val idx = (((start + offset) % recentCapacity) + recentCapacity) % recentCapacity
            ring[idx.toInt()]?.let { out.add(it) }
        }
        return out
    }

    private fun retain(fact: AgentFact) {
        if (recentCapacity > 0) {
            val ring = recentRef.value ?: arrayOfNulls<AgentFact>(recentCapacity).also { recentRef.value = it }
            val cursor = recentCursor.value
            val idx = (((cursor % recentCapacity) + recentCapacity) % recentCapacity).toInt()
            ring[idx] = fact
            recentCursor.incrementAndGet()
        }
        when (policy) {
            BufferPolicy.Conflate -> {
                buffer.clear()
                buffer.addLast(fact)
            }

            BufferPolicy.DropOldest -> {
                buffer.addLast(fact)
                while (buffer.size > capacity) {
                    buffer.removeFirst()
                    dropped.incrementAndGet()
                }
            }
        }
    }
}

data class FactPage(val facts: List<AgentFact>, val droppedSinceCursor: Long)

private const val RecentCapacity = 64
