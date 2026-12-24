package dev.shibasis.reaktor.conductor

import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.OPEN
import dev.shibasis.reaktor.work.graph.Playbook
import dev.shibasis.reaktor.work.graph.PlaybookAction
import dev.shibasis.reaktor.work.graph.PlaybookCycles
import dev.shibasis.reaktor.work.graph.PlaybookCheckpoint
import dev.shibasis.reaktor.work.graph.PlaybookNeed
import dev.shibasis.reaktor.work.graph.PlaybookReceipt
import dev.shibasis.reaktor.work.graph.PlaybookRun
import dev.shibasis.reaktor.work.graph.PlaybookStep
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import kotlinx.serialization.json.Json

private const val Operator = "workflow operator"
private const val Checks = "workflow checks"
private const val Repairs = "review-repair-cycles"
private val Settled = State.entries.toSet() - OPEN
private val Outcomes = setOf(State.DISCHARGED, State.CANCELLED)
private val Terminal = setOf(WorkflowStageStatus.Completed, WorkflowStageStatus.Failed, WorkflowStageStatus.Skipped)
private val RetryStages = setOf("repair", "recheck", "rereview")
private val DecisionSignals = setOf("pass", "repair")

internal fun WorkflowDefinition.template(): Playbook {
    validate()
    return Playbook(
        id,
        participants.associate { "agent:${it.id.value}" to ActorRole.AGENT } +
            mapOf(Operator to ActorRole.PERSON, Checks to ActorRole.SERVICE),
        stages.map { stage ->
            val needs = edges.filter { it.to == stage.id }.need()
            val action = when (stage.action) {
                WorkflowAction.Check -> PlaybookAction.Check(requireNotNull(stage.checkId))
                WorkflowAction.Gate -> PlaybookAction.Gate(stage.id)
                WorkflowAction.Agent -> if (stage.contract == WorkflowContract.Decision) PlaybookAction.Decision(stage.id)
                    else PlaybookAction.Agent(stage.id)
            }
            val debtor = if (stage.action == WorkflowAction.Agent) "agent:${requireNotNull(stage.agent).value}" else Checks
            PlaybookStep(stage.id, action, debtor, Operator, needs,
                if (action is PlaybookAction.Decision) DecisionSignals else emptySet(),
                cycle = Repairs.takeIf { stage.id == "repair" && WorkflowRunbooks.bounded(this) })
        },
        cycles = if (WorkflowRunbooks.bounded(this)) listOf(PlaybookCycles(Repairs, 1, Operator)) else emptyList(),
    )
}

private fun List<WorkflowEdge>.need(): PlaybookNeed? = takeIf { it.isNotEmpty() }?.let { inputs ->
    PlaybookNeed.All(inputs.map { PlaybookNeed.At(it.from, Settled) } + PlaybookNeed.AnyOf(inputs.map(WorkflowEdge::need)))
}

internal fun WorkflowDefinition.initialPlaybook(full: Playbook): Playbook =
    if (WorkflowRunbooks.bounded(this)) full.copy(steps = full.steps.filterNot { it.key in RetryStages || it.key == "accept" })
    else full

internal fun WorkflowDefinition.canResume(
    previous: PlaybookCheckpoint,
    full: Playbook,
    progress: WorkflowProgress,
): Boolean {
    val savedKeys = previous.template.steps.mapTo(hashSetOf(), PlaybookStep::key)
    val expected = if (previous.template == full) full else if (WorkflowRunbooks.bounded(this)) full.copy(
        steps = full.steps.filter { it.key in savedKeys }.map { step ->
            if (step.key == "accept") step.copy(needs = edges.filter { it.to == step.key && it.from in savedKeys }.need()) else step
        },
    ) else full
    if (previous.template != expected || savedKeys.isEmpty()) return false
    val restored = PlaybookRun.restore(previous)
    return previous.template.steps.all { step ->
        restored.state(step.key).state in OPEN || progress.stages[step.key]?.status in Terminal
    }
}

private fun WorkflowEdge.need(): PlaybookNeed = when (whenResult) {
    WorkflowCondition.Always -> PlaybookNeed.At(from, Outcomes)
    WorkflowCondition.Succeeded -> PlaybookNeed.At(from)
    WorkflowCondition.Failed -> PlaybookNeed.At(from, setOf(State.CANCELLED))
    WorkflowCondition.Pass -> PlaybookNeed.All(listOf(PlaybookNeed.At(from), PlaybookNeed.Signal(from, "pass")))
    WorkflowCondition.Repair -> PlaybookNeed.All(listOf(PlaybookNeed.At(from), PlaybookNeed.Signal(from, "repair")))
}

