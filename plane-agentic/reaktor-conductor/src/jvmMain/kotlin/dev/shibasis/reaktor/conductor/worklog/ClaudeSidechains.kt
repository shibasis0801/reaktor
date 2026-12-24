package dev.shibasis.reaktor.conductor.worklog

import dev.shibasis.reaktor.conductor.ActivityKind
import dev.shibasis.reaktor.conductor.ActivityStatus
import dev.shibasis.reaktor.conductor.AgentActivityItem
import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.AgentUsage
import dev.shibasis.reaktor.conductor.NativeAgentState
import dev.shibasis.reaktor.conductor.ReasoningFidelity
import dev.shibasis.reaktor.conductor.telemetry.ClaudeTelemetry
import dev.shibasis.reaktor.conductor.telemetry.TelemetrySample
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Preserved Claude Code sidechain / child-agent branch linked to a parent session.
 *
 * Child turns and token usage are tracked separately from parent turns so parent and child
 * totals can be rolled up cleanly without double-counting shared message IDs or parent `result` envelopes.
 */
internal data class ClaudeSidechain(
    val id: String,
    val parentSessionId: String?,
    val parentToolUseId: String?,
    val parentTurnIndex: Int,
    val agentId: String?,
    val model: String?,
    val log: WorkLog,
    val usage: AgentUsage,
    val samples: List<TelemetrySample>,
)

internal data class SidechainEmit(
    val parentSessionId: String?,
    val parentTurnIndex: Int,
    val emit: ((AgentEvent) -> Unit)?,
    val eventAgent: AgentId,
    val emitBlankText: Boolean = false,
)

