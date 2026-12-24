package dev.shibasis.reaktor.conductor.workspace

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Latest authorship and human baseline for one section of a living project plan document. */
@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanSectionAuthor")
data class PlanSectionAuthor(
    val key: String,
    val heading: String,
    val by: BoardActor,
    val revision: Long,
    val updatedAt: Long,
    val humanText: String? = null,
    val humanBy: BoardActor? = null,
    val humanAt: Long? = null,
)

/** Records a human-written section of the living plan that an agent revised to improve or correct it. */
@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanHumanAmendment")
data class PlanHumanAmendment(
    val id: String,
    val sectionKey: String,
    val heading: String,
    val humanText: String,
    val agentText: String,
    val humanBy: BoardActor? = null,
    val agentBy: BoardActor,
    val reason: String = "",
    val revision: Long,
    val at: Long,
    val accepted: Boolean = false,
)

/** Records a solution chosen through multi-agent deliberation (Council, Trio, Duo, or Compare). */
@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanCouncilRecord")
data class PlanCouncilRecord(
    val id: String = "",
    val title: String,
    val mode: String = "Council",
    val participants: List<String> = emptyList(),
    val decision: String,
    val rationale: String = "",
    val itemId: String? = null,
    val runId: String? = null,
    val revision: Long = 0,
    val at: Long = 0,
)

data class PlanDocumentChunk(
    val key: String,
    val heading: String,
    val anchor: String?,
    val markdown: String,
)

data class PlanProvenanceUpdate(
    val sections: List<PlanSectionAuthor>,
    val amendments: List<PlanHumanAmendment>,
)

object PlanDocumentProvenance {
    const val AutoSeedAuthorName = "Hangar Plan Seed"
    private const val MaxAmendments = 50
    private const val MaxSnapshotChars = 12_000
    private val HeadingLine = Regex("""^(#{1,4})\s+(.+?)\s*$""")
    private val AnchorSuffix = Regex("""^(.*?)\s*\{#([A-Za-z0-9][A-Za-z0-9._-]{0,63})\}\s*$""")
    private val NonSlug = Regex("""[^a-z0-9]+""")