internal suspend fun executeWorkflow(
    definition: WorkflowDefinition,
    full: Playbook,
    run: PlaybookRun,
    restored: WorkflowProgress,
    clock: () -> Long,
    effects: PlaybookEffects,
    partition: String,
    save: (WorkflowProgress, String?) -> WorkflowProgress,
    agent: suspend (WorkflowStage, List<EventId>) -> ThreadEvent,
    check: suspend (WorkflowStage) -> WorkflowCheckResult,
) {
    var progress = restored
    fun put(id: String, result: WorkflowStageResult, reportedWork: String? = null) {
        progress = save(progress.copy(stages = progress.stages + (id to result)), reportedWork)
    }
    val stagesById = definition.stages.associateBy(WorkflowStage::id)
    fun bindNextFragment(): Boolean {
        if (!WorkflowRunbooks.bounded(definition) || run.template.steps.any { it.key == "accept" }) return false
        val present = run.template.steps.mapTo(hashSetOf(), PlaybookStep::key)
        val retry = full.steps.single { it.key == "repair" }
        if (retry.key !in present && run.satisfies(requireNotNull(retry.needs), clock())) {
            run.extend(full.steps.filter { it.key in RetryStages }, clock())
        } else {
            for (stage in definition.stages.filter { it.id in RetryStages && it.id !in present }) {
                if (stage.id !in progress.stages) put(stage.id, WorkflowStageResult(WorkflowStageStatus.Skipped))
            }
            val gate = full.steps.single { it.key == "accept" }
            run.extend(listOf(gate.copy(needs = definition.edges.filter { it.to == gate.key && it.from in present }.need())), clock())
        }
        return true
    }
    while (!run.finished() || bindNextFragment()) {
        val ready = run.ready().mapTo(hashSetOf(), PlaybookStep::key)
        val step = run.template.steps.firstOrNull { it.key in ready || run.skipUnavailable(it.key, clock()) }
            ?: error("Workflow ${definition.id} has no executable or releasable stage")
        val id = step.key
        val stage = stagesById.getValue(id)
        val prior = progress.stages[id]?.takeIf { it.status in Terminal }
        if (run.state(id).state == State.RELEASED) {
            if (prior?.status != WorkflowStageStatus.Skipped) put(id, WorkflowStageResult(WorkflowStageStatus.Skipped))
            continue
        }
        if (stage.action == WorkflowAction.Gate && id !in progress.approvedGates) {
            put(id, WorkflowStageResult(WorkflowStageStatus.Waiting, detail = stage.instruction))
            throw WorkflowPaused(id, stage.title)
        }
        val parents = definition.edges.filter { it.to == id && it.matches(progress.stages[it.from]) }
            .mapNotNull { progress.stages[it.from]?.eventId }
        val workId: String?
        val result: WorkflowStageResult
        if (prior != null) {
            require(prior.status != WorkflowStageStatus.Skipped)
            if (step.cycle != null) run.invocation(id, clock())
            workId = null
            result = prior
        } else {
            if (stage.action == WorkflowAction.Gate) {
                workId = null
                result = WorkflowStageResult(WorkflowStageStatus.Completed, detail = "Explicitly continued by the operator")
            } else {
                val effect = when (stage.action) {
                    WorkflowAction.Check -> Effect.LocalArtifactWrite
                    WorkflowAction.Agent -> if (definition.participants.single { it.id == stage.agent }.tools.allowWrites) Effect.SourceWrite else Effect.LocalEphemeral
                    WorkflowAction.Gate -> error("A gate has no executable action")
                }
                val invocation = run.invocation(id, clock())
                val execution = effects.run(partition, invocation, effect, WorkflowStageResult.serializer()) {
                    put(id, WorkflowStageResult(WorkflowStageStatus.Running))
                    stage.execute(parents, agent, check)
                }
                workId = execution.runId
                result = execution.value
            }
        }
        val receipt = PlaybookReceipt(
            workId ?: "workflow-$id",
            result.status == WorkflowStageStatus.Completed,
            Json.encodeToJsonElement(WorkflowStageResult.serializer(), result),
            setOfNotNull(result.verdict).intersect(step.signals),
        )
        run.report(id, receipt, clock())
        if (stage.action == WorkflowAction.Gate) run.decide(id, run.party(Operator), Stance.ADOPT, clock())
        put(id, result, workId)
    }
}

private suspend fun WorkflowStage.execute(
    parents: List<EventId>,
    agent: suspend (WorkflowStage, List<EventId>) -> ThreadEvent,
    check: suspend (WorkflowStage) -> WorkflowCheckResult,
): WorkflowStageResult = when (action) {
    WorkflowAction.Check -> check(this).let { WorkflowStageResult(if (it.ok) WorkflowStageStatus.Completed else WorkflowStageStatus.Failed,
        detail = it.text.take(12000), receiptId = it.receiptId) }
    WorkflowAction.Agent -> {
        val event = agent(this, parents)
        if (event.kind == EventKind.Failure) WorkflowStageResult(WorkflowStageStatus.Failed, event.id, detail = event.text.take(12000))
        else if (contract == WorkflowContract.Decision) runCatching { workflowDecision(event.text) }.fold(
            { (verdict, summary) -> WorkflowStageResult(if (verdict == "fail") WorkflowStageStatus.Failed else WorkflowStageStatus.Completed, event.id, verdict, summary) },
            { WorkflowStageResult(WorkflowStageStatus.Failed, event.id, detail = "Invalid Decision output: ${it.message}") })
        else WorkflowStageResult(WorkflowStageStatus.Completed, event.id)
    }
    WorkflowAction.Gate -> error("A gate has no executable action")
}
