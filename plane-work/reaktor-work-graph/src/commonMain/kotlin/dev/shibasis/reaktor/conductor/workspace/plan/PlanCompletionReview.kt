@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.PlanApplied
import dev.shibasis.reaktor.conductor.workspace.PlanCompletion
import dev.shibasis.reaktor.conductor.workspace.PlanData
import dev.shibasis.reaktor.conductor.workspace.PlanOp
import dev.shibasis.reaktor.conductor.workspace.PlanPatch
import dev.shibasis.reaktor.conductor.workspace.PlanRules
import dev.shibasis.reaktor.conductor.workspace.PlanStatus
import dev.shibasis.reaktor.conductor.workspace.PlanWorkLog
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.resolvePlanMember
import dev.shibasis.reaktor.conductor.workspace.target
import dev.shibasis.reaktor.conductor.workspace.taskgraph.BoardText
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.WorkspaceGraph
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanPolicy")
enum class PlanPolicy {
    Default, ContextOwnerOrAdder;

    internal fun creditor(adder: BoardActor?, owner: BoardActor?): BoardActor? =
        if (this == ContextOwnerOrAdder) owner ?: adder else adder
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanReviewState")
enum class PlanReviewState { Pending, Approved, Returned, Superseded }

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanReviewResolution")
data class PlanReviewResolution(val by: BoardActor, val at: Long, val note: String = "")

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanCompletionReview")
@OptIn(ExperimentalSerializationApi::class)
data class PlanCompletionReview(
    val id: String,
    val item: String,
    val report: PlanCompletion,
    val state: PlanReviewState = PlanReviewState.Pending,
    val resolution: PlanReviewResolution? = null,
    val workLogs: List<PlanWorkLog> = emptyList(),
    val creditRefs: List<String> = emptyList(),
    val payload: JsonObject? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val expiresAt: Long? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanHistory")
data class PlanHistory(
    val plan: WorkPlan,
    val policy: PlanPolicy = PlanPolicy.Default,
    val contextOwner: BoardActor? = null,
    val adders: Map<String, BoardActor> = emptyMap(),
    val reviews: List<PlanCompletionReview> = emptyList(),
    val archive: WorkPlan? = null,
)

enum class PlanReviewDecision { Approve, Return }

suspend fun WorkspaceGraph.writePlan(
    thread: String,
    patch: PlanPatch,
    by: BoardActor,
    expectedRevision: Long,
    now: Long,
    policy: PlanPolicy = PlanPolicy.Default,
    contextOwner: BoardActor? = null,
    reviewPayload: JsonObject? = null,
    reviewExpiresAt: Long? = null,
    expectedItemRevision: Long? = null,
): PlanApplied = try {
    edit { graph ->
        val at = graph.store.snapshot()
        requirePlanRevision(at.revision, expectedRevision)
        requireContextOwner(contextOwner)
        val stored = PlanData.document(at, thread)?.third
        val chosen = stored?.policy ?: policy
        require(policy == PlanPolicy.Default || chosen == policy) { "The plan already has a different decision policy" }
        val initial = stored?.project(at) ?: if (chosen == PlanPolicy.ContextOwnerOrAdder) {
            require(Regex("[a-z0-9][a-z0-9-]{0,79}").matches(thread)) { "Choose a plan id from 1 to 80 lowercase letters, digits or dashes" }
            val title = BoardText.title(patch.title ?: (patch.ops.firstOrNull() as? PlanOp.Add)?.title ?: error("Name the plan with title"))
            WorkPlan(thread, title, createdBy = by, createdAt = now, updatedAt = now)
        } else PlanRules.start(thread, patch, by, now)
        if (expectedItemRevision != null) {
            val target = patch.ops.mapNotNull(PlanOp::target).distinct().singleOrNull()
            require(target != null && initial.item(target)?.revision == expectedItemRevision) {
                "The item revision changed. Read the item again before writing."
            }
        }
        graph.savepoint {
            PlanLedger.import(graph, emptyList(), now)
            val applied = PlanCommands.writePlan(graph, initial, patch, by, now, create = stored == null,
                policy = chosen, contextOwner = contextOwner, reviewPayload = reviewPayload, reviewExpiresAt = reviewExpiresAt)
            if (stored == null && applied.refused.isNotEmpty()) throw RefusedPlan(PlanApplied(initial, applied.refused))
            applied
        }
    }
} catch (refused: RefusedPlan) {
    refused.applied
}

suspend fun WorkspaceGraph.decidePlanCompletion(
    thread: String,
    review: String,
    decision: PlanReviewDecision,
    by: BoardActor,
    expectedRevision: Long,
    now: Long,
    contextOwner: BoardActor? = null,
    note: String = "",
): PlanApplied = edit { graph ->
    val at = graph.store.snapshot()
    requireContextOwner(contextOwner)
    val document = PlanData.document(at, thread)?.third ?: error("This plan no longer exists")
    require(document.policy == PlanPolicy.ContextOwnerOrAdder) { "This plan does not use individual completion reviews" }
    val selected = document.reviews.firstOrNull { it.id == review }
    if (selected == null || selected.state == PlanReviewState.Pending) requirePlanRevision(at.revision, expectedRevision)
    val held = selected ?: error("No completion review has id $review")
    require(canDecidePlanReview(at, document.adder(held.item), by, contextOwner)) {
        "Only the current context owner or the person who added this item can decide"
    }
    val plan = document.project(at)
    val checked = BoardText.bounded(note, "A completion decision note", PlanRules.MaxResultSummary)
    if (held.state != PlanReviewState.Pending) {
        val accepted = decision == PlanReviewDecision.Approve
        val decided = if (accepted) PlanReviewState.Approved else PlanReviewState.Returned
        require(held.state == decided && (accepted || held.resolution?.note == checked)) {
            "That completion was already ${held.state.name.lowercase()}"
        }
        return@edit PlanApplied(plan, completionReview = held)
    }
    PlanCommands(graph, plan, by, now, policy = document.policy, contextOwner = contextOwner)
        .decide(held, decision, checked)
}

suspend fun WorkspaceGraph.importPlanHistory(rows: Collection<PlanHistory>, expectedRevision: Long, now: Long) = edit { graph ->
    requirePlanRevision(graph.store.snapshot().revision, expectedRevision)
    require(rows.map { it.plan.thread }.distinct().size == rows.size) { "A plan can only appear once in an import" }
    rows.forEach { row ->
        requireContextOwner(row.contextOwner)
        if (row.policy == PlanPolicy.ContextOwnerOrAdder) {
            require(row.adders.keys.all { row.plan.item(it) != null }) { "An adder needs an item on the imported plan" }
        }
        require(row.reviews.map { it.id }.distinct().size == row.reviews.size) { "A review id can only appear once per plan" }
        val pending = row.reviews.filter { it.state == PlanReviewState.Pending }
        require(pending.map { it.item }.distinct().size == pending.size) { "An item can only have one pending review" }
        require(pending.all { row.plan.item(it.item)?.status == PlanStatus.Doing }) { "A pending review needs work in progress" }
        require(row.policy == PlanPolicy.ContextOwnerOrAdder || row.reviews.isEmpty()) { "A review needs a per-item decision policy" }
    }
    PlanLedger.import(graph, rows.map { it.plan }, now, histories = rows.associateBy { it.plan.thread })
}

internal fun canDecidePlanReview(at: Snapshot, recorded: BoardActor?, writer: BoardActor, contextOwner: BoardActor?): Boolean {
    if (writer.kind != BoardActorKind.Person || writer.principal.isNullOrBlank()) return false
    if (contextOwner?.principal == writer.principal) return true
    if (recorded?.kind != BoardActorKind.Person) return false
    recorded.principal?.let { return it == writer.principal }
    val members = PlanData.members(at).toList()
    val adder = members.resolvePlanMember(recorded, recorded = true) ?: return false
    return members.resolvePlanMember(writer)?.id == adder.id
}

private fun requirePlanRevision(actual: Long, expected: Long) {
    require(expected == actual) { "The workspace graph changed. Read revision $actual before writing." }
}

private fun requireContextOwner(owner: BoardActor?) {
    require(owner == null || owner.kind == BoardActorKind.Person && !owner.principal.isNullOrBlank()) {
        "A context owner needs an authenticated person principal"
    }
}

internal fun WorkPlan.originalAdder(item: String): BoardActor? =
    changes.firstOrNull { change -> change.summary.any { it.startsWith("Added $item “") } }?.by

private class RefusedPlan(val applied: PlanApplied) : RuntimeException()
