package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.placement.ExecutionPlacement
import dev.shibasis.reaktor.conductor.placement.ExecutionTarget
import dev.shibasis.reaktor.conductor.placement.ProviderTargets
import dev.shibasis.reaktor.conductor.workspace.board.AgentRecovery
import kotlinx.serialization.Serializable

@Serializable
enum class AgentRunStatus { Running, Completed, Failed, Interrupted, Limited }

@Serializable
enum class AgentCollaboration { Single, Compare, Council }

@Serializable
enum class AgentTransport { Automatic, Interactive, Batch }

@Serializable enum class AgentIsolation { Shared, Worktree }

@Serializable
data class AgentServiceInfo(val processId: Long, val startedAt: Long, val background: Boolean,
    val supervisor: String? = null, val recovery: String = "Saved stages; uncertain effects require review")

@Serializable
data class AgentQueuedTurn(val id: String, val afterRunId: String, val submission: AgentSubmission,
    val state: String = "waiting", val runId: String? = null, val error: String? = null)

@Serializable
data class AgentPartner(val provider: RuntimeKind, val model: String? = null, val effort: NativeEffort? = null)

@Serializable
data class AgentParticipantRun(
    val provider: RuntimeKind,
    val status: AgentRunStatus = AgentRunStatus.Running,
    val output: String = "",
    val outputTruncated: Boolean = false,
    val lastTool: String? = null,
    val session: ProviderSession? = null,
    /**
     * Reasoning is kept out of [output] so a view can collapse it by default and so a transport
     * that exposes none is visibly different from one that produced none this turn.
     */
    val reasoning: String = "",
    val reasoningTruncated: Boolean = false,
    val reasoningFidelity: ReasoningFidelity? = null,
    val effort: EffortRecord = EffortRecord.none,
    /** Requests this participant is blocked on. Persisted, so a reconnect does not re-ask. */
    val pending: List<PendingRequest> = emptyList(),
    val activeTurn: String? = null,
    val usageLimit: AgentUsageLimit? = null,
)

@Serializable
data class AgentSubmission(
    val requestId: String,
    val provider: RuntimeKind,
    val prompt: String,
    val threadId: String? = null,
    val model: String? = null,
    val allowWrites: Boolean = false,
    val context: ContextPacket? = null,
    val collaboration: AgentCollaboration = AgentCollaboration.Single,
    val partner: AgentPartner? = null,
    /** Provider vocabulary, validated against the capability record before anything is dispatched. */
    val effort: NativeEffort? = null,
    val transport: AgentTransport = AgentTransport.Automatic,
    val workflow: WorkflowDefinition? = null,
    val isolation: AgentIsolation = AgentIsolation.Shared,
    val councilHybrid: Boolean = false,
    /**
     * How long one executor turn may run, in milliseconds.
     *
     * The default suits a question about a repository. It does not suit a change to one: a turn that
     * has to build the project spends most of its budget in the compiler, and when the budget ends
     * mid-build the harness is killed and returns nothing, which reads as an unexplained failure
     * rather than as "there was not enough time". Set it for tasks that build or test.
     */
    val timeoutMillis: Long? = null,
    /**
     * How many plan/execute passes the composite seat may take before it stops regardless.
     *
     * A cap belongs to the task, not to the code: "answer a question about this repo" is one or two
     * passes, "build a feature and prove it" is many. Null keeps [HybridHandoff]'s own default.
     */
    val maxCycles: Int? = null,
    /**
     * Commands the planner may ask Reaktor to run as acceptance checks, matched by prefix.
     *
     * Empty — the default — means none, and a planner that names one is told so. This is the
     * operator sanctioning a set of verifications, not the model gaining a shell.
     */
    val allowedChecks: List<String> = emptyList(),
    val parentRunId: String? = null,
    val resolvedSeat: ResolvedTaskSeat? = null,
    val task: AgentTaskTarget? = null,
    val scope: List<String> = emptyList(),
    val message: AgentMessageTarget? = null,
    val planItem: String? = null,
    val continues: ProviderSession? = null,
    val expectedTranscriptRevision: String? = null,
    val folder: String? = null,
    val title: String? = null,
    val target: ExecutionTarget = ExecutionTarget.Auto,
)

@Serializable
data class AgentTaskTarget(
    val graph: String,
    val task: String,
    val attempt: Int,
    val evidenceTask: String = task,
    val worktree: String? = null,
    val candidate: String? = null,
)

