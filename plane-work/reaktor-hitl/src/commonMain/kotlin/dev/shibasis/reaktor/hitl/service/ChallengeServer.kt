package dev.shibasis.reaktor.hitl.service

import dev.shibasis.reaktor.db.WatchCursor
import dev.shibasis.reaktor.hitl.api.CancelChallenge
import dev.shibasis.reaktor.hitl.api.ChallengeFeed
import dev.shibasis.reaktor.hitl.api.ChallengeFeedPage
import dev.shibasis.reaktor.hitl.api.ChallengeService
import dev.shibasis.reaktor.hitl.api.ClaimChallenge
import dev.shibasis.reaktor.hitl.api.DeferChallenge
import dev.shibasis.reaktor.hitl.api.ListChallenges
import dev.shibasis.reaktor.hitl.api.OpenChallenge
import dev.shibasis.reaktor.hitl.api.Problem
import dev.shibasis.reaktor.hitl.api.ReadCode
import dev.shibasis.reaktor.hitl.api.RelayCode
import dev.shibasis.reaktor.hitl.model.Challenge
import dev.shibasis.reaktor.hitl.model.ChallengeKind
import dev.shibasis.reaktor.hitl.model.ChallengeLifecycle
import dev.shibasis.reaktor.hitl.model.ChallengePhase
import dev.shibasis.reaktor.hitl.model.ChallengeSource
import dev.shibasis.reaktor.hitl.model.EphemeralCode
import dev.shibasis.reaktor.hitl.model.OtpChannel
import dev.shibasis.reaktor.hitl.model.SettlementReceipt
import dev.shibasis.reaktor.hitl.producer.ChallengeProducers
import dev.shibasis.reaktor.hitl.store.ChallengeStore
import dev.shibasis.reaktor.hitl.store.EphemeralSecret
import dev.shibasis.reaktor.hitl.store.RevisionConflict
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.state.Move
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlin.time.Clock

fun interface ChallengeGate {
    suspend fun authenticate(): Operator?
}

fun interface PushDispatch {
    suspend fun push(challenge: Challenge)
}

/** Resumes the waiting workflow once per [SettlementReceipt.id]; a delivery that throws is repeated by the timer. */
fun interface WorkflowSignalSink {
    suspend fun onSettled(receipt: SettlementReceipt)
}

