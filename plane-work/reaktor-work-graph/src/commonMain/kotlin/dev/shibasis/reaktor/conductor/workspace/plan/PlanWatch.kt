package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.PlanData
import dev.shibasis.reaktor.conductor.workspace.PlanItem
import dev.shibasis.reaktor.conductor.workspace.PlanStatus
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.WorkspaceGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanWatchRequest")
data class PlanWatchRequest(
    val after: Long? = null,
    val threads: Set<String> = emptySet(),
    val items: Set<String> = emptySet(),
    val statuses: Set<PlanStatus> = emptySet(),
    val timeoutMillis: Long = 20_000,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanWatchChange")
data class PlanWatchChange(
    val thread: String,
    val item: String? = null,
    val previousStatus: PlanStatus? = null,
    val status: PlanStatus? = null,
    val leaseUntil: Long? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanWatchReply")
data class PlanWatchReply(
    val revision: Long,
    val nextDue: Long? = null,
    val changes: List<PlanWatchChange> = emptyList(),
    val timedOut: Boolean = false,
    val reset: Boolean = false,
    val more: Boolean = false,
)

suspend fun WorkspaceGraph.watchPlans(request: PlanWatchRequest): PlanWatchReply {
    require(request.timeoutMillis in 1..25_000) { "A plan watch can wait from 1 to 25000 milliseconds" }
    require(request.threads.size <= 64 && request.items.size <= 128) { "A plan watch takes up to 64 threads and 128 items" }
    val head = snapshot()
    val after = request.after ?: return PlanWatchReply(head.revision, WatchedPlans(head, request).nextDue())
    require(after in 0..head.revision) { "The requested graph revision is outside this workspace's history" }
    var scannedRevision = after
    var previous: WatchedPlans? = null
    var matched: PlanWatchReply? = null
    return withTimeoutOrNull(request.timeoutMillis) {
        val base = (if (after == head.revision) head else atRevision(after))
            ?: return@withTimeoutOrNull resetPlans(request)
        var scanned = base
        previous = WatchedPlans(base, request)
        while (true) {
            val latest = changes.first { it.revision > scannedRevision }
            fun inspect(next: Snapshot): Boolean {
                val current = WatchedPlans(next, request)
                val differences = requireNotNull(previous).diff(current)
                previous = current
                scannedRevision = next.revision
                if (differences.isEmpty()) return true
                matched = PlanWatchReply(next.revision, current.nextDue(), differences.take(MaxWatchChanges),
                    more = differences.size > MaxWatchChanges)
                return false
            }
            if (latest.revision == scannedRevision + 1) {
                inspect(latest)
                scanned = latest
            } else {
                scanned = replayPublications(scanned, latest.revision, ::inspect) ?: return@withTimeoutOrNull resetPlans(request)
            }
            matched?.let { return@withTimeoutOrNull it }
        }
        @Suppress("UNREACHABLE_CODE")
        error("Plan watch stopped unexpectedly")
    } ?: matched ?: PlanWatchReply(scannedRevision, previous?.nextDue(), timedOut = true)
}

private fun WorkspaceGraph.resetPlans(request: PlanWatchRequest): PlanWatchReply {
    val head = snapshot()
    return PlanWatchReply(head.revision, WatchedPlans(head, request).nextDue(), reset = true)
}

private const val MaxWatchChanges = 128

private class WatchedPlans(at: Snapshot, private val request: PlanWatchRequest) {
    private data class Item(val planItem: PlanItem, val review: PlanCompletionReview?)
    private data class Plan(val metadata: WorkPlan, val items: Map<String, Item>)

    private val plans = PlanData.documents(at)
        .filter { (_, _, document) -> request.threads.isEmpty() || document.metadata.thread in request.threads }
        .associate { (_, _, document) ->
            val plan = document.project(at)
            plan.thread to Plan(
                plan.copy(items = emptyList(), revision = 0L, updatedAt = 0L, changes = emptyList()),
                plan.items.filter { request.items.isEmpty() || it.id in request.items || "${plan.thread}#${it.id}" in request.items }
                    .associate { it.id to Item(it, document.pending(at, it.id)) },
            )
        }

    fun nextDue(): Long? = plans.values.asSequence().flatMap { it.items.values.asSequence() }
        .map { it.planItem }.filter { accepted(it.status) }.mapNotNull { it.lease?.expiresAt }.minOrNull()

    fun diff(current: WatchedPlans): List<PlanWatchChange> = buildList {
        for (thread in plans.keys + current.plans.keys) {
            val old = plans[thread]
            val new = current.plans[thread]
            val before = old?.items.orEmpty()
            val after = new?.items.orEmpty()
            for (id in before.keys + after.keys) {
                val from = before[id]
                val to = after[id]
                if (from != to && (accepted(from?.planItem?.status) || accepted(to?.planItem?.status))) {
                    add(PlanWatchChange(thread, id, from?.planItem?.status, to?.planItem?.status, to?.planItem?.lease?.expiresAt))
                    if (size > MaxWatchChanges) return@buildList
                }
            }
            if (request.items.isEmpty() && request.statuses.isEmpty() && old?.metadata != new?.metadata) {
                add(PlanWatchChange(thread))
                if (size > MaxWatchChanges) return@buildList
            }
        }
    }

    private fun accepted(status: PlanStatus?): Boolean =
        status != null && (request.statuses.isEmpty() || status in request.statuses)
}