@Serializable
data class AgentBudgetProgress(
    val usage: Map<String, AgentUsage> = emptyMap(),
    val warning: String? = null,
    val exceeded: String? = null,
) {
    val tokens: Long? get() = usage.values.flatMap { listOfNotNull(it.inputTokens, it.outputTokens) }
        .filter { it >= 0 }.takeIf { it.isNotEmpty() }?.fold(0L) { total, next -> total + next.coerceAtMost(Long.MAX_VALUE - total) }
    val costUsd: Double? get() = usage.values.mapNotNull { it.costUsd?.takeIf { value -> value.isFinite() && value >= 0 } }
        .takeIf { it.isNotEmpty() }?.sum()

    fun observe(key: String, reported: AgentUsage, limits: AgentBudget?, participants: Map<String, AgentBudget>): AgentBudgetProgress {
        val next = copy(usage = usage + (key to reported))
        fun reason(budget: AgentBudget?, value: AgentBudgetProgress, threshold: Double): String? = when {
            budget?.maxTokens?.let { max -> value.tokens?.let { it.toDouble() / max >= threshold } } == true ->
                "${value.tokens} reported tokens of ${budget.maxTokens}"
            budget?.maxCostUsd?.let { max -> value.costUsd?.let { it / max >= threshold } } == true ->
                "USD ${value.costUsd} reported of ${budget.maxCostUsd}"
            else -> null
        }
        fun reached(threshold: Double) = reason(limits, next, threshold) ?: participants.entries.firstNotNullOfOrNull { (agent, budget) ->
            reason(budget, next.copy(usage = next.usage.filterKeys { it.startsWith("$agent/") }), threshold)?.let { "$agent: $it" }
        }
        return next.copy(warning = warning ?: reached(0.8), exceeded = exceeded ?: reached(1.0))
    }
}

internal class AgentBudgetReached(message: String) : RuntimeException(message)

@Serializable
data class AgentRunRecord(
    val id: String,
    val threadId: String,
    val provider: RuntimeKind,
    val requestFingerprint: String,
    val title: String,
    val model: String? = null,
    val allowWrites: Boolean = false,
    val status: AgentRunStatus = AgentRunStatus.Running,
    val revision: Long = 1,
    val startedAt: Long,
    val updatedAt: Long,
    val output: String = "",
    val outputTruncated: Boolean = false,
    val lastTool: String? = null,
    val session: ProviderSession? = null,
    val usage: AgentUsage? = null,
    val reportedUsage: AgentUsage? = null,
    val failure: String? = null,
    val collaboration: AgentCollaboration = AgentCollaboration.Single,
    val partner: AgentPartner? = null,
    val participants: Map<String, AgentParticipantRun> = emptyMap(),
    val turnUsage: UsageSummary? = null,
    val effort: EffortRecord = EffortRecord.none,
    val serviceTier: String? = null,
    val transport: AgentTransport = AgentTransport.Batch,
    val reasoning: String = "",
    val reasoningTruncated: Boolean = false,
    val reasoningFidelity: ReasoningFidelity? = null,
    val pending: List<PendingRequest> = emptyList(),
    val context: ContextPacket? = null,
    val candidateId: String? = null,
    /** Summary attention state, retained when request bodies are omitted from task listings. */
    val pendingCount: Int = 0,
    val attempt: Int = 1,
    val recovery: AgentRecovery = AgentRecovery.None,
    val recoveryReason: String? = null,
    val workflow: WorkflowDefinition? = null,
    val workflowProgress: WorkflowProgress? = null,
    val forkedFrom: String? = null,
    val parentRunId: String? = null,
    val isolation: AgentIsolation = AgentIsolation.Shared,
    val workingDirectory: String? = null,
    val councilHybrid: Boolean = false,
    val pendingHandoff: String? = null,
    val usageLimit: AgentUsageLimit? = null,
    val budget: AgentBudgetProgress = AgentBudgetProgress(),
    val profile: String? = null,
    val profileRevision: Long? = null,
    val planItem: String? = null,
    val task: AgentTaskTarget? = null,
    val target: ExecutionTarget = ExecutionTarget.Auto,
    val placement: ExecutionPlacement? = null,
    val stopReason: String? = null,
    val commitOutcome: String? = null,
) {
    val waitingForUser: Boolean
        get() = status == AgentRunStatus.Running && placement?.attended == true && session == null &&
            participants.values.none { it.session != null || it.activeTurn != null }
}

