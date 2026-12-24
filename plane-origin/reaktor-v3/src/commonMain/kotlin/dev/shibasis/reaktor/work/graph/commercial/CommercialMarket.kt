@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.work.graph.commercial

import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Modality
import dev.shibasis.reaktor.work.graph.NEVER
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Party
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Uses
import dev.shibasis.reaktor.work.graph.View
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.factors
import dev.shibasis.reaktor.work.graph.refuse
import dev.shibasis.reaktor.work.graph.resources.Escrow

/**
 * Forms a versioned commercial contract with review-aware payment clocks and verifiable settlement predicates.
 * Preserves legacy [Party.contract] untouched for existing consumers.
 */
fun Party.commercialContract(
    terms: CommercialTerms,
    workConsequent: WorkId,
    money: WorkId?,
    now: Long,
    workerConsentedDigest: String = terms.canonicalDigest(),
    clientConsentedDigest: String = terms.canonicalDigest(),
    workAcceptance: WorkId? = null,
    existingWorkCommitment: WorkId? = null,
): Pair<CommercialContract, Outcome> {
    val digest = terms.canonicalDigest()
    val workId = existingWorkCommitment ?: graph.store.allocate()
    val paymentId = graph.store.allocate()
    val deliveredId = graph.store.allocate()
    val paidId = graph.store.allocate()
    val settlementId = graph.store.allocate()
    val escrowId = if (terms.nonCommercial) null else graph.store.allocate()
    val contract = CommercialContract(workId, paymentId, deliveredId, paidId, settlementId, escrowId, digest)
    val outcome = submit(now, key = workId) { view ->
        buildCommercialContract(
            view = view,
            contract = contract,
            terms = terms,
            workConsequent = workConsequent,
            workAcceptance = workAcceptance,
            money = money,
            workerConsentedDigest = workerConsentedDigest,
            clientConsentedDigest = clientConsentedDigest,
            existingWorkCommitment = existingWorkCommitment,
        )
    }
    return contract to outcome
}

/**
 * Admits an engine-verified settlement receipt update onto a commercial contract's settlement Subject.
 * Only the engine can admit external provider observations.
 */
fun Party.recordSettlementEvent(
    settlementSubject: WorkId,
    receipt: SettlementReceiptRecord,
    now: Long,
): Outcome = submit(now) { view ->
    val prior = view.get<Subject>(settlementSubject)
    val updated = prior.copy(extent = receipt.toJsonObject())
    buildObservation(view, settlementSubject, updated)
}

private fun Party.buildCommercialContract(
    view: View,
    contract: CommercialContract,
    terms: CommercialTerms,
    workConsequent: WorkId,
    workAcceptance: WorkId?,
    money: WorkId?,
    workerConsentedDigest: String,
    clientConsentedDigest: String,
    existingWorkCommitment: WorkId?,
): Patch {
    val scope = view.get<Grants>(grant).over
    validateCommercialFormation(view, terms, contract.termsDigest, money, workerConsentedDigest, clientConsentedDigest)
    val policy = buildCommercialPolicy(terms, contract.termsDigest)
    val writes = LinkedHashMap<WorkId, Element>()
    if (existingWorkCommitment == null) {
        writes[contract.work] = buildWorkCommitment(terms, workConsequent, workAcceptance, policy, scope)
    } else {
        validateExistingWork(view, existingWorkCommitment, terms)
    }
    writes[contract.settlementSubject] = buildInitialSettlementSubject(terms, contract.termsDigest, view.now, scope)
    writes[contract.delivered] = Proposition(
        "${contract.work} is discharged",
        scope,
        query = QueryExpr.CommitmentState(contract.work, setOf(State.DISCHARGED)),
    )
    writes[contract.paid] = Proposition(
        "${terms.amountMinor} ${terms.currency} settled to ${terms.worker}",
        scope,
        query = QueryExpr.SettlementVerified(
            subject = contract.settlementSubject,
            termsDigest = contract.termsDigest,
            currency = terms.currency,
            expectedAmountMinor = terms.amountMinor,
        ),
    )
    writes[contract.payment] = buildPaymentCommitment(contract, terms, policy, scope)
    if (contract.escrow != null && money != null) {
        writes[contract.escrow] = Uses(
            commitment = contract.payment,
            resource = money,
            amount = terms.amountMinor,
            from = view.now,
            until = NEVER,
            authority = grant,
            scope = scope,
            escrow = Escrow(contract.work, terms.worker, terms.arbiter),
        )
    }
    return Patch("commercial-contract", writes, commitment = contract.work).asVerb()
}

private fun Party.validateCommercialFormation(
    view: View,
    terms: CommercialTerms,
    digest: String,
    money: WorkId?,
    workerDigest: String,
    clientDigest: String,
) {
    if (actor != terms.client) refuse(terms.client, "only the client forms a commercial contract")
    if (terms.worker == terms.client) refuse(terms.worker, "worker and client must be distinct parties")
    if (workerDigest != digest || clientDigest != digest) {
        refuse(terms.worker, "both parties must consent to the identical terms digest")
    }
    if (terms.acceptance.isEmpty()) refuse(terms.worker, "commercial terms require explicit acceptance criteria")
    if (terms.deliverBy <= view.now) refuse(terms.worker, "delivery deadline must be in the future")
    if (terms.reviewDurationMs <= 0L || terms.paymentDurationMs <= 0L || terms.disputeDurationMs <= 0L) {
        refuse(terms.worker, "review, payment, and dispute durations must be positive")
    }
    if (terms.maximumRevisions < 0) refuse(terms.worker, "maximum revisions cannot be negative")
    view.get<Actor>(terms.worker)
    view.get<Actor>(terms.client)
    validateArbiterIndependence(view, terms.arbiter, terms)
    terms.fallbackArbiter?.let { validateArbiterIndependence(view, it, terms) }
    validateFundingTerms(terms, money)
}

