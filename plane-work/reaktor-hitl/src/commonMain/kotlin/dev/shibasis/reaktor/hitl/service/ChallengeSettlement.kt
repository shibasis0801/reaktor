package dev.shibasis.reaktor.hitl.service

import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.hitl.api.Problem
import dev.shibasis.reaktor.hitl.model.Challenge
import dev.shibasis.reaktor.hitl.model.ChallengeLifecycle
import dev.shibasis.reaktor.hitl.model.ChallengePhase
import dev.shibasis.reaktor.hitl.model.ChallengeSource
import dev.shibasis.reaktor.hitl.model.ChallengeWake
import dev.shibasis.reaktor.hitl.model.SettlementReceipt
import dev.shibasis.reaktor.hitl.model.WakePhase
import dev.shibasis.reaktor.hitl.store.ChallengeStore
import dev.shibasis.reaktor.hitl.store.DueEntry
import dev.shibasis.reaktor.hitl.store.EphemeralSecret
import dev.shibasis.reaktor.hitl.store.RevisionConflict
import dev.shibasis.reaktor.service.contract.reject
import dev.shibasis.reaktor.state.Move
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** What a full sweep repaired: open challenges missing from the due index, and settlements missing a ledger entry. */
@Serializable
data class WakeReconciliation(
    val indexed: Int,
    val recorded: Int,
    val delivered: List<SettlementReceipt>,
)

