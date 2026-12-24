package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.AgentBudget
import dev.shibasis.reaktor.conductor.AgentKind
import dev.shibasis.reaktor.conductor.AgentUsageLimit
import dev.shibasis.reaktor.conductor.WorkflowContract
import dev.shibasis.reaktor.conductor.workspace.board.AgentBenchBinding
import dev.shibasis.reaktor.conductor.workspace.board.AgentRecovery
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskAlternatives
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskChoiceRank
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskWorkSummary
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskGraphStatus")
enum class TaskGraphStatus { Draft, Proposed, Running, Paused, Finished, Failed, Cancelled }

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskKind")
enum class TaskKind { Agent, Check, Gate, Merge, Note }

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskCondition")
enum class TaskCondition { Always, Succeeded, Failed, Pass, Repair, Accepted }

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskState")
enum class TaskState { Pending, Running, Waiting, Limited, Succeeded, Failed, Skipped, Cancelled }

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskAccess")
enum class TaskAccess { Read, Write }

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskRecoveryAction")
enum class TaskRecoveryAction { Retry, KeepWork, Abandon }

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskSeat")
data class TaskSeat(
    val agent: AgentKind? = null,
    val model: String? = null,
    val effort: String? = null,
    val access: TaskAccess? = null,
    val lead: Boolean = false,
    val profile: String? = null,
    val lenses: List<String> = emptyList(),
    val budget: AgentBudget? = null,
    val escalate: List<TaskSeat> = emptyList(),
) {
    fun escalated(access: TaskAccess?): TaskSeat? = escalate.firstOrNull()?.let { rung ->
        rung.copy(access = access ?: rung.access, escalate = escalate.drop(1))
    }
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskDependency")
data class TaskDependency(val task: String, val condition: TaskCondition = TaskCondition.Succeeded, val required: Boolean = true)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskLayout")
data class TaskLayout(val x: Double, val y: Double)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskCheckResult")
data class TaskCheckResult(val check: String, val ok: Boolean, val receipt: String? = null, val text: String = "")

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskOutcome")
data class TaskOutcome(
    val summary: String = "",
    val verdict: String? = null,
    val files: List<String> = emptyList(),
    val checks: List<TaskCheckResult> = emptyList(),
    val questions: List<String> = emptyList(),
    val log: String? = null,
    val tokens: Long? = null,
    val at: Long = 0,
    val attempt: Int? = null,
    val candidateId: String? = null,
    val usageLimit: AgentUsageLimit? = null,
    val inputCandidates: Map<String, String> = emptyMap(),
    val selectedTask: String? = null,
    val unverified: List<String> = emptyList(),
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskPlan")
data class TaskPlan(
    val id: String,
    val dependsOn: List<TaskDependency> = emptyList(),
    val seat: TaskSeat? = null,
    val kind: TaskKind = TaskKind.Agent,
    val contract: WorkflowContract = WorkflowContract.Text,
    val check: String? = null,
    val state: TaskState = TaskState.Pending,
    val attempt: Int = 0,
    val outcome: TaskOutcome? = null,
    val layout: TaskLayout? = null,
    val run: String? = null,
    val repairOf: String? = null,
    val readySince: Long? = null,
    val changedAt: Long = 0,
    val note: String? = null,
    val held: Boolean = false,
    val workAttempts: Map<String, Int> = emptyMap(),
    val resolvedSeat: ResolvedTaskSeat? = null,
    val runId: String? = null,
    val worktreeId: String? = null,
    val recovery: AgentRecovery = AgentRecovery.None,
    val resumeAtReset: Long? = null,
    val choices: Map<String, String> = emptyMap(),
    val excludedContext: List<String> = emptyList(),
) {
    fun attemptOf(refs: Set<String>): Int? = refs.mapNotNull(workAttempts::get).maxOrNull()
        ?: attempt.takeIf { run != null && run in refs }
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskEnvelope")
data class TaskEnvelope(
    val agents: List<AgentKind> = emptyList(),
    val models: List<String> = emptyList(),
    val efforts: List<String> = emptyList(),
    val maxTasks: Int = 24,
    val perAgent: Int = Int.MAX_VALUE,
    val writes: List<String> = emptyList(),
    val tokens: Long? = null,
    val repairRounds: Int = 1,
    val chooseTop: Boolean = false,
) {
    companion object {
        val PersonOnly = listOf("landing in the main checkout", "pushing", "opening or merging a pull request", "deploying", "writing to production")
    }
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskGraphChange")
data class TaskGraphChange(
    val revision: Long,
    val at: Long,
    val by: BoardActor,
    val reason: String,
    val summary: List<String>,
    val undo: List<TaskGraphOp> = emptyList(),
    val before: List<BoardTask> = emptyList(),
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskGraph")
data class TaskGraph(
    val id: String,
    val title: String,
    val goal: String = "",
    val status: TaskGraphStatus = TaskGraphStatus.Proposed,
    val lead: String? = null,
    val envelope: TaskEnvelope = TaskEnvelope(),
    val approvedRevision: Long? = null,
    val revision: Long = 1,
    val createdBy: BoardActor,
    val createdAt: Long,
    val updatedAt: Long,
    val tokensUsed: Long = 0,
    val reason: String? = null,
    val changes: List<TaskGraphChange> = emptyList(),
    val baseCommits: Map<String, String> = emptyMap(),
    val benchmark: AgentBenchBinding? = null,
) {
    val number: Int get() = id.removePrefix("G").toIntOrNull() ?: 0
    val changedSinceApproval: Int get() = approvedRevision?.let { approved -> changes.count { it.revision > approved } } ?: 0
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskGraphOp")
sealed interface TaskGraphOp {
    @Serializable
    @SerialName("add")
    data class Add(
        val title: String,
        val key: String? = null,
        val intent: String = "",
        val acceptance: List<String> = emptyList(),
        val scope: List<String> = emptyList(),
        val kind: TaskKind = TaskKind.Agent,
        val seat: TaskSeat? = null,
        val contract: WorkflowContract = WorkflowContract.Text,
        val check: String? = null,
        val dependsOn: List<TaskDependency> = emptyList(),
        val layout: TaskLayout? = null,
        val parent: String? = null,
        val alternatives: TaskAlternatives? = null,
    ) : TaskGraphOp

    @Serializable
    @SerialName("update")
    data class Update(
        val task: String,
        val title: String? = null,
        val intent: String? = null,
        val acceptance: List<String>? = null,
        val scope: List<String>? = null,
        val kind: TaskKind? = null,
        val contract: WorkflowContract? = null,
        val check: String? = null,
        val layout: TaskLayout? = null,
        val excludedContext: List<String>? = null,
    ) : TaskGraphOp

    @Serializable
    @SerialName("split")
    data class Split(val task: String, val into: List<Add>) : TaskGraphOp

    @Serializable
    @SerialName("remove")
    data class Remove(val task: String) : TaskGraphOp

    @Serializable
    @SerialName("connect")
    data class Connect(val from: String, val to: String, val condition: TaskCondition = TaskCondition.Succeeded, val required: Boolean = true) : TaskGraphOp

    @Serializable
    @SerialName("disconnect")
    data class Disconnect(val from: String, val to: String) : TaskGraphOp

    @Serializable
    @SerialName("seat")
    data class Seat(val task: String, val seat: TaskSeat) : TaskGraphOp

    @Serializable
    @SerialName("note")
    data class Note(val text: String, val layout: TaskLayout? = null) : TaskGraphOp

    @Serializable
    @SerialName("retry")
    data class Retry(val task: String) : TaskGraphOp

    @Serializable
    @SerialName("envelope")
    data class Envelope(val envelope: TaskEnvelope) : TaskGraphOp

    @Serializable
    @SerialName("restore")
    data class Restore(val task: String, val dependsOn: List<TaskDependency>, val seat: TaskSeat?, val state: TaskState) : TaskGraphOp
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskEditResolution")
enum class TaskEditResolution { Supersede, Rerun }

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskGraphPatch")
data class TaskGraphPatch(val ops: List<TaskGraphOp>, val reason: String, val expectedRevision: Long? = null,
    val resolution: TaskEditResolution? = null)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskGraphDraft")
data class TaskGraphDraft(
    val title: String,
    val goal: String = "",
    val tasks: List<TaskGraphOp.Add>,
    val envelope: TaskEnvelope = TaskEnvelope(),
    val lead: String? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskReport")
enum class TaskReport { Running, NeedsInput, Review, Blocked, Failed, Succeeded }

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskGraphView")
data class TaskGraphView(
    val graph: TaskGraph,
    val tasks: List<BoardTask>,
    val ready: List<String> = emptyList(),
    val blocked: Map<String, List<String>> = emptyMap(),
    val messages: List<AgentMessage> = emptyList(),
    val handoffs: Map<String, TaskHandoff> = emptyMap(),
    val decisions: List<TaskDecision> = emptyList(),
    val warnings: List<TaskGraphWarning> = emptyList(),
    val summaries: Map<String, TaskWorkSummary> = emptyMap(),
    val choices: Map<String, List<TaskChoiceRank>> = emptyMap(),
    val messageEvents: List<AgentMessageEvent> = emptyList(),
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskGraphWarningCode")
enum class TaskGraphWarningCode { WriterWithoutVerification, TerminalWithoutCheck, OverlappingWriters, BroadScope, UnclearAcceptance }

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskGraphWarning")
data class TaskGraphWarning(
    val code: TaskGraphWarningCode,
    val tasks: List<String>,
    val message: String,
    val modules: List<String> = emptyList(),
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskGraphCheck")
data class TaskGraphCheck(
    val outside: List<String> = emptyList(),
    val warnings: List<TaskGraphWarning> = emptyList(),
    val affected: List<String> = emptyList(),
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.TaskGraphSummary")
data class TaskGraphSummary(
    val id: String,
    val title: String,
    val status: TaskGraphStatus,
    val revision: Long,
    val tasks: Int,
    val finished: Int,
    val running: Int,
    val waiting: Int,
    val failed: Int,
    val agents: List<AgentKind>,
    val tokensUsed: Long,
    val tokens: Long?,
    val lead: String?,
    val changedSinceApproval: Int,
    val updatedAt: Long,
    val reason: String? = null,
    val proposedBy: String? = null,
)
