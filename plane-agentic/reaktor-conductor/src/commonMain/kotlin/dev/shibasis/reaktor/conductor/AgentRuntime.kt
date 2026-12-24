package dev.shibasis.reaktor.conductor

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject

/** One turn's worth of work for one agent. The prompt is already compiled; see [ContextCompiler]. */
data class AgentRequest(
    val agent: AgentSpec,
    val prompt: String,
    val workingDirectory: String,
    val resume: ProviderSession? = null,
    val persistSession: Boolean = false,
    val executionId: String? = null,
    val subjectRefs: List<String> = emptyList(),
    val outputSchema: JsonObject? = null,
    val conversationTitle: String? = null,
    val managedContinuation: Boolean = false,
) {
    val environment: Map<String, String>
        get() = executionId?.substringBefore(':')?.takeIf(String::isNotBlank)?.let { mapOf(RunVariable to it) }.orEmpty()

    companion object {
        const val RunVariable = "REAKTOR_AGENT_RUN_ID"
        const val RunHeader = "Reaktor-Run"
    }
}

internal fun promptTitle(prompt: String): String = prompt.lineSequence()
    .map { it.filterNot(Char::isISOControl).trim() }
    .firstOrNull(String::isNotEmpty)?.take(200) ?: "Untitled session"

internal val AgentRequest.nativeTitle: String get() = conversationTitle?.takeIf(String::isNotBlank) ?: promptTitle(prompt)

/**
 * What a harness reports while it works. Deliberately small: agents exchange results, not their
 * internal monologue, so a downstream stage receives a proposal rather than a transcript.
 */
sealed interface AgentEvent {
    val agent: AgentId

    data class Started(override val agent: AgentId, val session: ProviderSession?) : AgentEvent

    data class TurnStarted(override val agent: AgentId, val turnId: String) : AgentEvent

    data class Delta(override val agent: AgentId, val text: String) : AgentEvent

    data class ToolUse(
        override val agent: AgentId,
        val tool: String,
        val detail: String? = null,
    ) : AgentEvent

    data class Activity(override val agent: AgentId, val item: AgentActivityItem) : AgentEvent

    /**
     * Reasoning the provider chose to surface, carrying the classification it gave it.
     *
     * [fidelity] is never widened: a summary stays a summary and thinking stays thinking, because
     * the two are different evidence and only the provider knows which it sent. A transport that
     * exposes neither emits nothing at all rather than an empty [ReasoningFidelity.Unavailable]
     * event — absence is the honest signal.
     */
    data class Reasoning(
        override val agent: AgentId,
        val text: String,
        val fidelity: ReasoningFidelity,
        val parentToolUse: String? = null,
    ) : AgentEvent

    /**
     * The provider stopped and is waiting for an answer.
     *
     * Emitted rather than resolved inside the adapter so policy, not the transport, decides — and
     * so a person can see the scope of what is being asked before anything acts on their behalf.
     */
    data class RequestPending(
        override val agent: AgentId,
        val request: PendingRequest,
    ) : AgentEvent

    /** A pending request stopped waiting, whether answered, withdrawn or abandoned. */
    data class RequestResolved(
        override val agent: AgentId,
        val requestId: String,
        val decision: AgentDecision?,
    ) : AgentEvent

    data class Usage(override val agent: AgentId, val usage: AgentUsage, val execution: String? = null) : AgentEvent

    data class Finished(override val agent: AgentId, val outcome: AgentOutcome) : AgentEvent
}

data class AgentOutcome(
    val agent: AgentId,
    val text: String,
    val ok: Boolean,
    val failure: String? = null,
    val session: ProviderSession? = null,
    val usage: AgentUsage? = null,
    /** What was asked for, what was sent and what the provider said it used. */
    val effort: EffortRecord = EffortRecord.none,
    /** The provider's own service tier for the turn, when it reports one. */
    val serviceTier: String? = null,
    val interrupted: Boolean = false,
    val attributes: Map<String, String> = emptyMap(),
    val usageLimit: AgentUsageLimit? = null,
)

/**
 * One harness. Claude Code and Codex are subprocess implementations; an in-process JVM agent or a
 * remote endpoint would implement the same interface without the conductor noticing.
 *
 * Implementations must tolerate concurrent calls for different agents, because blind rounds run
 * every participant at once.
 */
interface AgentRuntime {
    val kind: RuntimeKind

    fun run(request: AgentRequest): Flow<AgentEvent>
}

/** Drains a run to its outcome, forwarding intermediate events to [onEvent]. */
suspend fun AgentRuntime.await(
    request: AgentRequest,
    onEvent: suspend (AgentEvent) -> Unit = {},
): AgentOutcome {
    var outcome: AgentOutcome? = null
    run(request).collect { event ->
        onEvent(event)
        if (event is AgentEvent.Finished) outcome = event.outcome
    }
    return outcome ?: AgentOutcome(
        agent = request.agent.id,
        text = "",
        ok = false,
        failure = "Runtime ${kind.name} produced no outcome",
    )
}

/**
 * A runtime with no subprocess and no network, so protocols can be tested and dry-run offline.
 * [reply] receives the fully compiled prompt, which makes it a useful probe for what an agent was
 * actually shown.
 */
class EchoRuntime(
    override val kind: RuntimeKind = RuntimeKind.Echo,
    private val reply: (AgentRequest) -> String = { "[${it.agent.name}] ${it.prompt.length} chars" },
) : AgentRuntime {
    override fun run(request: AgentRequest): Flow<AgentEvent> = flow {
        emit(AgentEvent.Started(request.agent.id, null))
        val text = reply(request)
        emit(AgentEvent.Delta(request.agent.id, text))
        emit(
            AgentEvent.Finished(
                request.agent.id,
                AgentOutcome(agent = request.agent.id, text = text, ok = true),
            ),
        )
    }
}
