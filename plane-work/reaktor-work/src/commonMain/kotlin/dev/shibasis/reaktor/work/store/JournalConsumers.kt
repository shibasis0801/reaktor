@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.shibasis.reaktor.work.store

import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.state.StateMachine
import dev.shibasis.reaktor.work.run.WorkScope
import dev.shibasis.reaktor.work.spine.CursorLeasePhase
import dev.shibasis.reaktor.work.spine.WorkSpine
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlin.time.Clock

/** Durable consumers hold retention at their acknowledged position until their lease expires. */
data class ConsumerLease(val leaseMillis: Long = CONSUMER_LEASE_MILLIS, val durable: Boolean = true) {
    init {
        require(leaseMillis in 1..MAX_CONSUMER_LEASE_MILLIS)
    }
}

@Serializable
data class JournalCursor(
    val sequence: Long,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val seenAtMillis: Long = Long.MIN_VALUE,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val leaseMillis: Long = CONSUMER_LEASE_MILLIS,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val durable: Boolean = true,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val rebuilding: Boolean = false,
)

class ConsumerExpired(val consumer: String, val cursor: JournalCursor) :
    IllegalStateException("Journal consumer '$consumer' expired at sequence ${cursor.sequence}")

internal enum class ConsumerPhase { Leased, Expired }

internal object ConsumerLife : StateMachine<ConsumerPhase>(
    ConsumerPhase.entries, setOf(ConsumerPhase.Leased), setOf(ConsumerPhase.Expired),
) {
    private val expire by move(ConsumerPhase.Leased, ConsumerPhase.Expired)

    fun at(cursor: JournalCursor, now: Long): ConsumerPhase {
        val seen = cursor.seenAtMillis
        val lease = cursor.leaseMillis
        val expired = if (lease > 0L) {
            WorkSpine.select().cursorPhase(seen, lease, now) == CursorLeasePhase.Expired
        } else {
            seen <= Long.MAX_VALUE - lease && now >= seen + lease
        }
        return if (expired) step(ConsumerPhase.Leased, expire) else ConsumerPhase.Leased
    }
}

internal class JournalConsumers(private val database: ObjectDatabase, private val clock: Clock) {
    private val now: Long get() = clock.now().toEpochMilliseconds()

    suspend fun readStamped(scope: WorkScope, consumer: String): StampedRow<JournalCursor> =
        database.readStamped(store(scope), consumer, JournalCursor::class, JournalCursor.serializer())

    suspend fun renew(scope: WorkScope, consumer: String, lease: ConsumerLease): StampedRow<JournalCursor> {
        require(consumer.isNotBlank() && consumer.length <= 256 && !consumer.startsWith(RESERVED_CONSUMERS))
        repeat(64) {
            val before = readStamped(scope, consumer)
            val at = now
            before.value?.let { checkLive(consumer, it, at) }
            val renewed = JournalCursor(
                before.value?.sequence ?: 0,
                maxOf(before.value?.seenAtMillis ?: at, at),
                lease.leaseMillis,
                lease.durable,
            )
            if (replace(scope, consumer, before, renewed)) {
                return StampedRow(renewed, nextStamp(scope, consumer, before.stamp, renewed))
            }
        }
        error("Journal consumer '$consumer' kept changing")
    }

    suspend fun recover(
        scope: WorkScope,
        expired: ConsumerExpired,
        lease: ConsumerLease,
        snapshot: suspend () -> Unit,
    ): Boolean {
        val consumer = expired.consumer
        require(consumer.isNotBlank() && consumer.length <= 256 && !consumer.startsWith(RESERVED_CONSUMERS))
        require(expired.cursor.durable && lease.durable) { "Snapshot recovery requires a durable consumer" }
        val before = readStamped(scope, consumer)
        val cursor = before.value ?: return false
        val at = now
        if (cursor != expired.cursor || ConsumerLife.at(cursor, at) != ConsumerPhase.Expired) return false
        val rebuilding = JournalCursor(cursor.sequence, at, lease.leaseMillis, rebuilding = true)
        if (!replace(scope, consumer, before, rebuilding)) return false
        val claimed = StampedRow(rebuilding, nextStamp(scope, consumer, before.stamp, rebuilding))
        snapshot()
        val finished = now
        if (ConsumerLife.at(rebuilding, finished) == ConsumerPhase.Expired) throw ConsumerExpired(consumer, rebuilding)
        val renewed = rebuilding.copy(seenAtMillis = maxOf(at, finished), rebuilding = false)
        return replace(scope, consumer, claimed, renewed)
    }

    suspend fun acknowledge(batch: JournalBatch): Boolean {
        val before = batch.cursor
        val at = now
        checkLive(batch.consumer, before, at)
        val sequence = batch.events.lastOrNull()?.sequence ?: before.sequence
        val next = before.copy(sequence = sequence, seenAtMillis = maxOf(before.seenAtMillis, at))
        return database.writeStamped(store(batch.scope), batch.consumer, batch.stamp, next, JournalCursor.serializer())
    }

    suspend fun replace(
        scope: WorkScope,
        consumer: String,
        before: StampedRow<JournalCursor>,
        after: JournalCursor,
    ): Boolean = database.writeStamped(store(scope), consumer, before.stamp, after, JournalCursor.serializer())

    suspend fun floorAndSweep(scope: WorkScope): Long? {
        val at = now
        val rows = database.getAll(store(scope), JournalCursor::class, JournalCursor.serializer())
        val deadEphemeral = rows.filter { row ->
            row.key != DUE_CONSUMER && !row.value.durable && ConsumerLife.at(row.value, at) == ConsumerPhase.Expired
        }.map { it.key }
        if (deadEphemeral.isNotEmpty()) database.deleteAll(store(scope), deadEphemeral)
        if (rows.none { it.key == DUE_CONSUMER }) return null
        return rows.filter { row ->
            row.key == DUE_CONSUMER ||
                (row.value.durable && ConsumerLife.at(row.value, at) == ConsumerPhase.Leased)
        }.minOfOrNull { it.value.sequence }
    }

    private suspend fun nextStamp(
        scope: WorkScope,
        consumer: String,
        previous: RowStamp<JournalCursor>,
        written: JournalCursor,
    ): RowStamp<JournalCursor> = when (previous) {
        is RowStamp.Content -> RowStamp.Content(written)

        is RowStamp.Version -> if (previous.number != null) {
            RowStamp.Version(previous.number + 1)
        } else {
            val loaded = readStamped(scope, consumer)
            val version = (loaded.stamp as? RowStamp.Version)?.number?.takeIf { loaded.value == written }
            RowStamp.Version(version)
        }
    }

    private fun checkLive(consumer: String, cursor: JournalCursor, now: Long) {
        if (ConsumerLife.at(cursor, now) == ConsumerPhase.Expired) throw ConsumerExpired(consumer, cursor)
        check(!cursor.rebuilding) { "Journal consumer '$consumer' is rebuilding its snapshot" }
    }

    private fun store(scope: WorkScope) = "__reaktor_work_cursors:${scope.key}"
}

internal const val DUE_CONSUMER = "reaktor.work.due"
private const val RESERVED_CONSUMERS = "reaktor.work."
private const val CONSUMER_LEASE_MILLIS = 7L * 24 * 60 * 60 * 1_000
private const val MAX_CONSUMER_LEASE_MILLIS = 365L * 24 * 60 * 60 * 1_000