@Serializable
data class AgentRunControl(
    val runId: String,
    val revision: Long,
    val status: AgentRunStatus,
    val canStop: Boolean,
    val canRestart: Boolean,
    val stopReason: String? = null,
    val restartReason: String? = null,
)

@Serializable
data class AgentTranscript(val threadId: String, val events: List<ThreadEvent>, val partial: Boolean, val nextBefore: Int? = null)

@Serializable
data class AgentTasksPage(val revision: Long, val runs: List<AgentRunRecord>, val nextOffset: Int? = null)

fun AgentRunRecord.taskStatus() = when {
    pendingHandoff != null -> "Waiting for ChatGPT"
    budget.exceeded != null -> "Budget reached · review retained work"
    recovery == AgentRecovery.NeedsReview -> "Recovery needs review"
    recovery == AgentRecovery.Pending -> "Recovery pending"
    recovery == AgentRecovery.Resuming -> "Resuming · attempt $attempt"
    pendingCount > 0 || pending.isNotEmpty() || participants.values.any { it.pending.isNotEmpty() } -> "Waiting for you"
    waitingForUser -> "Waiting for you · send it in the ${placement?.runtime}"
    status == AgentRunStatus.Running && budget.warning != null -> "Usage budget warning"
    status == AgentRunStatus.Running -> lastTool ?: "Working"
    status == AgentRunStatus.Interrupted -> "Stopped"
    else -> status.name
}

@Serializable
enum class HistoricalRunClassification {
    Active,
    Settled,
    ParticipantCompletedLeaseLost,
    ParticipantFailedLeaseLost,
    OversizedOutputRetained,
    OversizedOutputDropped,
    UnreportedInFlight,
}

@Serializable
data class HistoricalRunInventoryItem(
    val runId: String,
    val revision: Long,
    val attempt: Int,
    val status: AgentRunStatus,
    val recovery: AgentRecovery,
    val allowWrites: Boolean,
    val classification: HistoricalRunClassification,
    val participantStatuses: Map<String, AgentRunStatus>,
    val hasSavedOutput: Boolean,
    val candidateId: String? = null,
    val workIds: List<String> = emptyList(),
    val uncertainEffects: Boolean = false,
    val summary: String,
)

@Serializable
data class HistoricalReconcileOutcome(
    val runId: String,
    val classification: HistoricalRunClassification,
    val changed: Boolean,
    val record: AgentRunRecord,
)

@Serializable
data class AgentWorkspaceInfo(
    val workspaceRoot: String,
    val providers: List<RuntimeKind>,
    val maxActiveRuns: Int,
    val sessionMode: String = "CLI batch turns with persisted provider continuation",
    val collaborations: List<AgentCollaboration> = listOf(AgentCollaboration.Single),
    /**
     * What each installed harness advertises here. A client must offer only what this reports:
     * a control with no capability behind it is how a schema entry becomes a broken button.
     */
    val capabilities: List<ProviderCapability> = emptyList(),
    val transports: List<AgentTransport> = listOf(AgentTransport.Automatic),
    val service: AgentServiceInfo? = null,
    val targets: List<ProviderTargets> = emptyList(),
) {
    fun capability(provider: RuntimeKind): ProviderCapability? = capabilities.firstOrNull { it.runtime == provider }

    fun targets(provider: RuntimeKind): ProviderTargets? = targets.firstOrNull { it.runtime == provider }
}

/** Drops one answered request from the run and whichever participant was waiting on it. */
fun AgentRunRecord.withRequestResolved(agent: String, requestId: String): AgentRunRecord = copy(
    pending = pending.filterNot { it.id == requestId },
    participants = participants.mapValues { (id, participant) ->
        if (id == agent) participant.copy(pending = participant.pending.filterNot { it.id == requestId }) else participant
    },
)

/**
 * What a reconnecting client needs to resume without re-asking anything.
 *
 * [live] and [answerable] are separate facts. A run can still be executing while holding no session
 * a client could answer through — that is exactly the batch transport — so a client that conflates
 * them would offer controls that cannot work.
 */
@Serializable
data class AgentAttachment(
    val run: AgentRunRecord,
    val live: Boolean,
    val answerable: List<String> = emptyList(),
    val pending: List<PendingRequest> = emptyList(),
    val activeTurns: Map<String, String> = emptyMap(),
    val nativeAgents: Map<String, List<NativeAgentState>> = emptyMap(),
)
