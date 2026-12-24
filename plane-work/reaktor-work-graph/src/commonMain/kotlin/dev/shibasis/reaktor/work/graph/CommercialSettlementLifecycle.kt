package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.state.StateMachine
import kotlinx.serialization.Serializable

/** Track A — Work lifecycle for commercial engagements. */
@Serializable
enum class WorkTrackState {
    Proposed,
    Agreed,
    Active,
    Delivered,
    InReview,
    RevisionRequested,
    Accepted,
    Discharged,
    Disputed,
    Resolved,
}

/** Track B — Funding lifecycle for escrowed commercial milestones. */
@Serializable
enum class FundingTrackState {
    Unfunded,
    Authorized,
    Reserved,
    Releasable,
    Released,
    Refundable,
    Refunded,
    Disputed,
    Allocated,
}

/** Track C — External settlement provider transfer lifecycle. */
@Serializable
enum class ProviderTransferState {
    Unsubmitted,
    Submitted,
    Pending,
    Confirmed,
    Reconciled,
    Failed,
    Reversed,
}

/** Track A state machine: verifiable via [assertValid] and exportable to TLA+. */
object WorkTrackMachine : StateMachine<WorkTrackState>(
    states = WorkTrackState.entries,
    entry = setOf(WorkTrackState.Proposed),
    finals = setOf(WorkTrackState.Discharged, WorkTrackState.Resolved),
) {
    val agree by move(WorkTrackState.Proposed, into = WorkTrackState.Agreed)
    val start by move(WorkTrackState.Agreed, into = WorkTrackState.Active)
    val deliver by move(WorkTrackState.Active, into = WorkTrackState.Delivered)
    val openReview by move(WorkTrackState.Delivered, into = WorkTrackState.InReview)
    val requestRevision by move(WorkTrackState.InReview, into = WorkTrackState.RevisionRequested)
    val resumeWork by move(WorkTrackState.RevisionRequested, into = WorkTrackState.Active)
    val accept by move(WorkTrackState.InReview, into = WorkTrackState.Accepted)
    val discharge by move(WorkTrackState.Accepted, into = WorkTrackState.Discharged)
    val dispute by move(WorkTrackState.InReview, into = WorkTrackState.Disputed)
    val resolve by move(WorkTrackState.Disputed, into = WorkTrackState.Resolved)
}

/** Track B state machine: verifiable via [assertValid] and exportable to TLA+. */
object FundingTrackMachine : StateMachine<FundingTrackState>(
    states = FundingTrackState.entries,
    entry = setOf(FundingTrackState.Unfunded),
    finals = setOf(FundingTrackState.Released, FundingTrackState.Refunded, FundingTrackState.Allocated),
) {
    val authorize by move(FundingTrackState.Unfunded, into = FundingTrackState.Authorized)
    val reserve by move(FundingTrackState.Authorized, into = FundingTrackState.Reserved)
    val markReleasable by move(FundingTrackState.Reserved, into = FundingTrackState.Releasable)
    val release by move(FundingTrackState.Releasable, into = FundingTrackState.Released)
    val markRefundable by move(FundingTrackState.Reserved, into = FundingTrackState.Refundable)
    val refund by move(FundingTrackState.Refundable, into = FundingTrackState.Refunded)
    val dispute by move(FundingTrackState.Reserved, into = FundingTrackState.Disputed)
    val allocate by move(FundingTrackState.Disputed, into = FundingTrackState.Allocated)
}

/** Track C state machine: verifiable via [assertValid] and exportable to TLA+. */
object ProviderTransferMachine : StateMachine<ProviderTransferState>(
    states = ProviderTransferState.entries,
    entry = setOf(ProviderTransferState.Unsubmitted),
    finals = setOf(ProviderTransferState.Failed, ProviderTransferState.Reversed),
) {
    val submit by move(ProviderTransferState.Unsubmitted, into = ProviderTransferState.Submitted)
    val markPending by move(ProviderTransferState.Submitted, into = ProviderTransferState.Pending)
    val confirm by move(ProviderTransferState.Pending, into = ProviderTransferState.Confirmed)
    val fail by move(ProviderTransferState.Pending, into = ProviderTransferState.Failed)
    val reconcile by move(ProviderTransferState.Confirmed, into = ProviderTransferState.Reconciled)
    val reverse by move(
        ProviderTransferState.Confirmed to ProviderTransferState.Reversed,
        ProviderTransferState.Reconciled to ProviderTransferState.Reversed,
    )
}