class ChallengeServer(
    private val store: ChallengeStore,
    private val gate: ChallengeGate,
    private val pushDispatch: PushDispatch = PushDispatch {},
    signalSink: WorkflowSignalSink = WorkflowSignalSink {},
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val producers: ChallengeProducers = ChallengeProducers.Standard,
) : ChallengeService() {
    private val settlement = ChallengeSettlement(store, signalSink, pushDispatch, clock)

    override val list = super.list.handle { request -> feed(requireOperator(), request, store.all()) }
    override val open = super.open.handle { request -> opened(requireOperator(), request) }
    override val claim = super.claim.handle { request -> claimed(requireOperator(), request) }
    override val resolve = super.resolve.handle { request ->
        val move = ChallengeLifecycle.resolve
        settleAs(requireOperator(), request.id, request.note, request.expectedRevision, move, request.commandKey)
    }
    override val relayCode = super.relayCode.handle { request -> relayed(requireOperator(), request) }
    override val readCode = super.readCode.handle { request -> revealed(requireOperator(), request) }
    override val decline = super.decline.handle { request ->
        settled(requireOperator(), request, ChallengeLifecycle.decline)
    }
    override val defer = super.defer.handle { request -> deferred(requireOperator(), request) }
    override val cancel = super.cancel.handle { request ->
        settled(requireOperator(), request, ChallengeLifecycle.cancel)
    }

    fun watch(request: ListChallenges = ListChallenges()): Flow<ChallengeFeed> = store.watch()
        .map { feed(requireOperator(), request, it) }
        .distinctUntilChanged()

    /**
     * Pages carry the cursor they are current through. A watcher that reconnects with its last cursor resumes without
     * a redundant snapshot; a cursor from another host lifetime starts from a fresh one.
     */
    fun watchFrom(
        request: ListChallenges = ListChallenges(),
        resumeAfter: WatchCursor? = null,
    ): Flow<ChallengeFeedPage> = flow {
        var last: ChallengeFeed? = null
        store.watchFrom(resumeAfter).collect { snapshot ->
            val feed = feed(requireOperator(), request, snapshot.challenges)
            if (feed != last) {
                last = feed
                emit(ChallengeFeedPage(snapshot.cursor, feed))
            }
        }
    }

    /**
     * The host's timer invokes this independently of reads. It reads the due index: it expires challenges, hands
     * lapsed claim leases back to the queue and surfaces ended deferrals. Every terminal CAS issues one receipt; this
     * also delivers receipts whose wake failed or whose host stopped before acknowledging it.
     */
    suspend fun expireDue(now: Long = clock()): List<Challenge> = settlement.expireDue(now)

    /** A full sweep that repairs the due index and the wake ledger; the first [expireDue] of a host runs it too. */
    suspend fun reconcile(now: Long = clock()): WakeReconciliation = settlement.reconcile(now)

    /** A trusted producer announces the replacement binding through this server-side entry point. */
    suspend fun supersedeBinding(source: ChallengeSource): List<Challenge> =
        settlement.supersedeBinding(source, clock())

    private suspend fun opened(operator: Operator, request: OpenChallenge): Challenge {
        val now = clock()
        val key = commandKey(request.commandKey)
        val draft = openedChallenge(operator, request, now, producers, key)
        val created = if (key.isEmpty()) {
            settlement.open(draft, now)
        } else {
            keyedOpen(operator, request, store.find(draft.id) ?: settlement.open(draft, now, keyed = true))
        }
        if (created.phase != ChallengePhase.Pending) return created
        pushDispatch.push(created)
        val notified = created.copy(
            phase = requireNotNull(ChallengeLifecycle.next(created.phase, ChallengeLifecycle.notify)),
            revision = created.revision + 1,
        )
        return try {
            store.compareAndSet(created, created.revision, notified)
        } catch (_: RevisionConflict) {
            loadChallenge(created.id)
        }
    }

    /** A keyed open replays only for the requester and kind that first used the key. */
    private fun keyedOpen(operator: Operator, request: OpenChallenge, stored: Challenge): Challenge {
        if (stored.requester != operator.principal || stored.kind != request.kind) {
            refuse(Problem.InvalidInput("commandKey"), 409, "Command key already opened a different challenge.")
        }
        return stored
    }

    /** Claiming again renews the holder's lease; a lapsed or unheld claim passes to the next operator who claims. */
    private suspend fun claimed(operator: Operator, request: ClaimChallenge): Challenge {
        val current = loadChallenge(request.id)
        authorize(operator, current, ChallengeLifecycle.claim)
        val key = commandKey(request.commandKey)
        replayedCommand(current, operator, key, CLAIM)?.let { return it }
        val now = clock()
        guardLease(current, operator, ChallengeLifecycle.claim, now)
        val from = ChallengeLifecycle.next(current.phase, ChallengeLifecycle.release) ?: current.phase
        val next = transition(current.copy(phase = from), ChallengeLifecycle.claim, request.expectedRevision, now)
        val updated = current.copy(
            phase = next,
            claimedBy = operator.name,
            claimedPrincipal = operator.principal,
            leaseUntilMillis = now + producers.policyFor(current.source?.producer).leaseMillis,
            deferredUntilMillis = null,
            revision = current.revision + 1,
        ).stamped(key, operator.principal, CLAIM)
        return keyed(current.id, operator, key, CLAIM) { settlement.commit(current, request.expectedRevision, updated) }
    }

    /** Deferral releases any claim and hides the challenge from attention feeds until it ends, within its policy. */
    private suspend fun deferred(operator: Operator, request: DeferChallenge): Challenge {
        val current = loadChallenge(request.id)
        authorize(operator, current, ChallengeLifecycle.claim)
        val key = commandKey(request.commandKey)
        replayedCommand(current, operator, key, DEFER)?.let { return it }
        val now = clock()
        guardLease(current, operator, ChallengeLifecycle.claim, now)
        val expected = request.expectedRevision
        if (expected != Challenge.UNSPECIFIED_REVISION && expected != current.revision) {
            stale(current.id, expected, current.revision)
        }
        if (!current.isOpen) refuse(Problem.IllegalMove(current.phase, DEFER), 409, "Challenge is already closed.")
        if (current.expiresAtMillis <= now) refuse(Problem.Expired(current.id), 410, "Challenge has expired.")
        val policy = producers.policyFor(current.source?.producer)
        if (current.deferrals >= policy.maxDeferrals) {
            refuse(Problem.IllegalMove(current.phase, DEFER), 409, "No deferrals remain for ${policy.producer}.")
        }
        val until = request.untilMillis
        if (until <= now || until >= current.expiresAtMillis || until - now > policy.maxDeferMillis) {
            refuse(Problem.InvalidInput("untilMillis"), 400, "A deferral ends after now, before expiry, within policy.")
        }
        val updated = current.copy(
            phase = ChallengeLifecycle.next(current.phase, ChallengeLifecycle.release) ?: current.phase,
            claimedBy = null,
            claimedPrincipal = null,
            leaseUntilMillis = null,
            deferredUntilMillis = until,
            deferrals = current.deferrals + 1,
            revision = current.revision + 1,
        ).stamped(key, operator.principal, DEFER)
        return keyed(current.id, operator, key, DEFER) { settlement.commit(current, request.expectedRevision, updated) }
    }

    private suspend fun relayed(operator: Operator, request: RelayCode): Challenge {
        val current = loadChallenge(request.id)
        authorize(operator, current, ChallengeLifecycle.resolve)
        if (replays(current, operator, ChallengeLifecycle.resolve, request.expectedRevision)) return current
        val key = commandKey(request.commandKey)
        replayedCommand(current, operator, key, RELAY)?.let { return it }
        guardLease(current, operator, ChallengeLifecycle.resolve, clock())
        if (current.kind != ChallengeKind.OtpRelay) {
            refuse(Problem.IllegalMove(current.phase, "relayCode"), 409, "Only OTP challenges accept a code.")
        }
        val code = request.code.trim()
        if (code.isEmpty()) refuse(Problem.InvalidInput("code"), 400, "OTP code is empty.")
        val now = clock()
        val next = transition(current, ChallengeLifecycle.resolve, request.expectedRevision, now)
        val ttl = current.otpChannel?.ttlMillis ?: OtpChannel.DEFAULT_TTL_MILLIS
        val secret = EphemeralSecret(current.id, code, now + ttl)
        val updated = finished(current, operator, next, request.note.ifBlank { CODE_RELAYED_NOTE }, now)
            .copy(hasEphemeralCode = true)
            .stamped(key, operator.principal, RELAY)
        return once(operator, ChallengeLifecycle.resolve, request.expectedRevision, current.id) {
            keyed(current.id, operator, key, RELAY) {
                settlement.commit(current, request.expectedRevision, updated, secret)
            }
        }
    }

    private suspend fun revealed(operator: Operator, request: ReadCode): EphemeralCode {
        val current = loadChallenge(request.id)
        if (current.requester != operator.principal && !operator.canReview(current)) {
            refuse(Problem.Forbidden("requester"), 403, "Only the requester or assigned human may read the code.")
        }
        val now = clock()
        val secret = when {
            !current.hasEphemeralCode || current.phase != ChallengePhase.Resolved -> null
            request.consume -> store.consumeSecret(current.id, now)
            else -> store.findSecret(current.id)
        }
        if (secret == null || secret.expiresAtMillis <= now) {
            refuse(Problem.Expired(current.id), 410, "Code has expired or was already consumed.")
        }
        if (request.consume) {
            val updated = current.copy(hasEphemeralCode = false, revision = current.revision + 1)
            settlement.commit(current, current.revision, updated)
        }
        return EphemeralCode(current.id, secret.code, ((secret.expiresAtMillis - now) / MILLIS_PER_SECOND).toInt())
    }

    private suspend fun settled(
        operator: Operator,
        request: CancelChallenge,
        move: Move.To<ChallengePhase>,
    ): Challenge = settleAs(operator, request.id, request.reason, request.expectedRevision, move, request.commandKey)

    private suspend fun settleAs(
        operator: Operator,
        id: String,
        note: String,
        expectedRevision: Long,
        move: Move.To<ChallengePhase>,
        rawKey: String = "",
    ): Challenge {
        val current = loadChallenge(id)
        authorize(operator, current, move)
        if (replays(current, operator, move, expectedRevision)) return current
        val key = commandKey(rawKey)
        replayedCommand(current, operator, key, move.name)?.let { return it }
        val now = clock()
        guardLease(current, operator, move, now)
        val next = transition(current, move, expectedRevision, now)
        val updated = finished(current, operator, next, note, now).stamped(key, operator.principal, move.name)
        return once(operator, move, expectedRevision, id) {
            keyed(id, operator, key, move.name) { settlement.commit(current, expectedRevision, updated) }
        }
    }

    /** A keyed command that lost its CAS to its own earlier attempt reads that attempt's result. */
    private suspend fun keyed(
        id: String,
        operator: Operator,
        key: String,
        move: String,
        commit: suspend () -> Challenge,
    ): Challenge = try {
        commit()
    } catch (conflict: Rejected) {
        if (key.isEmpty()) throw conflict
        replayedCommand(loadChallenge(id), operator, key, move) ?: throw conflict
    }

    /** A duplicate of the caller's own settlement that lost the CAS race reads the settlement that won it. */
    private suspend fun once(
        operator: Operator,
        move: Move.To<ChallengePhase>,
        expectedRevision: Long,
        id: String,
        commit: suspend () -> Challenge,
    ): Challenge = try {
        commit()
    } catch (conflict: Rejected) {
        loadChallenge(id).takeIf { replays(it, operator, move, expectedRevision) } ?: throw conflict
    }

    /** A caller retrying its own settlement after a lost reply reads that settlement instead of a conflict. */
    private fun replays(
        current: Challenge,
        operator: Operator,
        move: Move.To<ChallengePhase>,
        expectedRevision: Long,
    ): Boolean {
        val settled = current.settledRevision ?: return false
        return expectedRevision != Challenge.UNSPECIFIED_REVISION && settled == expectedRevision + 1 &&
            current.resolvedPrincipal == operator.principal &&
            ChallengeLifecycle.next(ChallengePhase.Pending, move) == current.phase
    }

    private fun finished(current: Challenge, operator: Operator, phase: ChallengePhase, note: String, now: Long) =
        current.copy(
            phase = phase,
            resolvedBy = operator.name,
            resolvedPrincipal = operator.principal,
            resolvedAtMillis = now,
            resolutionNote = note.trim(),
            hasEphemeralCode = false,
            revision = current.revision + 1,
        )

    private suspend fun loadChallenge(id: String): Challenge =
        store.find(id) ?: refuse(Problem.NotFound(id), 404, "No challenge $id.")

    private fun transition(
        current: Challenge,
        move: Move.To<ChallengePhase>,
        expectedRevision: Long,
        now: Long,
    ): ChallengePhase {
        if (expectedRevision != Challenge.UNSPECIFIED_REVISION && expectedRevision != current.revision) {
            stale(current.id, expectedRevision, current.revision)
        }
        if (current.isOpen && current.expiresAtMillis <= now) {
            refuse(Problem.Expired(current.id), 410, "Challenge has expired.")
        }
        return ChallengeLifecycle.next(current.phase, move) ?: refuse(
            Problem.IllegalMove(current.phase, move.name), 409, "Challenge is already ${current.phase.label}.",
        )
    }

    private suspend fun requireOperator(): Operator =
        gate.authenticate()?.takeIf { it.id.isNotBlank() && it.id == it.principal.id }
            ?: refuse(Problem.Unauthorized, 401, "Sign in to access HITL challenges.")

    private fun feed(operator: Operator, request: ListChallenges, challenges: List<Challenge>): ChallengeFeed {
        val now = clock()
        return ChallengeFeed(
            challenges.filter {
                (it.requester == operator.principal || operator.canReview(it)) &&
                    (request.includeClosed || it.isOpen) &&
                    (request.includeDeferred || !it.isDeferredAt(now))
            }.sortedWith(compareBy<Challenge> { !it.isOpen }.thenByDescending { it.createdAtMillis }.thenBy { it.id }),
        )
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
        const val CODE_RELAYED_NOTE = "One-time code relayed by human operator."
        const val CLAIM = "claim"
        const val DEFER = "defer"
        const val RELAY = "relayCode"
    }
}