internal class ClaudeSidechains(
    private val root: String?,
    private val subagent: (String) -> WorkLog?,
    private val parentMessageIds: Set<String>,
    private val totalTelemetry: ClaudeTelemetry.SessionCursor,
    private val totalSamples: MutableList<TelemetrySample>,
) {
    private class ParentCall(
        val id: String,
        val turnIndex: Int,
        val prompt: String?,
        var boundBranchKey: String? = null,
    )

    private class Branch(
        val key: String,
        var parentSessionId: String?,
        var parentToolUseId: String?,
        val parentTurnIndex: Int,
        var agentId: String?,
        val parser: ClaudeLog,
        val toolNames: MutableMap<String, String> = mutableMapOf(),
    )

    private val branches = linkedMapOf<String, Branch>()
    private val parentCalls = linkedMapOf<String, ParentCall>()
    private val toolByAgentId = mutableMapOf<String, String>()
    private val keyByUuid = mutableMapOf<String, String>()

    fun isEmpty(): Boolean = branches.isEmpty()

    fun registerParentCall(callId: String, turnIndex: Int, prompt: String?) {
        parentCalls[callId] = ParentCall(callId, turnIndex, prompt?.trim()?.takeIf(String::isNotEmpty))
    }

    fun linkAgent(agentId: String, toolUseId: String) {
        if (agentId.isBlank() || toolUseId.isBlank()) return
        toolByAgentId[agentId] = toolUseId
        val existingByAgent = branches["agent:$agentId"] ?: return
        existingByAgent.parentToolUseId = toolUseId
        parentCalls[toolUseId]?.boundBranchKey = existingByAgent.key
    }

    fun ingest(record: JsonObject, context: SidechainEmit) {
        val branch = resolveBranch(record, context)
        record.str("uuid")?.let { keyByUuid[it] = branch.key }
        if (branch.parentSessionId == null) {
            branch.parentSessionId = context.parentSessionId
        }
        val agentId = record.str("agentId")
        if (agentId != null) {
            if (branch.agentId == null) branch.agentId = agentId
            branch.parentToolUseId?.let { toolByAgentId[agentId] = it }
        }
        val isAssistant = record.str("type") == "assistant"
        val messageId = if (isAssistant) record.obj("message")?.str("id") else null
        val alreadyOnParent = messageId != null && messageId in parentMessageIds
        branch.parser.ingestChildLine(record, skipUsage = alreadyOnParent)
        if (isAssistant) {
            recordDeduplicatedTelemetry(record)
        }
        context.emit?.let { sink ->
            emitChildEvents(record, branch, context, sink)
        }
    }

    fun snapshots(): List<ClaudeSidechain> = branches.values.map { branch ->
        val childLog = branch.parser.log(earlier = false)
        ClaudeSidechain(
            id = branch.parentToolUseId ?: branch.key,
            parentSessionId = branch.parentSessionId,
            parentToolUseId = branch.parentToolUseId,
            parentTurnIndex = branch.parentTurnIndex,
            agentId = branch.agentId,
            model = branch.parser.model,
            log = childLog,
            usage = branch.parser.usage,
            samples = branch.parser.samples.toList(),
        )
    }

    fun stepsForCall(toolUseId: String): List<WorkStep> =
        branches.values
            .filter { it.parentToolUseId == toolUseId || it.key == toolUseId }
            .flatMap { it.parser.log(earlier = false).turns.flatMap(WorkTurn::steps) }

    fun standaloneLog(earlier: Boolean): WorkLog {
        val steps = branches.values.map(::toSyntheticSubagentStep)
        val started = steps.mapNotNull { it.at }.minOrNull()
        val ended = branches.values.mapNotNull { branch ->
            branch.parser.log(earlier = false).turns.mapNotNull { it.endedAt ?: it.startedAt }.maxOrNull()
        }.maxOrNull() ?: started
        val open = branches.values.any { !it.parser.ended }
        val turn = WorkTurn(
            id = "claude-sidechain",
            prompt = null,
            startedAt = started,
            endedAt = ended,
            steps = steps,
            open = open,
        )
        return WorkLog(listOf(turn), earlier)
    }

    fun attachTo(base: WorkLog): WorkLog {
        if (branches.isEmpty() || base.turns.isEmpty()) return base
        val linkedByToolId = branches.values
            .filter { it.parentToolUseId != null }
            .groupBy { requireNotNull(it.parentToolUseId) }
        val attachedKeys = mutableSetOf<String>()
        val updatedTurns = base.turns.map { turn ->
            attachLinkedBranches(turn, linkedByToolId, attachedKeys)
        }.toMutableList()
        branches.values
            .filter { it.key !in attachedKeys }
            .forEach { branch ->
                val targetIndex = branch.parentTurnIndex.coerceIn(0, updatedTurns.lastIndex)
                val targetTurn = updatedTurns[targetIndex]
                val synthetic = toSyntheticSubagentStep(branch)
                if (targetTurn.steps.none { it.id == synthetic.id }) {
                    updatedTurns[targetIndex] = targetTurn.copy(steps = targetTurn.steps + synthetic)
                }
            }
        return base.copy(turns = updatedTurns)
    }

    private fun attachLinkedBranches(
        turn: WorkTurn,
        linkedByToolId: Map<String, List<Branch>>,
        attachedKeys: MutableSet<String>,
    ): WorkTurn {
        var changed = false
        val nextSteps = turn.steps.map { step ->
            val subagentStep = step as? WorkStep.Subagent ?: return@map step
            val matched = linkedByToolId[subagentStep.id] ?: return@map step
            changed = true
            matched.forEach { attachedKeys += it.key }
            val inlineSteps = matched.flatMap { it.parser.log(earlier = false).turns.flatMap(WorkTurn::steps) }
            val prompt = subagentStep.prompt ?: matched.firstNotNullOfOrNull { it.parser.firstPrompt }
            val model = subagentStep.model ?: matched.firstNotNullOfOrNull { it.parser.model }
            subagentStep.copy(
                prompt = prompt,
                model = model,
                steps = mergeSubagentSteps(subagentStep.steps, inlineSteps),
            )
        }
        return if (changed) turn.copy(steps = nextSteps) else turn
    }

    private fun toSyntheticSubagentStep(branch: Branch): WorkStep.Subagent {
        val childLog = branch.parser.log(earlier = false)
        val childSteps = childLog.turns.flatMap(WorkTurn::steps)
        val firstAt = childLog.turns.mapNotNull { it.startedAt }.minOrNull()
            ?: childSteps.mapNotNull { it.at }.minOrNull()
        val label = branch.agentId?.let { "Sidechain $it" } ?: "Subagent"
        return WorkStep.Subagent(
            id = "$SYNTHETIC_PREFIX${branch.key}",
            at = firstAt,
            name = label,
            prompt = branch.parser.firstPrompt,
            model = branch.parser.model,
            steps = childSteps,
            result = branch.parser.answer.takeIf(String::isNotBlank),
            status = if (branch.parser.ended) StepStatus.Done else StepStatus.Running,
        )
    }

    private fun resolveBranch(record: JsonObject, context: SidechainEmit): Branch {
        val parentToolUseId = record.str("parent_tool_use_id")
        val agentId = record.str("agentId")
        val parentUuid = record.str("parentUuid")
        val resolvedToolUseId = parentToolUseId
            ?: agentId?.let(toolByAgentId::get)
            ?: matchParentCallByPrompt(record)
        val existingKey = findExistingKey(resolvedToolUseId, agentId, parentUuid)
        if (existingKey != null) {
            val existing = branches.getValue(existingKey)
            if (existing.parentToolUseId == null && resolvedToolUseId != null) {
                existing.parentToolUseId = resolvedToolUseId
                parentCalls[resolvedToolUseId]?.boundBranchKey = existing.key
            }
            return existing
        }
        val key = resolvedToolUseId
            ?: agentId?.let { "agent:$it" }
            ?: "turn:${maxOf(0, context.parentTurnIndex)}"
        val turnIndex = resolvedToolUseId?.let { parentCalls[it]?.turnIndex } ?: maxOf(0, context.parentTurnIndex)
        val created = Branch(
            key = key,
            parentSessionId = context.parentSessionId,
            parentToolUseId = resolvedToolUseId,
            parentTurnIndex = turnIndex,
            agentId = agentId,
            parser = ClaudeLog(root = root, cli = false, allowSidechainRoot = true, subagent = subagent),
        )
        branches[key] = created
        resolvedToolUseId?.let { parentCalls[it]?.boundBranchKey = key }
        return created
    }

    private fun findExistingKey(toolUseId: String?, agentId: String?, parentUuid: String?): String? {
        if (toolUseId != null) {
            branches[toolUseId]?.let { return it.key }
            branches.values.firstOrNull { it.parentToolUseId == toolUseId }?.let { return it.key }
        }
        if (agentId != null) {
            branches["agent:$agentId"]?.let { return it.key }
            branches.values.firstOrNull { it.agentId == agentId }?.let { return it.key }
        }
        if (parentUuid != null) {
            keyByUuid[parentUuid]?.takeIf(branches::containsKey)?.let { return it }
        }
        return null
    }

    private fun matchParentCallByPrompt(record: JsonObject): String? {
        if (record.str("type") != "user") return null
        val text = extractUserText(record) ?: return null
        return parentCalls.values.lastOrNull { call ->
            call.boundBranchKey == null && call.prompt == text
        }?.id
    }

    private fun extractUserText(record: JsonObject): String? {
        val message = record.obj("message") ?: return null
        val content = message["content"]
        if (content is JsonPrimitive) return content.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
        val blocks = message.list("content").mapNotNull { it as? JsonObject }
        if (blocks.any { it.str("type") == "tool_result" }) return null
        return blocks.filter { it.str("type") == "text" }
            .mapNotNull { it.str("text") }
            .joinToString("\n")
            .trim()
            .takeIf(String::isNotEmpty)
    }

    private fun recordDeduplicatedTelemetry(record: JsonObject) {
        totalTelemetry.ingest(record, subagentOverride = true)?.let { update ->
            val delta = update.delta
            if (delta.hasTokens || delta.costUsd != null || delta.compacted) {
                totalSamples += delta
            }
        }
    }

    private fun emitChildEvents(
        record: JsonObject,
        branch: Branch,
        context: SidechainEmit,
        sink: (AgentEvent) -> Unit,
    ) {
        val parentId = record.str("parent_tool_use_id") ?: branch.parentToolUseId ?: branch.key
        when (record.str("type")) {
            "assistant" -> emitAssistantChildEvents(record, branch, parentId, context, sink)
            "user" -> emitUserChildEvents(record, branch, parentId, context.eventAgent, sink)
        }
    }

    private fun emitAssistantChildEvents(
        record: JsonObject,
        branch: Branch,
        parentId: String,
        context: SidechainEmit,
        sink: (AgentEvent) -> Unit,
    ) {
        val agent = context.eventAgent
        val message = record.obj("message") ?: return
        val blocks = message.list("content").mapNotNull { it as? JsonObject }
        blocks.forEachIndexed { position, block ->
            when (block.str("type")) {
                "text" -> block.str("text")?.takeIf { context.emitBlankText || it.isNotBlank() }?.let { raw ->
                    sink(
                        AgentEvent.Activity(
                            agent,
                            AgentActivityItem(
                                id = "message:$parentId",
                                kind = ActivityKind.Agent,
                                title = "Subagent output",
                                output = raw,
                                parentId = parentId,
                            ),
                        ),
                    )
                }

                "thinking" -> block.str("thinking")?.trim()?.takeIf(String::isNotEmpty)?.let { text ->
                    sink(AgentEvent.Reasoning(agent, text, ReasoningFidelity.Thinking, parentId))
                }

                "tool_use" -> emitChildToolUse(block, position, branch, parentId, agent, sink)
            }
        }
    }

    private fun emitChildToolUse(
        block: JsonObject,
        position: Int,
        branch: Branch,
        parentId: String,
        agent: AgentId,
        sink: (AgentEvent) -> Unit,
    ) {
        val name = block.str("name").orEmpty()
        val input = block.obj("input") ?: JsonObject(emptyMap())
        val callId = block.str("id") ?: "$parentId:$position"
        val isAgentTool = name == "Agent" || name == "Task"
        branch.toolNames[callId] = name
        if (!isAgentTool) sink(AgentEvent.ToolUse(agent, name))
        val nativeAgents = if (isAgentTool) {
            listOf(NativeAgentState(callId, parentId, input.str("description"), "running"))
        } else {
            emptyList()
        }
        sink(
            AgentEvent.Activity(
                agent,
                AgentActivityItem(
                    id = callId,
                    kind = if (isAgentTool) ActivityKind.Agent else ActivityKind.Tool,
                    title = name,
                    status = ActivityStatus.Started,
                    input = input.toString(),
                    parentId = parentId,
                    nativeAgents = nativeAgents,
                ),
            ),
        )
    }

    private fun emitUserChildEvents(
        record: JsonObject,
        branch: Branch,
        parentId: String,
        agent: AgentId,
        sink: (AgentEvent) -> Unit,
    ) {
        val message = record.obj("message") ?: return
        val blocks = message.list("content").mapNotNull { it as? JsonObject }
        blocks.filter { it.str("type") == "tool_result" }.forEach { block ->
            val id = block.str("tool_use_id") ?: return@forEach
            val name = branch.toolNames.remove(id) ?: "Tool result"
            val isAgentTool = name == "Agent" || name == "Task"
            val failed = block.flag("is_error")
            val output = block["content"]?.toString()
            val nativeAgents = if (isAgentTool) {
                listOf(
                    NativeAgentState(
                        id = id,
                        parentId = parentId,
                        status = if (failed) "failed" else "completed",
                        output = output?.take(6000),
                    ),
                )
            } else {
                emptyList()
            }
            sink(
                AgentEvent.Activity(
                    agent,
                    AgentActivityItem(
                        id = id,
                        kind = if (isAgentTool) ActivityKind.Agent else ActivityKind.Tool,
                        title = name,
                        status = if (failed) ActivityStatus.Failed else ActivityStatus.Completed,
                        output = output,
                        parentId = parentId,
                        nativeAgents = nativeAgents,
                    ),
                ),
            )
        }
    }

    companion object {
        private const val SYNTHETIC_PREFIX = "sidechain:"

        fun extractExternalSteps(nested: WorkLog?): List<WorkStep> {
            if (nested == null) return emptyList()
            val onlyTurn = nested.turns.singleOrNull()
            val onlyStep = onlyTurn?.takeIf { it.prompt == null }?.steps?.singleOrNull() as? WorkStep.Subagent
            return if (onlyStep != null && onlyStep.id.startsWith(SYNTHETIC_PREFIX)) {
                onlyStep.steps
            } else {
                nested.turns.flatMap(WorkTurn::steps)
            }
        }

        fun mergeSubagentSteps(existing: List<WorkStep>, incoming: List<WorkStep>): List<WorkStep> {
            if (incoming.isEmpty()) return existing
            if (existing.isEmpty()) return incoming
            val byId = linkedMapOf<String, WorkStep>()
            existing.forEach { byId[it.id] = it }
            incoming.forEach { byId[it.id] = it }
            return byId.values.toList()
        }
    }
}