    fun splitSections(markdown: String): List<PlanDocumentChunk> {
        val normalized = markdown.replace("\r\n", "\n").replace('\r', '\n')
        if (normalized.isBlank()) return emptyList()
        val lines = normalized.lines()
        var startIndex = 0
        if (lines.firstOrNull()?.trim() == "---") {
            val closing = lines.drop(1).indexOfFirst { it.trim() == "---" }
            if (closing >= 0) startIndex = closing + 2
        }
        val raw = mutableListOf<Triple<String, String?, MutableList<String>>>()
        var inFence = false
        for (i in startIndex until lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence
            }
            val match = if (!inFence) HeadingLine.matchEntire(line) else null
            if (match != null) {
                val rawHeading = match.groupValues[2].trim().trimEnd('#').trim()
                val anchorMatch = AnchorSuffix.matchEntire(rawHeading)
                val title = (anchorMatch?.groupValues?.get(1) ?: rawHeading).trim().ifEmpty { "Section" }
                val anchor = anchorMatch?.groupValues?.get(2)?.trim()?.takeIf(String::isNotEmpty)
                raw += Triple(title, anchor, mutableListOf(line))
            } else {
                if (raw.isEmpty()) {
                    if (line.isBlank()) continue
                    raw += Triple("Overview", null, mutableListOf(line))
                } else {
                    raw.last().third += line
                }
            }
        }
        val seen = HashMap<String, Int>()
        return raw.mapNotNull { (title, anchor, body) ->
            val text = body.joinToString("\n").trim()
            if (text.isEmpty()) return@mapNotNull null
            val baseKey = anchor?.lowercase() ?: slug(title)
            val count = (seen[baseKey] ?: 0) + 1
            seen[baseKey] = count
            val key = if (count == 1) baseKey else "$baseKey-$count"
            PlanDocumentChunk(key = key, heading = title, anchor = anchor, markdown = text)
        }
    }

    fun reconcile(
        previousText: String?,
        nextText: String,
        previousAuthors: List<PlanSectionAuthor>,
        previousAmendments: List<PlanHumanAmendment>,
        by: BoardActor,
        revision: Long,
        now: Long,
        message: String?,
    ): PlanProvenanceUpdate {
        val prevChunks = previousText?.let(::splitSections).orEmpty().associateBy { it.key }
        val nextChunks = splitSections(nextText)
        val authorByKey = previousAuthors.associateBy { it.key }
        val amendmentsBySection = LinkedHashMap<String, PlanHumanAmendment>()
        previousAmendments.forEach { amendmentsBySection[it.sectionKey] = it }

        val updatedAuthors = nextChunks.map { chunk ->
            val prevAuthor = authorByKey[chunk.key]
            val prevText = prevChunks[chunk.key]?.markdown
            val changed = prevText == null || normalizeCompare(prevText) != normalizeCompare(chunk.markdown)
            when {
                !changed && prevAuthor != null -> prevAuthor.copy(heading = chunk.heading)
                by.kind == BoardActorKind.Person -> {
                    amendmentsBySection.remove(chunk.key)
                    PlanSectionAuthor(
                        key = chunk.key,
                        heading = chunk.heading,
                        by = by,
                        revision = revision,
                        updatedAt = now,
                        humanText = chunk.markdown.take(MaxSnapshotChars),
                        humanBy = by,
                        humanAt = now,
                    )
                }
                else -> {
                    val humanBaseline = prevAuthor?.humanText
                        ?: prevText?.takeIf { prevAuthor?.by?.kind == BoardActorKind.Person }
                    if (humanBaseline != null && normalizeCompare(humanBaseline) != normalizeCompare(chunk.markdown)) {
                        val reason = message?.trim().orEmpty()
                            .ifBlank { "Revised by ${by.name} to align with project progress" }
                            .take(600)
                        amendmentsBySection[chunk.key] = PlanHumanAmendment(
                            id = "${chunk.key}@r$revision",
                            sectionKey = chunk.key,
                            heading = chunk.heading,
                            humanText = humanBaseline.take(MaxSnapshotChars),
                            agentText = chunk.markdown.take(MaxSnapshotChars),
                            humanBy = prevAuthor?.humanBy ?: prevAuthor?.by,
                            agentBy = by,
                            reason = reason,
                            revision = revision,
                            at = now,
                            accepted = false,
                        )
                    }
                    PlanSectionAuthor(
                        key = chunk.key,
                        heading = chunk.heading,
                        by = by,
                        revision = revision,
                        updatedAt = now,
                        humanText = humanBaseline?.take(MaxSnapshotChars),
                        humanBy = prevAuthor?.humanBy ?: prevAuthor?.by?.takeIf { it.kind == BoardActorKind.Person },
                        humanAt = prevAuthor?.humanAt ?: prevAuthor?.updatedAt?.takeIf { prevAuthor.by.kind == BoardActorKind.Person },
                    )
                }
            }
        }

        // Track if an agent removed a human-authored section completely.
        val nextKeys = nextChunks.mapTo(HashSet()) { it.key }
        if (by.kind != BoardActorKind.Person) {
            for ((key, prevAuthor) in authorByKey) {
                if (key in nextKeys) continue
                val humanBaseline = prevAuthor.humanText ?: prevChunks[key]?.markdown?.takeIf { prevAuthor.by.kind == BoardActorKind.Person }
                if (humanBaseline != null) {
                    val reason = message?.trim().orEmpty()
                        .ifBlank { "Section removed by ${by.name}" }
                        .take(600)
                    amendmentsBySection[key] = PlanHumanAmendment(
                        id = "$key@r$revision",
                        sectionKey = key,
                        heading = prevAuthor.heading,
                        humanText = humanBaseline.take(MaxSnapshotChars),
                        agentText = "",
                        humanBy = prevAuthor.humanBy ?: prevAuthor.by,
                        agentBy = by,
                        reason = reason,
                        revision = revision,
                        at = now,
                        accepted = false,
                    )
                }
            }
        } else {
            // Human explicitly deleted a section: clear any stale amendment on it.
            val removedKeys = amendmentsBySection.keys.filter { it !in nextKeys }
            removedKeys.forEach(amendmentsBySection::remove)
        }

        return PlanProvenanceUpdate(
            sections = updatedAuthors,
            amendments = amendmentsBySection.values.toList().takeLast(MaxAmendments),
        )
    }

    fun restoreHumanSection(currentMarkdown: String, amendment: PlanHumanAmendment): String {
        val sections = splitSections(currentMarkdown)
        val idx = sections.indexOfFirst { it.key == amendment.sectionKey }
        if (idx < 0) {
            val trimmed = currentMarkdown.trimEnd()
            return if (trimmed.isEmpty()) amendment.humanText else "$trimmed\n\n${amendment.humanText}"
        }
        val rebuilt = sections.mapIndexed { i, chunk ->
            if (i == idx) amendment.humanText.trim() else chunk.markdown.trim()
        }
        return rebuilt.filter(String::isNotBlank).joinToString("\n\n")
    }

    fun generateMermaidDiagram(plan: WorkPlan): String {
        val activeItems = plan.items.filter { plan.state(it.id) != PlanStatus.Dropped }
        if (activeItems.isEmpty()) {
            return buildString {
                appendLine("flowchart LR")
                appendLine("  vision[\"Vision & Goals\"] --> design[\"Architecture & Plan\"]")
                appendLine("  design --> build[\"Execution & Checks\"]")
            }.trimEnd()
        }
        val byId = activeItems.associateBy { it.id }
        val topComponents = activeItems.filter {
            (it.kind == PlanKind.Component || plan.parts(it.id).isNotEmpty()) &&
                (it.parent == null || it.parent !in byId)
        }
        val primaries = (if (topComponents.size >= 2) topComponents else activeItems.filter { it.parent == null || it.parent !in byId })
            .ifEmpty { activeItems }
            .take(12)
        val primaryIds = primaries.mapTo(LinkedHashSet()) { it.id }

        fun ownerOf(id: String): String? {
            var cur = byId[id]
            val seen = HashSet<String>()
            while (cur != null && seen.add(cur.id)) {
                if (cur.id in primaryIds) return cur.id
                cur = cur.parent?.let(byId::get)
            }
            return null
        }

        fun safeNodeId(raw: String): String {
            val cleaned = raw.lowercase().replace(Regex("[^a-z0-9_]"), "_").trim('_')
            return if (cleaned.isEmpty() || !cleaned[0].isLetter()) "n_$cleaned" else cleaned
        }

        fun cleanLabel(title: String): String = title
            .replace("\"", "'")
            .replace("\n", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(42)

        val nodeIdMap = LinkedHashMap<String, String>()
        val usedIds = HashSet<String>()
        for (item in primaries) {
            var candidate = safeNodeId(item.id)
            var suffix = 2
            while (!usedIds.add(candidate)) candidate = "${safeNodeId(item.id)}_${suffix++}"
            nodeIdMap[item.id] = candidate
        }

        val depEdges = LinkedHashSet<Pair<String, String>>()
        val relEdges = LinkedHashSet<Triple<String, String, String>>()
        for (item in activeItems) {
            val toOwner = ownerOf(item.id) ?: continue
            for (dep in item.after) {
                val fromOwner = ownerOf(dep) ?: continue
                if (fromOwner != toOwner) depEdges += fromOwner to toOwner
            }
            for (rel in item.relations) {
                val targetOwner = ownerOf(rel.to) ?: continue
                if (targetOwner != toOwner) {
                    val label = rel.label.replace("\"", "'").replace("|", "/").trim().take(24)
                    relEdges += Triple(toOwner, targetOwner, label)
                }
            }
        }

        return buildString {
            appendLine("flowchart LR")
            for (item in primaries) {
                val nid = nodeIdMap.getValue(item.id)
                val label = cleanLabel(item.title)
                val shape = when (item.kind) {
                    PlanKind.Decision -> "$nid{\"$label\"}"
                    PlanKind.Check -> "$nid([\"$label\"])"
                    else -> "$nid[\"$label\"]"
                }
                appendLine("  $shape")
            }
            if (depEdges.isEmpty() && relEdges.isEmpty() && primaries.size >= 2) {
                // Connect top-level tracks to a clear shared goal node when no explicit edges exist yet.
                val rootId = "thread_goal"
                val goalLabel = cleanLabel(plan.title).take(36)
                appendLine("  $rootId([\"$goalLabel\"])")
                primaries.forEach { item ->
                    appendLine("  $rootId --> ${nodeIdMap.getValue(item.id)}")
                }
            } else {
                depEdges.take(24).forEach { (from, to) ->
                    appendLine("  ${nodeIdMap.getValue(from)} --> ${nodeIdMap.getValue(to)}")
                }
                relEdges.take(16).forEach { (from, to, label) ->
                    if (label.isBlank()) {
                        appendLine("  ${nodeIdMap.getValue(from)} -.-> ${nodeIdMap.getValue(to)}")
                    } else {
                        appendLine("  ${nodeIdMap.getValue(from)} -. \"$label\" .-> ${nodeIdMap.getValue(to)}")
                    }
                }
            }
        }.trimEnd()
    }

    fun starterOverview(plan: WorkPlan): String = buildString {
        val activeItems = plan.items.filter { plan.state(it.id) != PlanStatus.Dropped }
        val components = plan.components().filter { plan.state(it.id) != PlanStatus.Dropped }
        val openDecisions = activeItems.filter { it.kind == PlanKind.Decision && plan.state(it.id) != PlanStatus.Done }
        val checks = activeItems.filter { it.kind == PlanKind.Check }
        val upcomingLeaves = plan.leaves().filter { it.status == PlanStatus.Doing || it.status == PlanStatus.Todo }

        appendLine("# ${plan.title}")
        appendLine()
        appendLine("## Vision & Direction {#vision}")
        appendLine("> [!IMPORTANT] Thread Vision")
        val visionLine = plan.goal.trim().ifBlank {
            if (components.isNotEmpty()) {
                val scopeNames = components.take(4).joinToString(", ") { it.title }
                "Align humans and agents on delivering **${plan.title}** across $scopeNames — defining the architecture, execution sequence, and verification bar for this thread."
            } else if (activeItems.isNotEmpty()) {
                "Define the goal, design, and execution plan for **${plan.title}** so humans and agents share one living source of truth."
            } else {
                "Define what we are building and aiming to achieve in **${plan.title}**, why it matters, and what verified success looks like."
            }
        }
        appendLine("> $visionLine")
        appendLine()
        if (upcomingLeaves.isNotEmpty()) {
            val activeCount = upcomingLeaves.count { it.status == PlanStatus.Doing }
            val plannedCount = upcomingLeaves.count { it.status == PlanStatus.Todo }
            appendLine(
                "This living plan tracks what we are building and planning to achieve in this thread " +
                    "($activeCount active, $plannedCount planned deliverables across ${components.size.coerceAtLeast(1)} area${if (components.size == 1) "" else "s"}).",
            )
        } else {
            appendLine("Keep this living plan updated with the thread's vision, architectural tradeoffs, diagrams, and upcoming goals so every human and agent stays aligned.")
        }

        appendLine()
        appendLine("## Architecture & Execution Flow {#architecture}")
        appendLine("```mermaid")
        appendLine(generateMermaidDiagram(plan))
        appendLine("```")

        appendLine()
        appendLine("## What We Are Planning to Achieve {#plan-ahead}")
        if (components.isNotEmpty()) {
            val topComponents = components.filter { c -> c.parent == null || components.none { it.id == c.parent } }
                .ifEmpty { components }
                .take(10)
            for (component in topComponents) {
                val parts = plan.parts(component.id).filter { plan.state(it.id) != PlanStatus.Dropped }
                val activeParts = parts.filter { plan.state(it.id) != PlanStatus.Done }
                val summary = firstMeaningfulLine(component.detail)
                appendLine()
                appendLine("### ${component.title} {#${component.id}}")
                if (summary != null) {
                    appendLine(summary)
                }
                val showcase = (activeParts.ifEmpty { parts }).take(6)
                if (showcase.isNotEmpty()) {
                    showcase.forEach { part ->
                        val note = firstMeaningfulLine(part.detail)?.let { " — $it" }.orEmpty()
                        val tag = when (part.kind) {
                            PlanKind.Decision -> "[Decision] "
                            PlanKind.Check -> "[Verify] "
                            else -> ""
                        }
                        appendLine("- ${tag}**${part.title}** (`#${part.id}`)$note")
                    }
                } else if (summary == null) {
                    appendLine("- Deliver and verify **${component.title}** (`#${component.id}`).")
                }
            }
        } else if (activeItems.isNotEmpty()) {
            val showcase = (upcomingLeaves.ifEmpty { activeItems }).take(10)
            showcase.forEach { item ->
                val note = firstMeaningfulLine(item.detail)?.let { " — $it" }.orEmpty()
                appendLine("- **${item.title}** (`#${item.id}`)$note")
            }
        } else {
            appendLine("- Outline the core components, milestones, and expected outcomes for this thread.")
        }

        appendLine()
        appendLine("## Open Decisions & Verification Bar {#guardrails}")
        if (openDecisions.isNotEmpty()) {
            appendLine("> [!DECISION] Needs Human Ruling")
            openDecisions.take(5).forEach { dec ->
                appendLine("> - **${dec.title}** (`#${dec.id}`)")
            }
            appendLine()
        }
        if (checks.isNotEmpty()) {
            appendLine("**Key verification gates:**")
            checks.take(6).forEach { check ->
                appendLine("- **${check.title}** (`#${check.id}`)")
            }
        } else {
            appendLine("- Keep the DAG and this living plan synchronized as scope evolves; use `> [!IMPORTANT]` callouts and `mermaid` diagrams for architectural changes.")
        }
    }.trimEnd()

    fun extractCouncilSummary(output: String, maxChars: Int = 420): String {
        val cleaned = output.replace("\r\n", "\n")
            .lines()
            .filterNot { line ->
                val t = line.trim()
                t.startsWith("```") || t.startsWith("---") || t.isEmpty()
            }
            .map { it.trim().trimStart('#', '-', '*', '>', ' ') }
            .filter { it.length >= 4 }
        if (cleaned.isEmpty()) return "Multi-agent deliberation completed."
        val joined = cleaned.take(4).joinToString(" ").replace(Regex("\\s+"), " ").trim()
        return if (joined.length <= maxChars) joined else joined.take(maxChars - 1).trimEnd() + "…"
    }

    private fun firstMeaningfulLine(detail: String): String? = detail
        .lineSequence()
        .map { it.trim().trimStart('#', '-', '*', '>', ' ') }
        .firstOrNull { it.length >= 6 && !it.startsWith("```") }
        ?.take(180)

    private fun slug(heading: String): String =
        heading.lowercase().replace(NonSlug, "-").trim('-').take(48).ifEmpty { "section" }

    private fun normalizeCompare(text: String): String =
        text.replace("\r\n", "\n").lines().joinToString("\n") { it.trimEnd() }.trim()
}
