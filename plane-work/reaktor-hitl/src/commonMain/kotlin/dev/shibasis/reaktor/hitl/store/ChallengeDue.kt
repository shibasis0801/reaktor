package dev.shibasis.reaktor.hitl.store

import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.hitl.model.Challenge
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer

@Serializable
data class DueEntry(val challengeId: String, val dueAtMillis: Long)

/**
 * The timer's index: one entry per open challenge, keyed by its zero-padded due instant so a tick reads only the due
 * range. An entry outlives its challenge's terminal write until the wake ledger owns the receipt. A stale entry, one
 * whose instant no longer matches the challenge, is dropped when it comes due.
 */
class ChallengeDue(
    private val database: ObjectDatabase,
    namespace: String = ChallengeStore.DEFAULT_NAMESPACE,
) {
    private val bucket = "$namespace/due"

    suspend fun due(now: Long, limit: Int = PAGE): List<DueEntry> = database.getRange(
        bucket, DueEntry::class, serializer<DueEntry>(), until = key(now.saturatingInc(), ""), limit = limit,
    ).map { it.value }

    suspend fun all(): List<DueEntry> =
        database.getAll(bucket, DueEntry::class, serializer<DueEntry>()).map { it.value }

    /** The new entry lands before the old one leaves, so an open challenge is never absent from the index. */
    suspend fun track(challenge: Challenge, previous: Challenge? = null) {
        val at = challenge.dueAtMillis
        val before = previous?.dueAtMillis
        if (at != null && (previous == null || at != before)) {
            database.put(bucket, key(at, challenge.id), DueEntry(challenge.id, at), serializer<DueEntry>())
        }
        if (before != null && before != at) database.delete(bucket, key(before, challenge.id))
    }

    suspend fun forget(entry: DueEntry) {
        database.delete(bucket, key(entry.dueAtMillis, entry.challengeId))
    }

    /**
     * Drops the entry a settled challenge was last indexed under, once the wake ledger owns its receipt. Terminal
     * writes keep the expiry, lease and deferral instants, so the key is the one its last open revision tracked.
     */
    suspend fun forget(settled: Challenge) {
        val at = minOf(
            settled.expiresAtMillis,
            settled.leaseUntilMillis ?: Long.MAX_VALUE,
            settled.deferredUntilMillis ?: Long.MAX_VALUE,
        )
        forget(DueEntry(settled.id, at))
    }

    companion object {
        const val PAGE = 512
        private const val WIDTH = 19

        internal fun key(at: Long, id: String): String = "${at.coerceAtLeast(0).toString().padStart(WIDTH, '0')}/$id"

        private fun Long.saturatingInc(): Long = if (this == Long.MAX_VALUE) this else this + 1
    }
}
