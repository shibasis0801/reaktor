package dev.shibasis.reaktor.conductor.local

import dev.shibasis.reaktor.conductor.ActivityKind
import dev.shibasis.reaktor.conductor.ActivityStatus
import dev.shibasis.reaktor.conductor.AgentActivityItem
import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.AgentOutcome
import dev.shibasis.reaktor.conductor.AgentRequest
import dev.shibasis.reaktor.conductor.AgentRuntime
import dev.shibasis.reaktor.conductor.AgentUsage
import dev.shibasis.reaktor.conductor.ReasoningFidelity
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.local.catalog.CatalogSnapshot
import dev.shibasis.reaktor.conductor.local.catalog.DbCatalogStore
import dev.shibasis.reaktor.conductor.local.catalog.EndpointProbe
import dev.shibasis.reaktor.conductor.local.catalog.ModelResolution
import dev.shibasis.reaktor.conductor.local.catalog.RuntimeModelCatalog
import dev.shibasis.reaktor.conductor.local.stream.OpenAiStreamClient
import dev.shibasis.reaktor.conductor.local.stream.StreamLifecycle
import dev.shibasis.reaktor.conductor.local.stream.StreamPhase
import dev.shibasis.reaktor.conductor.local.stream.StreamToolCall
import dev.shibasis.reaktor.conductor.local.stream.StreamUsage
import dev.shibasis.reaktor.conductor.local.stream.ToolCallAssembler
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.db.ObjectDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

/**
 * Streaming [AgentRuntime] for [RuntimeKind.Local] against OpenAI-compatible Ollama, llama.cpp,
 * and MLX servers.
 *
 * Resolves models dynamically through [RuntimeModelCatalog] (backed by `reaktor-db` with fallback
 * defaults) and executes multi-step SSE streaming tool-calling turns governed by [StreamLifecycle].
 */