private fun validateArbiterIndependence(view: View, arbiter: WorkId, terms: CommercialTerms) {
    if (arbiter == terms.worker || arbiter == terms.client) {
        refuse(arbiter, "arbiter must be independent of worker and client")
    }
    view.get<Actor>(arbiter)
    val conflicts = terms.conflictingRelationships
    val arbiterConflicts = conflicts[arbiter].orEmpty()
    val workerConflicts = conflicts[terms.worker].orEmpty()
    val clientConflicts = conflicts[terms.client].orEmpty()
    if (terms.worker in arbiterConflicts ||
        terms.client in arbiterConflicts ||
        arbiter in workerConflicts ||
        arbiter in clientConflicts
    ) {
        refuse(arbiter, "arbiter violates declared conflict policy")
    }
    val arbiterFactors = view.factors(arbiter)
    val partyFactors = view.factors(terms.worker) + view.factors(terms.client)
    if (arbiterFactors.any { it in partyFactors }) {
        refuse(arbiter, "arbiter shares a conflicting factor with a party")
    }
}

private fun validateFundingTerms(terms: CommercialTerms, money: WorkId?) {
    if (terms.nonCommercial) {
        if (terms.amountMinor != 0L) refuse(terms.worker, "non-commercial agreements cannot require payment")
        return
    }
    if (!terms.fundingAuthorized) refuse(terms.worker, "commercial contract requires authorized funding")
    if (terms.amountMinor <= 0L) refuse(terms.worker, "funded commercial amount must be positive")
    if (terms.currency.isBlank()) refuse(terms.worker, "funded commercial terms require a currency")
    if (money == null) refuse(terms.worker, "funded commercial terms require an escrow resource")
}

private fun validateExistingWork(view: View, workId: WorkId, terms: CommercialTerms) {
    val existing = view.get<Commits>(workId)
    if (existing.debtor != terms.worker || existing.creditor != terms.client) {
        refuse(workId, "existing work commitment parties do not match commercial terms")
    }
}

private fun buildCommercialPolicy(terms: CommercialTerms, digest: String): CommercialPolicy = CommercialPolicy(
    version = 1,
    termsDigest = digest,
    acceptanceCriteriaIds = terms.allCriterionIds(),
    maximumRevisions = terms.maximumRevisions,
    disputeDurationMs = terms.disputeDurationMs,
    fallbackArbiter = terms.fallbackArbiter,
    requireQualifyingDelivery = true,
    requireDefectCitation = true,
    requireVerifiedSettlement = !terms.nonCommercial,
    nonCommercial = terms.nonCommercial,
)

private fun Party.buildWorkCommitment(
    terms: CommercialTerms,
    consequent: WorkId,
    acceptance: WorkId?,
    policy: CommercialPolicy,
    scope: WorkId,
): Commits = Commits(
    terms = Terms(
        debtor = terms.worker,
        creditor = terms.client,
        consequent = consequent,
        acceptance = acceptance,
        deadline = terms.deliverBy,
        review = terms.reviewDurationMs,
        creditorDecides = true,
        deemedAccepted = false,
        arbiter = terms.arbiter,
        commercialPolicy = policy,
    ),
    authority = grant,
    proposer = actor,
    scope = scope,
    consented = true,
)

private fun Party.buildPaymentCommitment(
    contract: CommercialContract,
    terms: CommercialTerms,
    policy: CommercialPolicy,
    scope: WorkId,
): Commits = Commits(
    terms = Terms(
        debtor = terms.client,
        creditor = terms.worker,
        consequent = contract.paid,
        antecedent = contract.delivered,
        deadline = NEVER,
        creditorDecides = true,
        arbiter = terms.arbiter,
        linkedWork = contract.work,
        paymentWindow = terms.paymentDurationMs,
        commercialPolicy = policy,
    ),
    authority = grant,
    proposer = actor,
    scope = scope,
    consented = false,
)

private fun buildInitialSettlementSubject(
    terms: CommercialTerms,
    digest: String,
    now: Long,
    scope: WorkId,
): Subject {
    val initialState = if (terms.nonCommercial) SettlementReceiptRecord.RECONCILED else SettlementReceiptRecord.UNSUBMITTED
    val initialEvent = if (terms.nonCommercial) "non-commercial:${terms.id}" else ""
    val receipt = SettlementReceiptRecord(
        settlementId = terms.id,
        termsDigest = digest,
        currency = terms.currency,
        amountMinor = terms.amountMinor,
        funded = terms.fundingAuthorized || terms.nonCommercial,
        providerEventId = initialEvent,
        state = initialState,
        observedAt = now,
    )
    return Subject(
        kind = Kind.STATE,
        name = "settlement:${terms.id}",
        vocabulary = Files,
        level = "Subject",
        extent = receipt.toJsonObject(),
        scope = scope,
        modality = Modality.OBSERVED,
    )
}