/** Real money remains explicitly gated off in v1; only the deterministic simulated provider is active. */
@Serializable
enum class SettlementExecutionMode {
    SimulatedOnly,
    LiveDisabled,
}

@Serializable
enum class LedgerEntryKind {
    FundAuthorized,
    TransferConfirmed,
    TransferReversed,
    RefundConfirmed,
    AuthorizedCost,
    CurrencyExchangeOut,
    CurrencyExchangeIn,
}

/** Append-only financial ledger entry. Historical entries are never mutated or deleted. */
@Serializable
data class SettlementLedgerEntry(
    val sequence: Long,
    val milestoneId: String,
    val currency: String,
    val kind: LedgerEntryKind,
    val amountMinor: Long,
    val termsDigest: String,
    val providerEventId: String,
    val atMs: Long,
    val note: String = "",
)

/** Explicit currency conversion record required before summing across currencies (EC-03). */
@Serializable
data class CurrencyExchangeTransaction(
    val exchangeId: String,
    val sourceCurrency: String,
    val targetCurrency: String,
    val sourceAmountMinor: Long,
    val targetAmountMinor: Long,
    val feeSourceMinor: Long,
    val roundingResidualSourceMinor: Long,
    val rateNumerator: Long,
    val rateDenominator: Long,
    val atMs: Long,
) {
    init {
        require(sourceCurrency != targetCurrency) { "exchange requires distinct currencies" }
        require(sourceAmountMinor > 0L && targetAmountMinor > 0L) { "exchange amounts must be positive" }
        require(feeSourceMinor >= 0L && roundingResidualSourceMinor >= 0L) { "fees and residual cannot be negative" }
        require(rateNumerator > 0L && rateDenominator > 0L) { "exchange rate must be positive" }
        val netSource = sourceAmountMinor - feeSourceMinor - roundingResidualSourceMinor
        require(netSource > 0L) { "net converted source amount must be positive" }
        val expectedTarget = (netSource * rateNumerator) / rateDenominator
        require(expectedTarget == targetAmountMinor) {
            "exchange does not conserve value: expected $expectedTarget, got $targetAmountMinor"
        }
    }
}

/** Per-currency conservation totals: F = H + P + R + C. */
@Serializable
data class CurrencyConservationSnapshot(
    val currency: String,
    val fundedMinor: Long,
    val heldMinor: Long,
    val netPaidMinor: Long,
    val refundedMinor: Long,
    val authorizedCostMinor: Long,
) {
    val conserved: Boolean
        get() = fundedMinor >= 0L &&
            heldMinor >= 0L &&
            netPaidMinor >= 0L &&
            refundedMinor >= 0L &&
            authorizedCostMinor >= 0L &&
            fundedMinor == heldMinor + netPaidMinor + refundedMinor + authorizedCostMinor
}

@Serializable
data class MilestoneSettlementState(
    val milestoneId: String,
    val termsDigest: String,
    val currency: String,
    val authorizedMinor: Long,
    val workState: WorkTrackState = WorkTrackState.Proposed,
    val fundingState: FundingTrackState = FundingTrackState.Unfunded,
    val transferState: ProviderTransferState = ProviderTransferState.Unsubmitted,
    val dispositionRecorded: Boolean = false,
    val authoritySequence: Long = 0L,
    val reversalVisible: Boolean = false,
    val grantsRevokedAfterFunding: Boolean = false,
    val supersededIssuanceIds: Set<String> = emptySet(),
    val activeIssuanceId: String? = null,
)

sealed interface SettlementResult {
    data class Applied(
        val milestone: MilestoneSettlementState,
        val conservation: CurrencyConservationSnapshot,
        val duplicate: Boolean = false,
    ) : SettlementResult

    data class Rejected(val code: String, val reason: String) : SettlementResult
}

/**
 * Deterministic three-track commercial settlement engine backed by an append-only ledger.
 *
 * Enforces:
 * - Real-money execution disabled ([SettlementExecutionMode.SimulatedOnly])
 * - Per-currency conservation F = H + P + R + C
 * - Idempotent provider event ingestion (duplicates and reordered events never double-pay)
 * - Append-only reversal entries keeping post-reconciliation reversals visible (EC-14)
 * - Monotonic cross-organization sequence ordering (EC-12) and supersession replay defense (EC-11)
 */
