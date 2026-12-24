package dev.shibasis.reaktor.db

import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** An exclusive position. Only the issuing generation can interpret its sequence. */
@Serializable
data class WatchCursor(val generation: String, val sequence: Long)

data class WatchRecord<T>(val sequence: Long, val value: T)

sealed interface WatchPage<out T> {
    data class Events<T>(val records: List<WatchRecord<T>>) : WatchPage<T>

    /** The oldest exclusive sequence still readable. A complete consumer must first refresh its snapshot. */
    data class Compacted(val floor: Long) : WatchPage<Nothing>

    data class Unavailable(val resumeAfter: WatchCursor, val reason: Reason) : WatchPage<Nothing>

    enum class Reason { Closed, WrongGeneration, InvalidSequence }
}

/** The legacy event stream cannot represent a gap as an event. Re-snapshot and subscribe again. */
class WatchInterrupted(val page: WatchPage<Nothing>) : IllegalStateException("Watch ended: $page")

/**
 * A single immutable window is both the publication point and wake-up signal. Conflating signals
 * cannot lose a record. A slow reader gets the retained suffix in order or one explicit terminal page.
 * [weight] accounts for retained payload bytes. An oversize record advances the floor past itself.
 */
@OptIn(ExperimentalUuidApi::class)
class WatchRing<T>(
    private val capacity: Int = 256,
    private val budgetBytes: Long = Long.MAX_VALUE,
    private val weight: (T) -> Long = { 1L },
) {
    private data class Entry<T>(val record: WatchRecord<T>, val bytes: Long)

    private data class Window<T>(
        val sequence: Long = 0,
        val floor: Long = 0,
        val bytes: Long = 0,
        val closed: Boolean = false,
        val entries: PersistentMap<Long, Entry<T>> = persistentHashMapOf(),
    )

    init {
        require(capacity > 0 && budgetBytes > 0)
    }

    private val generation = Uuid.random().toString()
    private val window = MutableStateFlow(Window<T>())
    val sequence: Long get() = window.value.sequence
    val cursor: WatchCursor get() = WatchCursor(generation, sequence)
    val floor: Long get() = window.value.floor
    val retainedBytes: Long get() = window.value.bytes
    internal val isClosed: Boolean get() = window.value.closed

    fun append(value: T): Long = checkNotNull(tryAppend(value)) { "Watch is closed" }

    internal fun tryAppend(value: T): Long? {
        val bytes = weight(value)
        require(bytes >= 0)
        while (true) {
            val before = window.value
            if (before.closed) return null
            check(before.sequence < Long.MAX_VALUE) { "Watch sequence exhausted" }
            val next = before.append(value, bytes)
            if (window.compareAndSet(before, next)) return next.sequence
        }
    }

    private fun Window<T>.append(value: T, size: Long): Window<T> {
        val next = sequence + 1
        if (size > budgetBytes) return Window(next, next)
        var retained = entries
        var used = bytes
        var through = floor
        while (retained.size >= capacity || used > budgetBytes - size) {
            through++
            used -= retained.getValue(through).bytes
            retained = retained.remove(through)
        }
        val entry = Entry(WatchRecord(next, value), size)
        return Window(next, through, used + size, entries = retained.put(next, entry))
    }

    /** Wakes all readers. Already committed records drain before the terminal page. */
    fun close() {
        window.update { it.copy(closed = true) }
    }

    /** Numeric offsets are for use within one live instance only. Persist [cursor] across reconnects. */
    fun read(after: Long): WatchPage<T> = read(local(after))

    fun read(after: WatchCursor, limit: Int = capacity): WatchPage<T> {
        require(limit > 0)
        val at = window.value
        val offset = after.sequence
        return when {
            after.generation != generation -> WatchPage.Unavailable(after, WatchPage.Reason.WrongGeneration)
            offset !in 0..at.sequence -> WatchPage.Unavailable(after, WatchPage.Reason.InvalidSequence)
            offset < at.floor -> WatchPage.Compacted(at.floor)
            offset == at.sequence && at.closed -> WatchPage.Unavailable(after, WatchPage.Reason.Closed)
            else -> WatchPage.Events(
                List(minOf(at.sequence - offset, limit.toLong()).toInt()) { index ->
                    at.entries.getValue(offset + index + 1).record
                },
            )
        }
    }

    fun watch(after: Long): Flow<WatchPage<T>> = watch(local(after))

    fun watch(after: WatchCursor = cursor, limit: Int = capacity): Flow<WatchPage<T>> = flow {
        var position = after
        while (true) {
            val page = read(position, limit)
            if (page !is WatchPage.Events) {
                emit(page)
                return@flow
            }
            if (page.records.isNotEmpty()) {
                emit(page)
                position = position.copy(sequence = page.records.last().sequence)
            }
            window.first { it.closed || it.sequence > position.sequence }
        }
    }

    private fun local(after: Long): WatchCursor {
        require(after in 0..sequence) { "Cursor $after is outside this ring" }
        return WatchCursor(generation, after)
    }
}
