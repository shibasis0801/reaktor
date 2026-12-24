package dev.shibasis.reaktor.hitl.store

import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.hitl.model.ChallengeWake
import dev.shibasis.reaktor.hitl.model.SettlementReceipt
import dev.shibasis.reaktor.hitl.model.WakeLifecycle
import dev.shibasis.reaktor.hitl.model.WakePhase
import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.state.deadline
import kotlinx.serialization.serializer

/** Durable wake ledger: every write is a conditional swap, so hosts sharing the database deliver each receipt once. */
class ChallengeWakes(
    private val database: ObjectDatabase,
    namespace: String = ChallengeStore.DEFAULT_NAMESPACE,
) {
    private val bucket = "$namespace/wakes"

    suspend fun find(challengeId: String): ChallengeWake? =
        database.get(bucket, challengeId, ChallengeWake::class, serializer<ChallengeWake>())?.value

    suspend fun all(): List<ChallengeWake> =
        database.getAll(bucket, ChallengeWake::class, serializer<ChallengeWake>()).map { it.value }

    /** The first writer records the receipt; opening it again returns the record as it stands. */
    suspend fun open(receipt: SettlementReceipt): ChallengeWake? {
        database.compareAndSet(bucket, receipt.challengeId, null, ChallengeWake(receipt), serializer<ChallengeWake>())
        return find(receipt.challengeId)
    }

    /** Null when the receipt was delivered or another claimant holds an unlapsed claim. */
    suspend fun claim(wake: ChallengeWake, now: Long): ChallengeWake? {
        val lapsed = wake.phase == WakePhase.Claimed && now >= WakeLifecycle.lapse.deadline(wake.claimedAtMillis)
        val from = if (lapsed) WakeLifecycle.step(wake.phase, WakeLifecycle.lapse) else wake.phase
        val phase = WakeLifecycle.next(from, WakeLifecycle.claim) ?: return null
        val claimed = wake.copy(phase = phase, claimedAtMillis = now)
        return claimed.takeIf { swap(wake, claimed) }
    }

    suspend fun acknowledge(claimed: ChallengeWake): Boolean = move(claimed, WakeLifecycle.acknowledge)

    suspend fun release(claimed: ChallengeWake): Boolean = move(claimed, WakeLifecycle.release)

    private suspend fun move(current: ChallengeWake, move: Move.To<WakePhase>): Boolean =
        swap(current, current.copy(phase = WakeLifecycle.step(current.phase, move)))

    private suspend fun swap(current: ChallengeWake, next: ChallengeWake): Boolean =
        database.compareAndSet(bucket, current.receipt.challengeId, current, next, serializer<ChallengeWake>())
}
