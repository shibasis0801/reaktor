package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.PlanApplied
import dev.shibasis.reaktor.conductor.workspace.PlanKind
import dev.shibasis.reaktor.conductor.workspace.PlanOp
import dev.shibasis.reaktor.conductor.workspace.PlanPatch
import dev.shibasis.reaktor.conductor.workspace.PlanPriority
import dev.shibasis.reaktor.conductor.workspace.PlanRules
import dev.shibasis.reaktor.conductor.workspace.PlanStatus
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.PlanPlaybookFile")
data class PlanPlaybookFile(
    val title: String,
    val goal: String = "",
    val items: List<PlanPlaybookItem>,
    val thread: String? = null,
) {
    fun template(): Playbook = planTemplate(title, ordered().map { item ->
        planStep(item.key, item.kind, item.parent, item.after)
    })

    fun operations(current: WorkPlan?): List<PlanOp> = buildList {
        val source = ordered()
        for (item in source) {
            val previous = current?.item(item.key)
            if (previous == null) {
                add(PlanOp.Add(item.title, item.key, item.detail, item.status, item.parent,
                    refs = item.refs, kind = item.kind, priority = item.priority, reason = item.reason))
                continue
            }
            val moved = previous.parent != item.parent
            val title = item.title.takeUnless { it == previous.title }
            val detail = item.detail.takeUnless { it == previous.detail }
            val refs = item.refs.takeUnless { it.toSet() == previous.refs.toSet() }
            val kind = item.kind.takeUnless { it == previous.kind }
            val priority = item.priority.takeUnless { it == previous.priority }
            if (moved || title != null || detail != null || refs != null || kind != null || priority != null) {
                add(PlanOp.Update(item.key, title, detail, item.parent.takeIf { moved }, moved && item.parent == null,
                    refs, kind = kind, priority = priority))
            }
        }
        for (item in source) {
            val existing = current?.item(item.key)?.after.orEmpty()
            (existing - item.after.toSet()).forEach { add(PlanOp.Disconnect(it, item.key)) }
        }
        for (item in source) {
            val existing = current?.item(item.key)?.after.orEmpty()
            (item.after - existing.toSet()).forEach { add(PlanOp.Connect(it, item.key)) }
        }
    }

    fun stage(thread: String, current: WorkPlan?, base: Long, by: BoardActor, now: Long): PlanApplied {
        require(current == null || thread == current.thread)
        require(base == (current?.revision ?: 0L)) { "Read the current plan revision before importing" }
        val ops = operations(current)
        val seed = current ?: PlanRules.start(thread, PlanPatch(title = title), by, now)
        if (current != null && ops.isEmpty() && current.title == title && current.goal == goal) return PlanApplied(current)
        val batches = ops.chunked(PlanRules.MaxOps).ifEmpty { listOf(emptyList()) }
        var staged = seed
        for ((index, batch) in batches.withIndex()) {
            val applied = PlanRules.apply(staged, PlanPatch(
                ops = batch,
                title = title.takeIf { index == 0 && it != staged.title },
                goal = goal.takeIf { index == 0 && it != staged.goal },
                base = staged.revision,
                message = "Import playbook",
            ), by, now)
            if (applied.refused.isNotEmpty()) return PlanApplied(seed, applied.refused)
            staged = applied.plan
        }
        return PlanApplied(staged, news = staged.news(base, null))
    }

    private fun ordered(): List<PlanPlaybookItem> {
        require(title.isNotBlank() && items.isNotEmpty())
        val keys = items.map(PlanPlaybookItem::key).toSet()
        require(keys.size == items.size && keys.all(PlanRules.Key::matches)) { "Playbook item keys must be unique and valid" }
        for (item in items) {
            require(item.parent == null || item.parent in keys) { "Unknown parent of ${item.key}" }
            require(item.after.all { it in keys } && item.after.distinct().size == item.after.size) { "Invalid needs of ${item.key}" }
        }
        val source = order { listOfNotNull(it.parent) }
        planTemplate(title, source.map { planStep(it.key, it.kind, it.parent, it.after) }).ordered()
        return source
    }

    private fun order(needs: (PlanPlaybookItem) -> List<String>): List<PlanPlaybookItem> {
        val pending = items.toMutableList()
        val placed = mutableSetOf<String>()
        return buildList {
            while (pending.isNotEmpty()) {
                val index = pending.indexOfFirst { item -> needs(item).all { it in placed } }
                require(index >= 0) { "Playbook declarations contain a cycle" }
                val item = pending.removeAt(index)
                add(item)
                placed += item.key
            }
        }
    }

    companion object {
        fun decode(text: String): PlanPlaybookFile = Json.decodeFromString<PlanPlaybookFile>(text).also { it.ordered() }
    }
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.PlanPlaybookItem")
data class PlanPlaybookItem(
    val key: String,
    val title: String,
    val kind: PlanKind = PlanKind.Task,
    val detail: String = "",
    val priority: PlanPriority = PlanPriority.Normal,
    val status: PlanStatus = PlanStatus.Todo,
    val parent: String? = null,
    val after: List<String> = emptyList(),
    val refs: List<String> = emptyList(),
    val reason: String = "",
)


internal fun planTemplate(title: String, steps: List<PlaybookStep>) =
    Playbook(title, mapOf("author" to ActorRole.PERSON, "worker" to ActorRole.AGENT), steps)

internal fun planStep(key: String, kind: PlanKind, parent: String?, after: List<String>): PlaybookStep {
    val action = when (kind) {
        PlanKind.Check -> PlaybookAction.Check(key)
        PlanKind.Decision -> PlaybookAction.Decision(key, creditorDecides = true)
        else -> PlaybookAction.Agent(key)
    }
    val needs = after.takeIf { it.isNotEmpty() }?.let { ids -> PlaybookNeed.All(ids.map { PlaybookNeed.At(it) }) }
    return PlaybookStep(key, action, "worker", "author", needs, parent = parent)
}