internal class ChallengeSettlement(
    private val store: ChallengeStore,
    private val signalSink: WorkflowSignalSink,
    private val pushDispatch: PushDispatch,
    private val clock: () -> Long,
) {
    private var swept = false

    /** A keyed draft is inserted only where its id is free; the stored challenge is returned either way. */
    suspend fun open(draft: Challenge, now: Long, keyed: Boolean = false): Challenge {
        val write: suspend () -> Challenge = {
            store.due.track(draft)
            if (keyed) store.insert(draft) ?: (store.find(draft.id) ?: draft) else store.save(draft)
        }
        val source = draft.source ?: return write()
        return withWakeups { settled ->
            store.withBinding(source) {
                supersede(source, draft.requester, now, settled)
                write()
            }
        }
    }

    /**
     * Reads only the due range of the index. The first tick of each host first repairs the index and the ledger, so
     * a host that stopped between a write and either entry recovers on restart; pending receipts follow every tick.
     */
    suspend fun expireDue(now: Long): List<Challenge> {
        if (!swept) {
            repair(now)
            swept = true
        }
        val failures = mutableListOf<Throwable>()
        val expired = withWakeups { settled ->
            store.purgeExpiredSecrets(now)
            for (entry in store.due.due(now)) attempt { visit(entry, now, settled, failures) }?.let(failures::add)
            settled.toList()
        }
        redeliverDue(now)
        failures.firstOrNull()?.let { throw it }
        return expired
    }

    suspend fun supersedeBinding(source: ChallengeSource, now: Long): List<Challenge> = withWakeups { settled ->
        store.withBinding(source) { supersede(source, requester = null, now, settled) }
        settled.toList()
    }

    suspend fun commit(
        current: Challenge,
        expectedRevision: Long,
        updated: Challenge,
        secret: EphemeralSecret? = null,
    ): Challenge = withContext(NonCancellable) {
        val expected = expectedRevision.takeUnless { it == Challenge.UNSPECIFIED_REVISION } ?: current.revision
        val saved = try {
            store.compareAndSet(current, expected, updated.sealedAfter(current))
        } catch (conflict: RevisionConflict) {
            stale(conflict.id, conflict.expected, conflict.actual)
        }
        if (saved.isOpen) attempt { store.due.track(saved, current) }
        if (current.isOpen && !saved.isOpen) wake(saved, secret, failedWakeStaysPending = true)
        saved
    }

    /**
     * Indexes every open challenge the due index misses and records every settlement the wake ledger misses, then
     * delivers what is pending. Entries of settled or vanished challenges leave the index once the ledger owns them.
     */
    suspend fun reconcile(now: Long): WakeReconciliation = withContext(NonCancellable) {
        val (indexed, recorded) = repair(now)
        swept = true
        WakeReconciliation(indexed, recorded, redeliverDue(now))
    }

    private suspend fun repair(now: Long): Pair<Int, Int> = withContext(NonCancellable) {
        val challenges = store.all()
        val byId = challenges.associateBy { it.id }
        val entries = store.due.all()
        val tracked = entries.mapTo(HashSet()) { it.challengeId to it.dueAtMillis }
        val unindexed = challenges.filter { challenge ->
            challenge.dueAtMillis?.let { (challenge.id to it) !in tracked } == true
        }
        unindexed.forEach { store.due.track(it) }
        val recorded = store.wakes.all().mapTo(HashSet()) { it.receipt.challengeId }
        val unrecorded = challenges.mapNotNull { SettlementReceipt.of(it) }.filter { it.challengeId !in recorded }
        unrecorded.forEach { store.wakes.open(it) }
        entries.filter { entry ->
            val challenge = byId[entry.challengeId]
            if (challenge == null) entry.dueAtMillis <= now else !challenge.isOpen
        }.forEach { store.due.forget(it) }
        unindexed.size to unrecorded.size
    }

    /** Delivers receipts a failed or interrupted wake left pending. */
    suspend fun redeliverDue(now: Long): List<SettlementReceipt> = withContext(NonCancellable) {
        val pending = store.wakes.all().filter { it.phase != WakePhase.Delivered }
        val delivered = mutableListOf<SettlementReceipt>()
        val failures = pending.mapNotNull { wake -> attempt { deliver(wake, now)?.let(delivered::add) } }
        failures.firstOrNull()?.let { throw it }
        delivered
    }

    private suspend fun visit(
        entry: DueEntry,
        now: Long,
        settled: MutableList<Challenge>,
        failures: MutableList<Throwable>,
    ) {
        val current = store.find(entry.challengeId) ?: return store.due.forget(entry)
        when {
            !current.isOpen -> {
                SettlementReceipt.of(current)?.let { store.wakes.open(it) }
                store.due.forget(entry)
            }
            current.dueAtMillis != entry.dueAtMillis -> {
                store.due.track(current)
                store.due.forget(entry)
            }
            current.expiresAtMillis <= now -> {
                val expiring: (Challenge) -> Boolean = { it.expiresAtMillis <= now }
                settleAutomatic(current, ChallengeLifecycle.expire, now, expiring)?.let(settled::add)
            }
            else -> refresh(current, now)?.let(failures::add)
        }
    }

    /** A lapsed lease hands the challenge back to the queue and an ended deferral surfaces it; both push it again. */
    private suspend fun refresh(current: Challenge, now: Long): Throwable? {
        val lapsed = (current.leaseUntilMillis ?: Long.MAX_VALUE) <= now
        val surfaced = (current.deferredUntilMillis ?: Long.MAX_VALUE) <= now
        if (!lapsed && !surfaced) return null
        var updated = current.copy(revision = current.revision + 1)
        if (lapsed) {
            updated = updated.copy(
                phase = ChallengeLifecycle.next(current.phase, ChallengeLifecycle.release) ?: current.phase,
                claimedBy = null,
                claimedPrincipal = null,
                leaseUntilMillis = null,
            )
        }
        if (surfaced) updated = updated.copy(deferredUntilMillis = null)
        val saved = try {
            store.compareAndSet(current, current.revision, updated)
        } catch (_: RevisionConflict) {
            return null
        }
        return attempt { store.due.track(saved, current) } ?: attempt { pushDispatch.push(saved) }
    }

    private suspend fun supersede(
        source: ChallengeSource,
        requester: PrincipalRef?,
        now: Long,
        settled: MutableList<Challenge>,
    ) {
        settleMatching(ChallengeLifecycle.supersede, now, settled) { current ->
            (requester == null || current.requester == requester) && current.source?.let(source::supersedes) == true
        }
    }

    /**
     * A settlement stands once its CAS lands, so a caller's resolve does not fail because the workflow could not be
     * woken: that receipt stays pending for the timer, and an unrecorded one keeps its due entry for the sweep. The
     * timer's own batches surface their first wake failure.
     */
    private suspend fun wake(
        challenge: Challenge,
        secret: EphemeralSecret? = null,
        failedWakeStaysPending: Boolean = false,
    ) {
        val unstored = attempt { if (secret == null) store.removeSecret(challenge.id) else store.saveSecret(secret) }
        var ledger: ChallengeWake? = null
        val unrecorded = attempt { ledger = SettlementReceipt.of(challenge)?.let { store.wakes.open(it) } }
        if (unrecorded == null) attempt { store.due.forget(challenge) }
        val unwoken = ledger?.let { recorded -> attempt { deliver(recorded) } }
        (unstored ?: (unrecorded ?: unwoken)?.takeUnless { failedWakeStaysPending })?.let { throw it }
    }

    /** Null when another claimant holds the receipt or it was already delivered; a sink failure leaves it pending. */
    private suspend fun deliver(wake: ChallengeWake, now: Long = clock()): SettlementReceipt? {
        val claimed = store.wakes.claim(wake, now) ?: return null
        var acknowledged = false
        try {
            signalSink.onSettled(claimed.receipt)
            acknowledged = store.wakes.acknowledge(claimed)
        } finally {
            if (!acknowledged) store.wakes.release(claimed)
        }
        return claimed.receipt
    }

    private suspend fun <T> withWakeups(block: suspend (MutableList<Challenge>) -> T): T =
        withContext(NonCancellable) {
            val settled = mutableListOf<Challenge>()
            val wakeFailure: Throwable?
            val result = try {
                block(settled)
            } finally {
                wakeFailure = settled.mapNotNull { challenge -> attempt { wake(challenge) } }.firstOrNull()
            }
            wakeFailure?.let { throw it }
            result
        }

    private suspend fun attempt(block: suspend () -> Unit): Throwable? = try {
        runCatchingCancellable { block() }.exceptionOrNull()
    } catch (cancelled: CancellationException) {
        cancelled
    }

    private suspend fun settleMatching(
        move: Move.To<ChallengePhase>,
        now: Long,
        settled: MutableList<Challenge>,
        matches: (Challenge) -> Boolean,
    ) {
        for (current in store.all().filter(matches)) {
            settleAutomatic(current, move, now, matches)?.let(settled::add)
        }
    }

    private suspend fun settleAutomatic(
        initial: Challenge,
        move: Move.To<ChallengePhase>,
        now: Long,
        matches: (Challenge) -> Boolean,
    ): Challenge? {
        var current = initial
        while (matches(current)) {
            val phase = ChallengeLifecycle.next(current.phase, move) ?: return null
            val updated = current.copy(
                phase = phase,
                resolvedAtMillis = now,
                revision = current.revision + 1,
                hasEphemeralCode = false,
            )
            try {
                return store.compareAndSet(current, current.revision, updated.sealedAfter(current))
            } catch (conflict: RevisionConflict) {
                if (conflict.actual == current.revision) throw conflict
                current = store.find(current.id) ?: return null
            }
        }
        return null
    }
}

/** The terminal transition records its own revision, which keys the receipt and survives later code reads. */
private fun Challenge.sealedAfter(current: Challenge): Challenge =
    if (current.isOpen && !isOpen) copy(settledRevision = revision) else this

internal fun stale(id: String, expected: Long, actual: Long): Nothing = refuse(
    Problem.RevisionConflict(id, expected, actual), 409, "Challenge revision has changed.",
)

internal fun refuse(problem: Problem, status: Int, message: String): Nothing =
    reject<Problem>(problem, status, message)