class StreamingModelRuntime(
    private val endpointProvider: () -> EndpointConfig = { EndpointConfig.fromEnvironment(System.getenv()) },
    private val catalog: RuntimeModelCatalog? = null,
    private val streamClient: OpenAiStreamClient = OpenAiStreamClient(),
    private val toolFactory: (File) -> WorkspaceToolExecutor = ::WorkspaceReadTools,
    private val clock: () -> Long = System::currentTimeMillis,
) : AgentRuntime {
    override val kind: RuntimeKind = RuntimeKind.Local

    override fun run(request: AgentRequest): Flow<AgentEvent> = flow {
        val agentId = request.agent.id
        emit(AgentEvent.Started(agentId, null))
        val endpoint = endpointProvider()
        val target = resolveTarget(endpoint, request.agent.model).getOrElse { failure ->
            emit(AgentEvent.Finished(agentId, failedOutcome(agentId, failure.message ?: "Local model unavailable")))
            return@flow
        }
        val root = File(request.workingDirectory)
        val tools = toolFactory(root)
        val session = TurnSession(
            request = request,
            endpoint = endpoint,
            target = target,
            tools = tools,
            messages = mutableListOf(
                StreamingMessages.roleMessage("system", StreamingMessages.systemInstructions(request.agent, root.name)),
                StreamingMessages.roleMessage("user", request.prompt),
            ),
            startedAt = clock(),
        )
        executeTurnLoop(session)
    }

    private suspend fun FlowCollector<AgentEvent>.executeTurnLoop(session: TurnSession) {
        val agentId = session.request.agent.id
        repeat(MAX_STEPS) { step ->
            val guardFailure = checkPreStepGuards(session)
            if (guardFailure != null) {
                session.phase = StreamLifecycle.step(session.phase, StreamLifecycle.fail)
                emit(AgentEvent.Finished(agentId, session.outcome("", guardFailure)))
                return
            }
            emit(AgentEvent.TurnStarted(agentId, "turn-${step + 1}"))
            val turnResult = runCatchingCancellable { streamOneTurn(session) }.getOrElse { failure ->
                session.phase = StreamLifecycle.step(session.phase, StreamLifecycle.fail)
                val reason = "${session.routeLabel} refused ${session.target.modelId}: ${failure.message}"
                emit(AgentEvent.Finished(agentId, session.outcome("", reason)))
                return
            }
            val finished = handleTurnCompletion(session, turnResult)
            if (finished) return
        }
        session.phase = StreamLifecycle.step(session.phase, StreamLifecycle.fail)
        emit(AgentEvent.Finished(agentId, session.outcome("", "Stopped after $MAX_STEPS tool steps without an answer")))
    }

    private suspend fun FlowCollector<AgentEvent>.streamOneTurn(session: TurnSession): StreamTurnResult {
        val agentId = session.request.agent.id
        val remainingMillis = (session.request.agent.budget.timeoutMillis - (clock() - session.startedAt))
            .coerceAtLeast(MIN_STEP_TIMEOUT_MILLIS)
        val body = StreamingMessages.chatBody(
            model = session.target.modelId,
            messages = session.messages,
            tools = session.tools.openAiToolsJson(),
            agent = session.request.agent,
            stream = true,
        )
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val assembler = ToolCallAssembler()
        var finishReason: String? = null
        var stepUsage: StreamUsage? = null
        val gate = EndpointGates.computeIfAbsent(session.endpoint.baseUrl) { Mutex() }
        gate.withLock {
            session.phase = StreamLifecycle.step(session.phase, StreamLifecycle.connected)
            streamClient.streamChatCompletion(session.endpoint, body, remainingMillis).collect { chunk ->
                chunk.reasoningDelta?.let { delta ->
                    reasoning.append(delta)
                    val fidelity = chunk.reasoningFidelity ?: ReasoningFidelity.Thinking
                    emit(AgentEvent.Reasoning(agentId, delta, fidelity))
                }
                chunk.textDelta?.let { delta ->
                    text.append(delta)
                    emit(AgentEvent.Delta(agentId, delta))
                }
                if (chunk.toolCallDeltas.isNotEmpty()) assembler.accept(chunk.toolCallDeltas)
                chunk.finishReason?.let { finishReason = it }
                chunk.usage?.let { stepUsage = it }
            }
        }
        stepUsage?.let { usage -> recordUsage(session, usage) }
        return StreamTurnResult(
            text = text.toString(),
            reasoning = reasoning.toString().takeIf(String::isNotBlank),
            calls = if (assembler.hasCalls()) assembler.buildCalls() else emptyList(),
            finishReason = finishReason,
        )
    }

    private suspend fun FlowCollector<AgentEvent>.handleTurnCompletion(
        session: TurnSession,
        result: StreamTurnResult,
    ): Boolean {
        val agentId = session.request.agent.id
        if (result.calls.isNotEmpty()) {
            executeToolCalls(session, result)
            return false
        }
        if (session.usedTools && !session.nudged && StreamingMessages.isUnfinishedNarration(result.text)) {
            session.nudged = true
            session.messages += StreamingMessages.assistantReplyMessage(result.text, result.reasoning)
            session.messages += StreamingMessages.roleMessage("user", StreamingMessages.CONTINUATION_NUDGE)
            session.phase = StreamLifecycle.step(session.phase, StreamLifecycle.toolCallsReady)
            session.phase = StreamLifecycle.step(session.phase, StreamLifecycle.executeTools)
            session.phase = StreamLifecycle.step(session.phase, StreamLifecycle.toolsFinished)
            return false
        }
        val finalOutcome = if (result.text.isBlank()) {
            session.phase = StreamLifecycle.step(session.phase, StreamLifecycle.fail)
            val reason = "${session.target.modelId} stopped without an answer " +
                "(finish reason ${result.finishReason ?: "unknown"})"
            session.outcome("", reason)
        } else {
            session.phase = StreamLifecycle.step(session.phase, StreamLifecycle.finish)
            session.outcome(result.text)
        }
        emit(AgentEvent.Finished(agentId, finalOutcome))
        return true
    }

    private suspend fun FlowCollector<AgentEvent>.executeToolCalls(
        session: TurnSession,
        result: StreamTurnResult,
    ) {
        val agentId = session.request.agent.id
        session.usedTools = true
        session.phase = StreamLifecycle.step(session.phase, StreamLifecycle.toolCallsReady)
        session.phase = StreamLifecycle.step(session.phase, StreamLifecycle.executeTools)
        session.messages += StreamingMessages.assistantToolMessage(result.text, result.reasoning, result.calls)
        result.calls.forEach { call ->
            val toolResult = invokeOneTool(session.tools, agentId, call)
            session.messages += StreamingMessages.toolResultMessage(call.id, toolResult.output)
        }
        session.phase = StreamLifecycle.step(session.phase, StreamLifecycle.toolsFinished)
    }

    private suspend fun FlowCollector<AgentEvent>.invokeOneTool(
        tools: WorkspaceToolExecutor,
        agentId: AgentId,
        call: StreamToolCall,
    ): ToolExecutionResult {
        val detail = (call.arguments["path"] ?: call.arguments["query"])?.toString()?.trim('"')
        emit(AgentEvent.ToolUse(agentId, call.name, detail))
        emit(
            AgentEvent.Activity(
                agentId,
                AgentActivityItem(
                    id = call.id,
                    kind = ActivityKind.Tool,
                    title = call.name,
                    status = ActivityStatus.Started,
                    input = call.rawArguments.take(ACTIVITY_CHARS),
                ),
            ),
        )
        val result = if (call.parseError != null) {
            ToolExecutionResult(ok = false, output = "Invalid JSON tool arguments: ${call.parseError}")
        } else {
            tools.execute(ToolInvocation(call.id, call.name, call.arguments, call.rawArguments))
        }
        emit(
            AgentEvent.Activity(
                agentId,
                AgentActivityItem(
                    id = call.id,
                    kind = ActivityKind.Tool,
                    title = call.name,
                    status = if (result.ok) ActivityStatus.Completed else ActivityStatus.Failed,
                    output = result.output.take(ACTIVITY_CHARS),
                    detailTruncated = result.output.length > ACTIVITY_CHARS,
                ),
            ),
        )
        return result
    }

    private suspend fun FlowCollector<AgentEvent>.recordUsage(session: TurnSession, usage: StreamUsage) {
        session.reportedPromptTokens = usage.promptTokens
        session.inputTokens += usage.promptTokens
        session.outputTokens += usage.completionTokens
        session.cachedInputTokens += usage.cachedPromptTokens
        session.reasoningOutputTokens += usage.reasoningTokens
        emit(AgentEvent.Usage(session.request.agent.id, session.currentUsage(), session.request.executionId))
    }

    private fun checkPreStepGuards(session: TurnSession): String? {
        val budgetMillis = session.request.agent.budget.timeoutMillis
        if (clock() - session.startedAt > budgetMillis) {
            return "Stopped at the ${budgetMillis / 1_000L} s budget before an answer"
        }
        val window = session.target.contextWindow ?: return null
        val estimate = StreamingMessages.estimateTokens(session.reportedPromptTokens, session.messages)
        if (estimate > window * StreamingMessages.WINDOW_SHARE) {
            return "Stopped before the conversation outgrew ${session.target.modelId}'s $window-token context " +
                "(about $estimate tokens so far). Ask a narrower question, or raise the server's context length."
        }
        return null
    }

    private suspend fun resolveTarget(
        endpoint: EndpointConfig,
        requestedModel: String?,
    ): Result<ResolvedTarget> = runCatchingCancellable {
        if (catalog != null) {
            resolveFromCatalog(catalog, requestedModel)
        } else {
            resolveDirectProbe(endpoint, requestedModel)
        }
    }

    private suspend fun resolveFromCatalog(
        activeCatalog: RuntimeModelCatalog,
        requestedModel: String?,
    ): ResolvedTarget = when (val resolved = activeCatalog.resolveModel(RuntimeKind.Local, requestedModel)) {
        is ModelResolution.Resolved -> ResolvedTarget(
            modelId = resolved.model.id,
            contextWindow = resolved.model.contextWindow,
            snapshot = resolved.snapshot,
        )
        is ModelResolution.ExplicitOverride -> ResolvedTarget(
            modelId = resolved.modelId,
            contextWindow = null,
            snapshot = resolved.snapshot,
        )
        is ModelResolution.Unavailable -> error(resolved.reason)
    }

    private suspend fun resolveDirectProbe(
        endpoint: EndpointConfig,
        requestedModel: String?,
    ): ResolvedTarget {
        val snapshot = EndpointProbe(endpointProvider = { endpoint }, clock = clock).probeEndpoint(endpoint)
        val wanted = requestedModel?.trim()?.takeIf(String::isNotEmpty)
        val matched = wanted?.let(snapshot::findModel)
        val modelId = wanted ?: snapshot.resolvedDefaultModelId
            ?: error("The local model server at ${endpoint.baseUrl} serves no models. Load or pull a model into it.")
        val contextWindow = matched?.contextWindow ?: snapshot.findModel(modelId)?.contextWindow
        return ResolvedTarget(modelId, contextWindow, snapshot)
    }

    private fun failedOutcome(agentId: AgentId, reason: String): AgentOutcome =
        AgentOutcome(agent = agentId, text = "", ok = false, failure = reason)

    private data class ResolvedTarget(
        val modelId: String,
        val contextWindow: Int?,
        val snapshot: CatalogSnapshot,
    )

    private data class StreamTurnResult(
        val text: String,
        val reasoning: String?,
        val calls: List<StreamToolCall>,
        val finishReason: String?,
    )

    private inner class TurnSession(
        val request: AgentRequest,
        val endpoint: EndpointConfig,
        val target: ResolvedTarget,
        val tools: WorkspaceToolExecutor,
        val messages: MutableList<JsonObject>,
        val startedAt: Long,
    ) {
        var phase: StreamPhase = StreamPhase.Opening
        var inputTokens: Long = 0L
        var outputTokens: Long = 0L
        var cachedInputTokens: Long = 0L
        var reasoningOutputTokens: Long = 0L
        var reportedPromptTokens: Long = 0L
        var usedTools: Boolean = false
        var nudged: Boolean = false
        val routeLabel: String
            get() {
                val kindLabel = target.snapshot.endpointKind?.label ?: "Local"
                return "$kindLabel server ${endpoint.baseUrl}"
            }

        fun currentUsage(): AgentUsage = AgentUsage(
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            durationMillis = (clock() - startedAt).coerceAtLeast(0L),
            cachedInputTokens = cachedInputTokens.takeIf { it > 0L },
            reasoningOutputTokens = reasoningOutputTokens.takeIf { it > 0L },
        )

        fun outcome(text: String, failure: String? = null): AgentOutcome = AgentOutcome(
            agent = request.agent.id,
            text = text,
            ok = failure == null,
            failure = failure,
            usage = currentUsage(),
            attributes = buildMap {
                put("model", target.modelId)
                put("route", routeLabel)
                put("streaming", "true")
                put("catalogOrigin", target.snapshot.origin.name)
                target.snapshot.endpointKind?.let { put("endpointKind", it.name) }
            },
        )
    }

    companion object {
        private const val MAX_STEPS: Int = 32
        private const val ACTIVITY_CHARS: Int = 2_000
        private const val MIN_STEP_TIMEOUT_MILLIS: Long = 5_000L
        private val EndpointGates = ConcurrentHashMap<String, Mutex>()

        fun withDatabase(
            database: ObjectDatabase,
            endpointProvider: () -> EndpointConfig = { EndpointConfig.fromEnvironment(System.getenv()) },
            ttl: Duration = DbCatalogStore.DEFAULT_TTL,
            clock: () -> Long = System::currentTimeMillis,
        ): StreamingModelRuntime {
            val store = DbCatalogStore(database, ttl = ttl, now = clock)
            val probe = EndpointProbe(endpointProvider = endpointProvider, clock = clock)
            val catalog = RuntimeModelCatalog(
                store = store,
                probe = probe,
                ttlMillis = ttl.inWholeMilliseconds,
                clock = clock,
            )
            return StreamingModelRuntime(
                endpointProvider = endpointProvider,
                catalog = catalog,
                clock = clock,
            )
        }
    }
}