class SimulatedSettlementLedger(
    private val mode: SettlementExecutionMode = SettlementExecutionMode.SimulatedOnly,
) {
    private val milestones = LinkedHashMap<String, MilestoneSettlementState>()
    private val entries = mutableListOf<SettlementLedgerEntry>()
    private val seenProviderEvents = LinkedHashSet<String>()
    private val exchanges = mutableListOf<CurrencyExchangeTransaction>()

    fun ledgerEntries(): List<SettlementLedgerEntry> = entries.toList()

    fun exchanges(): List<CurrencyExchangeTransaction> = exchanges.toList()

    fun milestone(id: String): MilestoneSettlementState? = milestones[id]

    fun requireRealMoneyDisabled(): SettlementResult? =
        if (mode != SettlementExecutionMode.SimulatedOnly) {
            SettlementResult.Rejected("REAL_MONEY_DISABLED", "Real-money settlement is disabled in v1")
        } else {
            null
        }

    fun registerMilestone(
        milestoneId: String,
        termsDigest: String,
        currency: String,
        authorizedMinor: Long,
    ): SettlementResult {
        requireRealMoneyDisabled()?.let { return it }
        if (milestoneId in milestones) {
            return SettlementResult.Rejected("DUPLICATE_MILESTONE", "Milestone $milestoneId already exists")
        }
        if (termsDigest.isBlank() || currency.isBlank() || authorizedMinor < 0L) {
            return SettlementResult.Rejected("INVALID_TERMS", "Milestone terms require digest, currency, and non-negative amount")
        }
        val state = MilestoneSettlementState(milestoneId, termsDigest, currency, authorizedMinor)
        milestones[milestoneId] = state
        return SettlementResult.Applied(state, conservationFor(milestoneId))
    }

    fun authorizeAndReserveFunding(
        milestoneId: String,
        amountMinor: Long,
        termsDigest: String,
        providerEventId: String,
        atMs: Long,
    ): SettlementResult {
        requireRealMoneyDisabled()?.let { return it }
        val current = milestones[milestoneId]
            ?: return SettlementResult.Rejected("UNKNOWN_MILESTONE", "Unknown milestone $milestoneId")
        if (providerEventId in seenProviderEvents) {
            return SettlementResult.Applied(current, conservationFor(milestoneId), duplicate = true)
        }
        if (current.termsDigest != termsDigest) {
            return SettlementResult.Rejected("TERMS_MISMATCH", "Funding authorization digest does not match agreed terms")
        }
        if (amountMinor <= 0L || amountMinor != current.authorizedMinor) {
            return SettlementResult.Rejected("INVALID_FUNDING_AMOUNT", "Funding must match authorized milestone amount")
        }
        val authorized = FundingTrackMachine.next(current.fundingState, FundingTrackMachine.authorize)
            ?: return SettlementResult.Rejected("INVALID_FUNDING_STATE", "Cannot authorize from ${current.fundingState}")
        val reserved = FundingTrackMachine.next(authorized, FundingTrackMachine.reserve)
            ?: return SettlementResult.Rejected("INVALID_FUNDING_STATE", "Cannot reserve from $authorized")
        seenProviderEvents += providerEventId
        appendEntry(milestoneId, current.currency, LedgerEntryKind.FundAuthorized, amountMinor, termsDigest, providerEventId, atMs)
        val updated = current.copy(fundingState = reserved)
        milestones[milestoneId] = updated
        return verifiedApplied(updated)
    }

    fun revokeGrantAfterFunding(milestoneId: String): SettlementResult {
        val current = milestones[milestoneId]
            ?: return SettlementResult.Rejected("UNKNOWN_MILESTONE", "Unknown milestone $milestoneId")
        val updated = current.copy(grantsRevokedAfterFunding = true)
        milestones[milestoneId] = updated
        return SettlementResult.Applied(updated, conservationFor(milestoneId))
    }

    fun advanceWork(milestoneId: String, nextState: WorkTrackState, authoritySequence: Long): SettlementResult {
        val current = milestones[milestoneId]
            ?: return SettlementResult.Rejected("UNKNOWN_MILESTONE", "Unknown milestone $milestoneId")
        if (authoritySequence <= current.authoritySequence) {
            return SettlementResult.Rejected("OUT_OF_ORDER_SEQUENCE", "Stale or reordered sequence $authoritySequence")
        }
        if (!WorkTrackMachine.allows(current.workState, nextState)) {
            return SettlementResult.Rejected("INVALID_WORK_MOVE", "Illegal work transition ${current.workState} -> $nextState")
        }
        val fundingNext = when {
            nextState == WorkTrackState.Accepted && current.fundingState == FundingTrackState.Reserved ->
                FundingTrackState.Releasable
            nextState == WorkTrackState.Disputed && current.fundingState == FundingTrackState.Reserved ->
                FundingTrackState.Disputed
            else -> current.fundingState
        }
        val updated = current.copy(
            workState = nextState,
            fundingState = fundingNext,
            authoritySequence = authoritySequence,
        )
        milestones[milestoneId] = updated
        return SettlementResult.Applied(updated, conservationFor(milestoneId))
    }

    fun submitTransfer(
        milestoneId: String,
        amountMinor: Long,
        termsDigest: String,
        providerEventId: String,
        atMs: Long,
    ): SettlementResult {
        requireRealMoneyDisabled()?.let { return it }
        val current = milestones[milestoneId]
            ?: return SettlementResult.Rejected("UNKNOWN_MILESTONE", "Unknown milestone $milestoneId")
        if (providerEventId in seenProviderEvents) {
            return SettlementResult.Applied(current, conservationFor(milestoneId), duplicate = true)
        }
        if (current.termsDigest != termsDigest) {
            return SettlementResult.Rejected("TERMS_MISMATCH", "Transfer instruction terms digest mismatch")
        }
        if (current.fundingState != FundingTrackState.Releasable && current.fundingState != FundingTrackState.Disputed) {
            return SettlementResult.Rejected("UNFUNDED_OR_LOCKED", "Funding state ${current.fundingState} cannot submit transfer")
        }
        if (current.dispositionRecorded) {
            return SettlementResult.Rejected("ALREADY_DISPOSED", "Milestone $milestoneId already has a disposition")
        }
        val snapshot = conservationFor(milestoneId)
        if (amountMinor <= 0L || amountMinor > snapshot.heldMinor) {
            return SettlementResult.Rejected("EXCEEDS_FUNDING", "Transfer $amountMinor exceeds held funds ${snapshot.heldMinor}")
        }
        val submitted = ProviderTransferMachine.next(current.transferState, ProviderTransferMachine.submit)
            ?: return SettlementResult.Rejected("INVALID_TRANSFER_STATE", "Cannot submit from ${current.transferState}")
        val pending = ProviderTransferMachine.next(submitted, ProviderTransferMachine.markPending) ?: submitted
        seenProviderEvents += providerEventId
        val updated = current.copy(transferState = pending)
        milestones[milestoneId] = updated
        return SettlementResult.Applied(updated, snapshot)
    }

    fun confirmTransfer(
        milestoneId: String,
        amountMinor: Long,
        authorizedCostMinor: Long = 0L,
        termsDigest: String,
        providerEventId: String,
        atMs: Long,
    ): SettlementResult {
        requireRealMoneyDisabled()?.let { return it }
        val current = milestones[milestoneId]
            ?: return SettlementResult.Rejected("UNKNOWN_MILESTONE", "Unknown milestone $milestoneId")
        if (providerEventId in seenProviderEvents) {
            return SettlementResult.Applied(current, conservationFor(milestoneId), duplicate = true)
        }
        if (current.termsDigest != termsDigest) {
            return SettlementResult.Rejected("TERMS_MISMATCH", "Confirmation terms digest mismatch")
        }
        if (current.dispositionRecorded) {
            return SettlementResult.Rejected("ALREADY_DISPOSED", "Milestone $milestoneId already disposed")
        }
        val snapshot = conservationFor(milestoneId)
        if (amountMinor < 0L || authorizedCostMinor < 0L || amountMinor + authorizedCostMinor > snapshot.heldMinor) {
            return SettlementResult.Rejected("EXCEEDS_FUNDING", "Confirmed payout plus cost exceeds held funds")
        }
        val confirmed = ProviderTransferMachine.next(current.transferState, ProviderTransferMachine.confirm)
            ?: return SettlementResult.Rejected("INVALID_TRANSFER_STATE", "Cannot confirm from ${current.transferState}")
        seenProviderEvents += providerEventId
        if (amountMinor > 0L) {
            appendEntry(milestoneId, current.currency, LedgerEntryKind.TransferConfirmed, amountMinor, termsDigest, providerEventId, atMs)
        }
        if (authorizedCostMinor > 0L) {
            appendEntry(milestoneId, current.currency, LedgerEntryKind.AuthorizedCost, authorizedCostMinor, termsDigest, "$providerEventId:cost", atMs)
        }
        val remaining = snapshot.heldMinor - amountMinor - authorizedCostMinor
        if (remaining > 0L) {
            appendEntry(milestoneId, current.currency, LedgerEntryKind.RefundConfirmed, remaining, termsDigest, "$providerEventId:refund", atMs)
        }
        val nextFunding = if (current.fundingState == FundingTrackState.Disputed) {
            FundingTrackState.Allocated
        } else {
            FundingTrackState.Released
        }
        val nextWork = if (current.workState == WorkTrackState.Accepted) WorkTrackState.Discharged else current.workState
        val updated = current.copy(
            workState = nextWork,
            fundingState = nextFunding,
            transferState = confirmed,
            dispositionRecorded = true,
        )
        milestones[milestoneId] = updated
        return verifiedApplied(updated)
    }

    fun reconcileTransfer(milestoneId: String, providerEventId: String): SettlementResult {
        val current = milestones[milestoneId]
            ?: return SettlementResult.Rejected("UNKNOWN_MILESTONE", "Unknown milestone $milestoneId")
        if (providerEventId in seenProviderEvents) {
            return SettlementResult.Applied(current, conservationFor(milestoneId), duplicate = true)
        }
        val reconciled = ProviderTransferMachine.next(current.transferState, ProviderTransferMachine.reconcile)
            ?: return SettlementResult.Rejected("INVALID_TRANSFER_STATE", "Cannot reconcile from ${current.transferState}")
        seenProviderEvents += providerEventId
        val updated = current.copy(transferState = reconciled)
        milestones[milestoneId] = updated
        return verifiedApplied(updated)
    }

    /**
     * Records a provider reversal after confirmation or reconciliation as an append-only correcting entry.
     * Historical entries remain immutable and reversal visibility stays true (EC-14).
     */
    fun reverseTransfer(
        milestoneId: String,
        reversedMinor: Long,
        providerEventId: String,
        atMs: Long,
        reason: String,
    ): SettlementResult {
        val current = milestones[milestoneId]
            ?: return SettlementResult.Rejected("UNKNOWN_MILESTONE", "Unknown milestone $milestoneId")
        if (providerEventId in seenProviderEvents) {
            return SettlementResult.Applied(current, conservationFor(milestoneId), duplicate = true)
        }
        val snapshot = conservationFor(milestoneId)
        if (reversedMinor <= 0L || reversedMinor > snapshot.netPaidMinor) {
            return SettlementResult.Rejected("INVALID_REVERSAL", "Cannot reverse $reversedMinor when net paid is ${snapshot.netPaidMinor}")
        }
        val reversed = ProviderTransferMachine.next(current.transferState, ProviderTransferMachine.reverse)
            ?: return SettlementResult.Rejected("INVALID_TRANSFER_STATE", "Cannot reverse from ${current.transferState}")
        seenProviderEvents += providerEventId
        appendEntry(
            milestoneId = milestoneId,
            currency = current.currency,
            kind = LedgerEntryKind.TransferReversed,
            amountMinor = reversedMinor,
            termsDigest = current.termsDigest,
            providerEventId = providerEventId,
            atMs = atMs,
            note = reason,
        )
        val updated = current.copy(transferState = reversed, reversalVisible = true)
        milestones[milestoneId] = updated
        return verifiedApplied(updated)
    }

    fun recordExchange(tx: CurrencyExchangeTransaction): SettlementResult {
        requireRealMoneyDisabled()?.let { return it }
        if (exchanges.any { it.exchangeId == tx.exchangeId }) {
            return SettlementResult.Rejected("DUPLICATE_EXCHANGE", "Exchange ${tx.exchangeId} already recorded")
        }
        exchanges += tx
        appendEntry("fx:${tx.exchangeId}", tx.sourceCurrency, LedgerEntryKind.CurrencyExchangeOut, tx.sourceAmountMinor, tx.exchangeId, "${tx.exchangeId}:out", tx.atMs)
        appendEntry("fx:${tx.exchangeId}", tx.targetCurrency, LedgerEntryKind.CurrencyExchangeIn, tx.targetAmountMinor, tx.exchangeId, "${tx.exchangeId}:in", tx.atMs)
        return SettlementResult.Applied(
            milestone = MilestoneSettlementState("fx:${tx.exchangeId}", tx.exchangeId, tx.targetCurrency, tx.targetAmountMinor),
            conservation = CurrencyConservationSnapshot(tx.targetCurrency, tx.targetAmountMinor, tx.targetAmountMinor, 0L, 0L, 0L),
        )
    }

    fun recordIssuance(milestoneId: String, issuanceId: String, supersedesId: String? = null): SettlementResult {
        val current = milestones[milestoneId]
            ?: return SettlementResult.Rejected("UNKNOWN_MILESTONE", "Unknown milestone $milestoneId")
        if (issuanceId in current.supersededIssuanceIds) {
            return SettlementResult.Rejected("REPLAYED_SUPERSEDED", "Issuance $issuanceId was already superseded")
        }
        val nextSuperseded = current.supersededIssuanceIds + setOfNotNull(supersedesId, current.activeIssuanceId?.takeIf { it != issuanceId })
        val updated = current.copy(activeIssuanceId = issuanceId, supersededIssuanceIds = nextSuperseded)
        milestones[milestoneId] = updated
        return SettlementResult.Applied(updated, conservationFor(milestoneId))
    }

    fun conservationFor(milestoneId: String): CurrencyConservationSnapshot {
        val milestone = milestones.getValue(milestoneId)
        val rows = entries.filter { it.milestoneId == milestoneId && it.currency == milestone.currency }
        var funded = 0L
        var paid = 0L
        var refunded = 0L
        var costs = 0L
        for (row in rows) {
            when (row.kind) {
                LedgerEntryKind.FundAuthorized -> funded += row.amountMinor
                LedgerEntryKind.TransferConfirmed -> paid += row.amountMinor
                LedgerEntryKind.TransferReversed -> paid -= row.amountMinor
                LedgerEntryKind.RefundConfirmed -> refunded += row.amountMinor
                LedgerEntryKind.AuthorizedCost -> costs += row.amountMinor
                LedgerEntryKind.CurrencyExchangeOut, LedgerEntryKind.CurrencyExchangeIn -> Unit
            }
        }
        val held = funded - paid - refunded - costs
        return CurrencyConservationSnapshot(milestone.currency, funded, held, paid, refunded, costs)
    }

    fun totalsByCurrency(): Map<String, CurrencyConservationSnapshot> =
        milestones.values.groupBy { it.currency }.mapValues { (currency, list) ->
            var funded = 0L
            var held = 0L
            var paid = 0L
            var refunded = 0L
            var costs = 0L
            for (item in list) {
                val snap = conservationFor(item.milestoneId)
                funded += snap.fundedMinor
                held += snap.heldMinor
                paid += snap.netPaidMinor
                refunded += snap.refundedMinor
                costs += snap.authorizedCostMinor
            }
            CurrencyConservationSnapshot(currency, funded, held, paid, refunded, costs)
        }

    private fun verifiedApplied(updated: MilestoneSettlementState): SettlementResult {
        val conservation = conservationFor(updated.milestoneId)
        check(conservation.conserved) { "Financial conservation violated for ${updated.milestoneId}: $conservation" }
        return SettlementResult.Applied(updated, conservation)
    }

    private fun appendEntry(
        milestoneId: String,
        currency: String,
        kind: LedgerEntryKind,
        amountMinor: Long,
        termsDigest: String,
        providerEventId: String,
        atMs: Long,
        note: String = "",
    ) {
        entries += SettlementLedgerEntry(
            sequence = entries.size + 1L,
            milestoneId = milestoneId,
            currency = currency,
            kind = kind,
            amountMinor = amountMinor,
            termsDigest = termsDigest,
            providerEventId = providerEventId,
            atMs = atMs,
            note = note,
        )
    }
}
