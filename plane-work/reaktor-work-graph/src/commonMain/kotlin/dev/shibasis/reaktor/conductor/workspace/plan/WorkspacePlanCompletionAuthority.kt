package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.PlanData
import dev.shibasis.reaktor.conductor.workspace.board.WorkspacePlanSnapshot

fun WorkspacePlanSnapshot.canDecideCompletion(thread: String, item: String, by: BoardActor, contextOwner: BoardActor?): Boolean {
    val document = PlanData.document(snapshot, thread)?.third ?: return false
    if (document.policy != PlanPolicy.ContextOwnerOrAdder || item !in document.entries) return false
    return canDecidePlanReview(snapshot, document.adder(item), by, contextOwner)
}
