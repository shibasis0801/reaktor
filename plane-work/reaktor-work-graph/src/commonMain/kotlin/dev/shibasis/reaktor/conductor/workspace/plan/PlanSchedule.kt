package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.PlanItem
import dev.shibasis.reaktor.conductor.workspace.PlanKind
import dev.shibasis.reaktor.conductor.workspace.PlanPriority
import dev.shibasis.reaktor.conductor.workspace.PlanStatus
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanCandidate")
data class PlanCandidate(
    val thread: String,
    val revision: Long,
    val item: PlanItem,
    val priority: PlanPriority,
    val inherited: Boolean,
    val unblocks: Int,
    val age: Long,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanNext")
data class PlanNext(
    val candidate: PlanCandidate? = null,
    val reason: String = "",
    val quota: String = "Remaining quota is unknown",
)

object PlanSchedule {
    fun ranked(plan: WorkPlan): List<PlanCandidate> = PlanAnalysis.ranked(plan)

    internal fun calculateRanking(plan: WorkPlan): List<PlanCandidate> {
        val items = plan.items.associateBy { it.id }
        val children = plan.items.groupBy { it.parent }
        val states = plan.items.associate { it.id to plan.state(it.id) }
        val open = plan.items.filter { states[it.id] !in setOf(PlanStatus.Done, PlanStatus.Dropped) }
        fun ancestors(item: PlanItem): List<PlanItem> =
            generateSequence(item.parent?.let(items::get)) { it.parent?.let(items::get) }.take(items.size).toList()
        val parents = open.associate { it.id to ancestors(it) }
        val dependents = mutableMapOf<String, MutableSet<String>>()
        open.forEach { item ->
            (item.after + parents[item.id].orEmpty().flatMap { it.after } + children[item.id].orEmpty().map { it.id }).distinct().forEach { dependency ->
                dependents.getOrPut(dependency) { linkedSetOf() }.add(item.id)
            }
        }
        return open.filter { item ->
            item.kind != PlanKind.Component && children[item.id].isNullOrEmpty() &&
                parents[item.id].orEmpty().none { states[it.id] in setOf(PlanStatus.Done, PlanStatus.Dropped) }
        }.map { item ->
            val followers = linkedSetOf(item.id)
            val queue = ArrayDeque(listOf(item.id))
            while (queue.isNotEmpty()) {
                dependents[queue.removeFirst()].orEmpty().forEach { if (followers.add(it)) queue.addLast(it) }
            }
            val priority = followers.mapNotNull(items::get).maxOf { it.priority }
            PlanCandidate(plan.thread, plan.revision, item, priority, priority > item.priority,
                followers.count { it != item.id && children[it].isNullOrEmpty() && items[it]?.kind != PlanKind.Component },
                item.createdAt.takeIf { it > 0 } ?: plan.createdAt)
        }.sortedWith(compareByDescending<PlanCandidate> { it.priority }.thenByDescending { it.unblocks }.thenBy { it.age })
    }

    fun ready(plan: WorkPlan): List<PlanCandidate> = ranked(plan).filter { it.item.status == PlanStatus.Todo && unblocked(plan, it.item) }

    fun unblocked(plan: WorkPlan, item: PlanItem): Boolean {
        val parents = generateSequence(item.parent?.let(plan::item)) { it.parent?.let(plan::item) }.take(plan.items.size)
        return (item.after + parents.flatMap { it.after }).all { plan.state(it) == PlanStatus.Done }
    }

    fun conflicts(left: List<String>, right: List<String>): Boolean {
        val a = left.filter { it.startsWith("file:") }.map { it.removePrefix("file:").removeSuffix("/") }
        val b = right.filter { it.startsWith("file:") }.map { it.removePrefix("file:").removeSuffix("/") }
        if (a.isNotEmpty() && b.isNotEmpty()) return a.any { x -> b.any { y -> x == y || x.startsWith("$y/") || y.startsWith("$x/") } }
        return left.filter { it.startsWith("module:") }.intersect(right.filter { it.startsWith("module:") }.toSet()).isNotEmpty()
    }
}
