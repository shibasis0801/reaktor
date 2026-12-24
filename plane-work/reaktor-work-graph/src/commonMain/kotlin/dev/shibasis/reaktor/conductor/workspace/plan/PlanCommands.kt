@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.PlanApplied
import dev.shibasis.reaktor.conductor.workspace.PlanChange
import dev.shibasis.reaktor.conductor.workspace.PlanCompletion
import dev.shibasis.reaktor.conductor.workspace.PlanData
import dev.shibasis.reaktor.conductor.workspace.PlanDocument
import dev.shibasis.reaktor.conductor.workspace.PlanItem
import dev.shibasis.reaktor.conductor.workspace.PlanKind
import dev.shibasis.reaktor.conductor.workspace.PlanMember
import dev.shibasis.reaktor.conductor.workspace.PlanPatch
import dev.shibasis.reaktor.conductor.workspace.PlanRules
import dev.shibasis.reaktor.conductor.workspace.PlanStatus
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.attestations
import dev.shibasis.reaktor.conductor.workspace.entry
import dev.shibasis.reaktor.conductor.workspace.planStatus
import dev.shibasis.reaktor.conductor.workspace.facets.PlanRows
import dev.shibasis.reaktor.conductor.workspace.resolvePlanMember
import dev.shibasis.reaktor.work.graph.Actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Attests
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.EvidenceKind
import dev.shibasis.reaktor.work.graph.Files
import dev.shibasis.reaktor.work.graph.Grants
import dev.shibasis.reaktor.work.graph.Independence
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.LIVE
import dev.shibasis.reaktor.work.graph.LawSet
import dev.shibasis.reaktor.work.graph.Modality
import dev.shibasis.reaktor.work.graph.OPEN
import dev.shibasis.reaktor.work.graph.Party
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Scope
import dev.shibasis.reaktor.work.graph.StagedJournal
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.Terms
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.address
import dev.shibasis.reaktor.work.graph.award
import dev.shibasis.reaktor.work.graph.evidencePolicy
import dev.shibasis.reaktor.work.graph.fnv
import dev.shibasis.reaktor.work.graph.independence
import dev.shibasis.reaktor.work.graph.offer
import dev.shibasis.reaktor.work.graph.predicate
import dev.shibasis.reaktor.work.graph.requireAdmitted
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class PlanCommands(
    private val graph: WorkGraph,
    val initial: WorkPlan,
    private val writer: BoardActor,
    private val now: Long,
    private val expired: Map<String, Long> = emptyMap(),
    policy: PlanPolicy = PlanPolicy.Default,
    private val contextOwner: BoardActor? = null,
    private val reviewPayload: JsonObject? = null,
    private val reviewExpiresAt: Long? = null,
    private val message: String? = null,
) {
    private val parent = requireNotNull(PlanData.root(graph.store.snapshot()))
    private val existing: Triple<WorkId, WorkId, PlanDocument>? = PlanData.document(graph.store.snapshot(), initial.thread)
    private val policy = existing?.third?.policy ?: policy
    private val scope = existing?.second ?: graph.engine.add(Scope(initial.title, parent), now).made()
    private val document: WorkId = existing?.first ?: graph.store.allocate()
    private val root = existing?.third?.root ?: graph.store.allocate()
    private val entries = LinkedHashMap(existing?.third?.entries.orEmpty())
    private val requests = existing?.third?.requests.orEmpty()
    private val adders = LinkedHashMap(existing?.third?.adders.orEmpty())
    private val reviews = LinkedHashMap(existing?.third?.reviews.orEmpty().associateBy { it.id })
    private val reviewEvidence = LinkedHashMap(existing?.third?.reviewEvidence.orEmpty())
    private var boundPrincipal = false
    private val actor = member(writer)
    private val party = participant(actor.id)

    fun matches(recorded: BoardActor?): Boolean = recorded != null &&
        PlanData.members(graph.store.snapshot()).asIterable().resolvePlanMember(recorded, recorded = true)?.id == actor.id

    fun received(id: String): Boolean {
        val principalKey = PlanLedger.key(actor.actor.copy(principal = actor.principal))
        return requestKey(id) in requests || receipt(principalKey, id) in requests ||
            actor.actor.principal == null && receipt(PlanLedger.legacyKey(actor.actor), id) in requests ||
            initial.changes.any { it.requestId == id && matches(it.by) }
    }

    fun reviewHolder(id: String): BoardActor? = entries[id]?.let { entry ->
        commitments(entry.commitment).takeIf { it.inReview }?.debtor?.let(::boardActor)
    }

    fun hasPendingReview(id: String): Boolean = policy == PlanPolicy.ContextOwnerOrAdder && pending(id) != null

    fun operation(before: Collection<PlanItem>, after: Collection<PlanItem>, summary: String?,
        validate: (List<PlanItem>) -> Unit = {}): Pair<List<PlanItem>, String?> {
        val original = entries.toMap()
        val originalAdders = adders.toMap()
        val originalReviews = reviews.toMap()
        val originalEvidence = reviewEvidence.toMap()
        try {
            return graph.savepoint { mutate(before, after, summary).also { validate(it.first) } }
        } catch (error: Throwable) {
            entries.clear()
            entries.putAll(original)
            adders.clear()
            adders.putAll(originalAdders)
            reviews.clear()
            reviews.putAll(originalReviews)
            reviewEvidence.clear()
            reviewEvidence.putAll(originalEvidence)
            throw error
        }
    }

    fun write(plan: WorkPlan, request: String?, archive: WorkPlan? = null): WorkPlan {
        structure(plan)
        val keys = if (request == null) requests else requests + requestKey(request)
        val metadata = PlanDocument.from(graph.store.snapshot(), plan, root, entries.toMap(), keys, archive ?: existing?.third?.archive,
            policy, adders.toMap(), reviews.values.toList(), reviewEvidence.toMap())
        val writes = PlanRows(graph, scope).write(document, metadata)
        if (writes.isNotEmpty()) party.submit(now) { Patch("plan.write", writes) }.requireAdmitted()
        return metadata.project(graph.store.snapshot())
    }

    private fun mutate(before: Collection<PlanItem>, after: Collection<PlanItem>, summary: String?): Pair<List<PlanItem>, String?> {
        if (before.toList() == after.toList()) return after.toList() to summary
        val old = before.associateBy { it.id }
        val kept = after.mapTo(HashSet()) { it.id }
        for (removed in old.keys - kept) {
            requireWithdrawal(removed)
            supersede(removed)
            adders.remove(removed)
            val entry = entries.remove(removed) ?: continue
            val owed = commitments(entry.commitment)
            if (owed.state in OPEN || owed.state == State.VIOLATED) party.releaseUnderStandingTerms(entry.commitment, "removed", now).requireAdmitted()
        }
        val changed = after.filter { it != old[it.id] }
        for (item in changed) if (item.id !in entries) {
            adders[item.id] = writer
            entries[item.id] = create(item)
        }
        if (old.keys != kept || changed.any { item -> old[item.id]?.let { it.after != item.after || it.parent != item.parent || it.title != item.title } == true }) {
            updateStructure(initial.copy(items = after.toList()), old, after)
        }
        var line = summary
        val results = LinkedHashMap<String, PlanItem>()
        for (item in changed) {
            val previous = old[item.id]
            if (item.status != (previous?.status ?: PlanStatus.Todo) || item.completion != previous?.completion) {
                val entry = entries.getValue(item.id)
                val candidate = initial.copy(items = after.map { results[it.id] ?: it })
                val result = advance(entry, previous, item, candidate)
                if (entry.commitment != result.id) {
                    entries[item.id] = entry.copy(commitment = result.id)
                    structure(initial.copy(items = after.toList()))
                }
                val owed = commitments(result.id)
                val status = owed.state.planStatus()
                val lease = if (status == PlanStatus.Doing && !owed.inReview) result.lease ?: item.lease else null
                results[item.id] = item.copy(status = status, lease = lease,
                    completion = if (policy == PlanPolicy.Default) item.completion else result.completion)
                if (result.message != null) line = result.message
            }
        }
        return after.map { results[it.id] ?: it } to line
    }

    private fun updateStructure(plan: WorkPlan, old: Map<String, PlanItem>, after: Collection<PlanItem>) {
        val at = graph.store.snapshot()
        val pending = LinkedHashMap<WorkId, Element>()
        PlanStructure.elements(plan, scope, root, entries) { id, value -> if (at[id] != value) pending[id] = value }
        if (pending.isEmpty()) return
        val suspended = after.mapNotNull { item ->
            val entry = entries[item.id] ?: return@mapNotNull null
            val owed = commitments(entry.commitment)
            if (owed.state != State.ACTIVE || owed.inReview || PlanSchedule.unblocked(plan, item)) return@mapNotNull null
            party.releaseUnderStandingTerms(entry.commitment, "waiting on updated prerequisites", now).requireAdmitted()
            val call = repost(entry, entry.commitment)
            entries[item.id] = entry.copy(commitment = call)
            Triple(item, entries.getValue(item.id), owed.debtor)
        }
        structure(plan)
        var rebound = false
        for ((item, entry, debtor) in suspended) {
            if (item.status != PlanStatus.Doing) continue
            val previous = old[item.id]
            if (previous != null && previous.status != PlanStatus.Doing) continue
            val offered = take(entry.commitment, item, debtor?.let(::participant) ?: party).id
            entries[item.id] = entry.copy(commitment = offered)
            rebound = true
        }
        if (rebound) structure(plan)
    }

    private fun structure(plan: WorkPlan) {
        val at = graph.store.snapshot()
        val writes = LinkedHashMap<WorkId, Element>()
        val policyUpgrades = LinkedHashMap<WorkId, Element>()
        PlanStructure.elements(plan, scope, root, entries) { id, value ->
            val current = at[id]
            val cosmeticTitleOnly = current is Proposition && value is Proposition &&
                current.scope == value.scope && current.query == value.query &&
                current.verifiers == value.verifiers && current.evidencePolicy == value.evidencePolicy
            if (current != value && !cosmeticTitleOnly) {
                val engineOnly = current is Proposition && value is Proposition &&
                    (current.evidencePolicy != value.evidencePolicy || current.verifiers != value.verifiers ||
                        ((current.verifiers.isNotEmpty() || current.evidencePolicy != null) && current.query != value.query))
                if (engineOnly) policyUpgrades[id] = value else writes[id] = value
            }
        }
        if (policyUpgrades.isNotEmpty()) {
            graph.engine.submit(now) { Patch("plan.structure.policy", policyUpgrades) }.requireAdmitted()
        }
        if (writes.isNotEmpty()) party.submit(now) { Patch("plan.structure", writes) }.requireAdmitted()
    }

    private fun create(item: PlanItem): PlanEntry {
        val address = "plan:${initial.thread}#${item.id}"
        val subject = graph.store.allocate()
        val delivered = graph.store.allocate()
        val ready = graph.store.allocate()
        val done = graph.store.allocate()
        val contributes = graph.store.allocate()
        party.submit(now) {
            Patch("plan.open-item", mapOf(
                subject to Subject(Kind.STATE, address, PlanVocabulary, "Item", null, scope, Modality.INTENDED, address),
                delivered to PlanStructure.delivery(item.title, scope, delivered, subject),
                ready to Proposition("${item.id} may start", scope, query = QueryExpr.Const(Truth.UNKNOWN)),
            ))
        }.requireAdmitted()
        val creditor = member(requireNotNull(policy.creditor(writer, contextOwner)))
        val issuer = if (creditor.id == actor.id) party else participant(creditor.id)
        val gated = policy != PlanPolicy.Default
        val c = issuer.propose(Terms(null, creditor.id, delivered, ready, lease = setOf(subject),
            creditorDecides = gated || personsDecide(creditor.actor, null),
            minIndependence = Independence.INDEPENDENT.takeIf { gated },
            verificationPool = if (gated) setOf(Store.ENGINE) else emptySet(),
            evidenceKind = EvidenceKind.RECEIPT.takeIf { gated },
            standingAward = standingAward(issuer)), now).made()
        return PlanEntry(subject, delivered, ready, done, contributes, c)
    }

    private data class Advance(
        val id: WorkId,
        val lease: PlanLease? = null,
        val message: String? = null,
        val completion: PlanCompletion? = null,
    )

    private fun advance(entry: PlanEntry, previous: PlanItem?, item: PlanItem, candidate: WorkPlan): Advance {
        val current = entry.commitment
        val owed = commitments(current)
        if (item.status == PlanStatus.Dropped) {
            requireWithdrawal(item.id)
            supersede(item.id)
            val retired = if (owed.state in OPEN || owed.state == State.VIOLATED) current else repost(entry, current)
            party.releaseUnderStandingTerms(retired, item.reason, now).requireAdmitted()
            return Advance(retired)
        }
        if (item.status == PlanStatus.Todo) {
            if (hasPendingReview(item.id)) {
                requireWithdrawal(item.id)
                party.withdrawReviewClaim(current, now).requireAdmitted()
                supersede(item.id)
                return Advance(current)
            }
            require(policy == PlanPolicy.Default || !owed.inReview) { "Return the completion before releasing this item" }
            expired[item.id]?.let { due ->
                require(!owed.inReview) { "${item.id} awaits creditor review" }
                graph.engine.lapseClaim(current, due, now).requireAdmitted()
                return Advance(current)
            }
            if (owed.state in LIVE) {
                party.releaseUnderStandingTerms(current, item.reason.ifEmpty { "stopped" }, now).requireAdmitted()
            }
            if (owed.state == State.PROPOSED) return Advance(current)
            return Advance(repost(entry, current))
        }
        val call = if (owed.state == State.PROPOSED || owed.state in LIVE) current else {
            if (owed.state == State.DISCHARGED && item.status == PlanStatus.Done) {
                require(policy == PlanPolicy.Default) { "An approved completion is final" }
                val result = requireNotNull(item.completion) { "A completed commitment is final" }
                documentDelivery(entry, null, result)
                return Advance(current)
            }
            repost(entry, current)
        }
        val taken = if (commitments(call).state == State.PROPOSED) take(call, item) else Advance(call, previous?.lease)
        if (item.status == PlanStatus.Doing) {
            require(commitments(taken.id).debtor == actor.id) { "${item.id} is in progress by ${name(commitments(taken.id).debtor)}" }
            return taken
        }
        if (policy != PlanPolicy.Default) {
            val canDecide = mayDecide(item.id)
            if (canDecide && hasPendingReview(item.id)) {
                verify(candidate, item.id)
                val completion = completion(item)
                val (_, authorRecord) = documentDelivery(entry, null, completion)
                settleReview(taken.id, Stance.ADOPT, listOf(authorRecord))
                supersede(item.id)
                return taken.copy(completion = completion)
            }
            val review = report(entry, taken.id, item)
            if (canDecide) {
                resolve(taken.id, review, PlanReviewDecision.Approve, "", candidate)
                return taken.copy(completion = review.report)
            }
            return taken.copy(message = "${item.id} is waiting for completion review")
        }
        finish(entry, taken.id, previous, item)
        return taken.copy(message = if (commitments(taken.id).inReview) "${item.id} reported. ${name(commitments(taken.id).creditor)} can accept it" else null)
    }

    private fun take(call: WorkId, item: PlanItem, worker: Party = party): Advance {
        val terms = commitments(call).terms
        val offered = worker.offer(call, terms, now).made()
        steward(terms).award(offered, listOf(offered), now).second.requireAdmitted()
        worker.commit(offered, now).requireAdmitted()
        return Advance(offered, item.lease)
    }

    private fun finish(entry: PlanEntry, id: WorkId, previous: PlanItem?, item: PlanItem) {
        val owed = commitments(id)
        val result = item.completion?.takeIf { it != previous?.completion }
        if (!owed.inReview || result != null) {
            documentDelivery(entry, id, result)
        } else {
            val latest = graph.store.snapshot().attestations(entry).maxByOrNull { it.slot }
            reviewRecord(entry, requireNotNull(latest), item.completion)
        }
        if (commitments(id).state != State.DISCHARGED && (!owed.terms.creditorDecides || actor.id == owed.creditor)) {
            party.decide(id, Stance.ADOPT, now).second.requireAdmitted()
        }
        val current = commitments(id)
        require((current.state == State.DISCHARGED || current.inReview) && graph.store.view(now).accepted(current.terms) == Truth.HOLDS) {
            "No fresh completion report shows ${item.id} was delivered"
        }
    }

    private fun bindDelivery(entry: PlanEntry) {
        val target = graph.store.snapshot()[entry.delivered] as Proposition
        val expected = PlanStructure.delivery(target.statement, scope, entry.delivered, entry.subject)
        if (target.evidencePolicy == null) {
            graph.engine.write(entry.delivered, now) { expected }.requireAdmitted()
        } else {
            require(target == expected) { "Unexpected plan delivery policy" }
        }
    }

    /** Preserve the author's own record. The engine confirms its receipt, never the quality of the work. */
    private fun documentDelivery(entry: PlanEntry, id: WorkId?, result: PlanCompletion?): Pair<WorkId, WorkId> {
        bindDelivery(entry)
        val text = result?.summary ?: "marked Done by ${writer.name}"
        val subjects = about(entry, result)
        val record = if (id == null) {
            party.add(Record(fnv(text), actor.id, now, text, scope), now).made()
        } else {
            party.recordReport(id, text, now, subjects, confirmsDelivery = true).made()
        }
        val receipt = "Delivery receipt for ${entry.subject.address()} (${record.slot})"
        val attestation = graph.engine.attest(entry.delivered, receipt, Truth.HOLDS, now, subjects + record).made()
        return attestation to record
    }

    private fun report(entry: PlanEntry, id: WorkId, item: PlanItem): PlanCompletionReview {
        val held = pending(item.id)
        val existing = held?.takeIf { matches(it.report.by) }
        if (held != null && existing == null) {
            require(held.expiresAt?.let { it <= now } == true) {
                "An unexpired completion report already awaits review for ${item.id}"
            }
            supersede(item.id)
        }
        val revised = completion(item)
        val completion = existing?.let { revised.copy(by = it.report.by) } ?: revised
        val (attestation, _) = documentDelivery(entry, id, completion)
        require(commitments(id).inReview) { "The item is not ready for completion review" }
        val review = existing?.copy(
            report = completion,
            payload = reviewPayload ?: existing.payload,
            expiresAt = reviewExpiresAt ?: existing.expiresAt,
        ) ?: run {
            val stem = "review-${attestation.slot}"
            val key = generateSequence(1) { it + 1 }.map { if (it == 1) stem else "$stem-$it" }.first { it !in reviews }
            PlanCompletionReview(key, item.id, completion, workLogs = item.workLogs,
                creditRefs = item.refs.filter { ref -> CreditPrefixes.any(ref::startsWith) }, payload = reviewPayload,
                expiresAt = reviewExpiresAt)
        }
        reviews[review.id] = review
        reviewEvidence[review.id] = attestation
        return review
    }

    private fun completion(item: PlanItem): PlanCompletion = item.completion ?: PlanCompletion(
        message?.trim()?.take(PlanRules.MaxResultSummary)?.takeIf(String::isNotBlank) ?: "Reported ${item.title} complete",
        emptyList(), writer, now,
    )

    fun decide(review: PlanCompletionReview, decision: PlanReviewDecision, note: String): PlanApplied {
        val accepted = decision == PlanReviewDecision.Approve
        val item = initial.item(review.item) ?: error("The review item no longer exists")
        val choice = entries.getValue(item.id).commitment
        if (!accepted) require(note.isNotBlank()) { "Say what needs to change before returning work" }
        resolve(choice, review, decision, note, initial)
        val revision = initial.revision + 1
        val changed = item.copy(status = if (accepted) PlanStatus.Done else PlanStatus.Doing, by = writer, changedAt = now,
            revision = revision, completion = review.report.takeIf { accepted })
        val line = if (accepted) "Accepted completion of ${item.id}" else "Returned ${item.id}: $note"
        val saved = write(initial.copy(items = initial.items.map { if (it.id == item.id) changed else it }, revision = revision,
            updatedAt = now, changes = (initial.changes + PlanChange(revision, now, writer, listOf(line))).takeLast(PlanRules.MaxChanges)), null)
        return PlanApplied(saved, completionReview = reviews.getValue(review.id))
    }

    private fun resolve(choice: WorkId, review: PlanCompletionReview, decision: PlanReviewDecision, note: String, plan: WorkPlan) {
        require(review.state == PlanReviewState.Pending && commitments(choice).inReview) { "That completion is no longer under review" }
        val approved = decision == PlanReviewDecision.Approve
        if (approved && policy != PlanPolicy.Default) {
            require(writer.kind == BoardActorKind.Person) {
                "Gated plan completion requires an independent person reviewer; self-only agent closure is forbidden"
            }
        }
        val cites = if (approved) {
            verify(plan, review.item)
            listOf(reviewRecord(entries.getValue(review.item), reviewEvidence.getValue(review.id), review.report))
        } else listOf(party.add(Record(fnv(note), actor.id, now, note, scope), now).made())
        settleReview(choice, if (approved) Stance.ADOPT else Stance.REJECT, cites)
        reviews[review.id] = review.copy(state = if (approved) PlanReviewState.Approved else PlanReviewState.Returned,
            resolution = PlanReviewResolution(writer, now, note))
    }

    private fun reviewRecord(entry: PlanEntry, id: WorkId, completion: PlanCompletion?): WorkId {
        bindDelivery(entry)
        val snapshot = graph.store.snapshot()
        val view = graph.store.view(now, snapshot)
        val claim = snapshot[id] as Attests
        val receipt = snapshot[claim.evidence] as Record
        val authorPair = if (claim.provenance != null) {
            claim.about.mapNotNull { aboutId -> (snapshot[aboutId] as? Record)?.let { aboutId to it } }.singleOrNull()
        } else {
            claim.evidence to receipt
        }
        val (recordId, record) = requireNotNull(authorPair) { "Missing or ambiguous author evidence" }
        require(claim.proposition == entry.delivered && entry.subject in claim.about &&
            claim.scope == scope && receipt.scope == scope && record.scope == scope && claim.verdict == Truth.HOLDS &&
            (completion == null || record.content == completion.summary) && !view.withdrawn(id) &&
            claim.about.all { snapshot[it] != null && snapshot.lastWrite(it.predicate) <= claim.atRevision }
        ) { "The completion report is stale. Ask for a fresh report." }
        if (claim.provenance != null) {
            require(view.currentAttestation(id) != null) { "The delivery receipt is no longer valid" }
            require(
                claim.independence >= Independence.INDEPENDENT &&
                    view.independence(claim.verifier, entry.delivered) >= Independence.INDEPENDENT,
            ) { "Self-only evidence cannot satisfy a gated plan commitment" }
            return recordId
        }
        // Imported reports keep their original author and timestamp. Confirm receipt only on review.
        val author = if (completion == null) commitments(entry.commitment).debtor else {
            require(record.at == completion.at)
            PlanData.members(snapshot).asIterable().resolvePlanMember(completion.by, recorded = true)?.id
        }
        require(record.source == author && claim.verifier == record.source && record.at <= now)
        val receiptText = "Delivery receipt for ${entry.subject.address()} (${claim.evidence.slot})"
        graph.engine.attest(entry.delivered, receiptText, Truth.HOLDS, now, claim.about + claim.evidence).made()
        return claim.evidence
    }

    private fun settleReview(choice: WorkId, stance: Stance, cites: List<WorkId>) {
        val grant = graph.engine.authorizeReview(actor.id, choice, now).made()
        graph.party(actor.id, grant).decide(choice, stance, now, cites).second.requireAdmitted()
        graph.engine.revoke(grant, now).requireAdmitted()
    }

    private fun mayDecide(item: String): Boolean =
        canDecidePlanReview(graph.store.snapshot(), adders[item] ?: existing?.third?.adder(item), writer, contextOwner)

    private fun pending(item: String): PlanCompletionReview? =
        reviews.values.lastOrNull { it.item == item && it.state == PlanReviewState.Pending }

    private fun requireWithdrawal(item: String) {
        if (policy != PlanPolicy.ContextOwnerOrAdder) return
        val review = pending(item) ?: return
        require(mayDecide(item) || matches(review.report.by)) { "Only the reporter or a decider can withdraw this report" }
    }

    private fun supersede(item: String) {
        val review = pending(item) ?: return
        reviews[review.id] = review.copy(state = PlanReviewState.Superseded, resolution = PlanReviewResolution(writer, now))
    }

    private fun verify(plan: WorkPlan, item: String) {
        val missing = plan.items.filter { check ->
            check.kind == PlanKind.Check && check.relations.any { it.to == item && it.label.equals("verifies", ignoreCase = true) } &&
                generateSequence(check) { row -> row.parent?.let(plan::item) }.take(plan.items.size).none { plan.state(it.id) == PlanStatus.Dropped } &&
                plan.state(check.id) != PlanStatus.Done
        }
        require(missing.isEmpty()) {
            val titles = missing.take(3).joinToString { it.title }
            val more = if (policy == PlanPolicy.ContextOwnerOrAdder && missing.size > 3) " and ${missing.size - 3} more" else ""
            "This item has checks that have not passed yet: $titles$more"
        }
    }

    private fun repost(entry: PlanEntry, old: WorkId): WorkId {
        val at = graph.store.snapshot()
        party.write(entry.subject, now) { (it as Subject).copy(extent = JsonPrimitive(at.sequence + 1)) }.requireAdmitted()
        return party.repost(old, now).made()
    }

    private fun steward(terms: Terms): Party {
        val id = requireNotNull(terms.standingAward) { "The call has no standing award" }
        return graph.party((graph.store.snapshot()[id] as Grants).grantee, id)
    }

    private fun standingAward(issuer: Party): WorkId {
        val at = graph.store.snapshot()
        return at.all<Grants>().firstOrNull { (_, grant) ->
            grant.grantor == issuer.actor && grant.over == scope && grant.rights == setOf(Right.DECIDE) && grant.live(now) &&
                (at[grant.grantee] as? Actor)?.name == PlanSteward
        }?.first ?: run {
            val steward = graph.engine.add(Actor(PlanSteward, ActorRole.SERVICE, scope), now).made()
            issuer.grant(steward, setOf(Right.DECIDE), scope, now).made()
        }
    }

    private fun about(entry: PlanEntry, result: PlanCompletion?): Set<WorkId> =
        linkedSetOf(entry.subject) + result?.files.orEmpty().map { file ->
            val address = "file:$file"
            graph.store.snapshot().subjectsAt(address).firstOrNull { (_, subject) ->
                subject.scope == scope || subject.scope == parent
            }?.first
                ?: party.add(Subject(Kind.STATE, file, Files, "Subject", null, scope, address = address), now).made()
        }

    private fun commitments(id: WorkId): Commits = graph.store.snapshot()[id] as Commits
    private fun boardActor(id: WorkId): BoardActor = PlanData.members(graph.store.snapshot()).first { it.id == id }.actor
    private fun name(id: WorkId?): String = id?.let(::boardActor)?.name ?: "nobody"
    private fun participant(id: WorkId): Party {
        val grant = graph.store.snapshot().all<Grants>().firstOrNull { (_, grant) -> grant.grantee == id && grant.over == scope && grant.live(now) }?.first
            ?: graph.engine.grant(id, Right.entries.toSet() - Right.ACT_FOR, scope, now).made()
        return graph.party(id, grant)
    }

    private fun member(by: BoardActor): PlanMember {
        val rows = PlanData.memberRows(graph.store.snapshot()).toList()
        val resolved = rows.map { it.second }.resolvePlanMember(by)
        if (resolved != null) {
            if (resolved.principal != null || by.principal == null) return resolved
            val bound = resolved.copy(principal = by.principal)
            val row = rows.first { it.second.id == bound.id }.first
            graph.engine.submit(now) { Patch("plan.bind-principal", mapOf(row to PlanData.member(parent, bound))) }.requireAdmitted()
            boundPrincipal = true
            return bound
        }
        val role = when (by.kind) {
            BoardActorKind.Person -> ActorRole.PERSON
            BoardActorKind.Agent -> ActorRole.AGENT
            BoardActorKind.Schedule -> ActorRole.SERVICE
        }
        val id = graph.engine.add(Actor(by.name, role, parent, avatar = by.photoUrl), now).made()
        val grant = graph.engine.grant(id, Right.entries.toSet() - Right.ACT_FOR, parent, now).made()
        return PlanMember(by, id, grant).also { graph.engine.add(PlanData.member(parent, it), now).made() }
    }

    private fun requestKey(id: String): String = receipt("member:${actor.id.slot}", id)

    private fun receipt(key: String, id: String): String = "$key\u0000$id"

    companion object {
        private val CreditPrefixes = listOf("unit:", "source:", "skill:")

        fun preview(plan: WorkPlan, patch: PlanPatch, by: BoardActor, now: Long): PlanApplied {
            val graph = WorkGraph(Store(journal = StagedJournal(), laws = LawSet.Workspace.laws))
            PlanLedger.import(graph, listOf(plan), now)
            return writePlan(graph, plan, patch, by, now)
        }

        fun writePlan(
            graph: WorkGraph,
            plan: WorkPlan,
            patch: PlanPatch,
            by: BoardActor,
            now: Long,
            create: Boolean = false,
            expired: Map<String, Long> = emptyMap(),
            mode: PlanRules.Write = PlanRules.Write.Patch,
            policy: PlanPolicy = PlanPolicy.Default,
            contextOwner: BoardActor? = null,
            reviewPayload: JsonObject? = null,
            reviewExpiresAt: Long? = null,
            normalize: (WorkPlan) -> WorkPlan = { it },
        ): PlanApplied = try {
            graph.savepoint {
                graph.tick(now)
                val commands = PlanCommands(graph, plan, by, now, expired, policy, contextOwner, reviewPayload, reviewExpiresAt, patch.message)
                val applied = PlanRules.evaluate(plan, patch, by, now, commands, mode)
                if (mode == PlanRules.Write.Declaration && applied.refused.isNotEmpty()) throw Unchanged(applied.copy(plan = plan))
                if (applied.plan == plan && (!create || applied.refused.isNotEmpty())) {
                    if (commands.boundPrincipal && applied.refused.isEmpty()) return@savepoint applied
                    throw Unchanged(applied)
                }
                val request = patch.requestId?.trim()?.takeIf { id ->
                    id.isNotEmpty() && (mode == PlanRules.Write.Declaration || applied.plan.changes.lastOrNull()?.requestId == id)
                }
                applied.copy(plan = commands.write(normalize(applied.plan), request))
            }
        } catch (unchanged: Unchanged) {
            unchanged.result
        }

        private class Unchanged(val result: PlanApplied) : RuntimeException()

        private fun Pair<WorkId, dev.shibasis.reaktor.work.graph.Outcome>.made(): WorkId {
            second.requireAdmitted()
            return first
        }
    }
}
