package dev.shibasis.reaktor.conductor.workspace.board

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.PlanData
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.plan.PlanCompletionReview
import dev.shibasis.reaktor.conductor.workspace.plan.PlanPolicy
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.WorkspaceGraph

class WorkspacePlanSnapshot internal constructor(val snapshot: Snapshot) {
    val revision: Long get() = snapshot.revision

    data class Item(val commitment: WorkId, val parent: String?, val prerequisites: List<String>)

    fun plan(thread: String): WorkPlan? = PlanData.document(snapshot, thread)?.third?.project(snapshot)

    fun policy(thread: String): PlanPolicy? = PlanData.document(snapshot, thread)?.third?.policy

    fun adder(thread: String, item: String): BoardActor? = PlanData.document(snapshot, thread)?.third?.adder(item)

    fun pendingCompletion(thread: String, item: String): PlanCompletionReview? =
        PlanData.document(snapshot, thread)?.third?.pending(snapshot, item)

    fun reviews(thread: String): List<PlanCompletionReview> = PlanData.document(snapshot, thread)?.third?.reviews.orEmpty()

    val items: Map<Pair<String, String>, Item> by lazy {
        buildMap {
            for ((_, _, document) in PlanData.documents(snapshot)) {
                val plan = document.project(snapshot)
                for (item in plan.items) {
                    put(plan.thread to item.id, Item(document.entries.getValue(item.id).commitment, item.parent, item.after))
                }
            }
        }
    }
}

fun WorkspaceGraph.readPlans(): WorkspacePlanSnapshot = WorkspacePlanSnapshot(snapshot())
