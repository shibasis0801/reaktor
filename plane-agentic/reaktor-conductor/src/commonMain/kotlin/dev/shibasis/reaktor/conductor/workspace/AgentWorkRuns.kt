@file:OptIn(InternalWorkGraphApi::class)

package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.AgentBudget
import dev.shibasis.reaktor.conductor.AgentKind
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.workspace.board.AgentRecovery
import dev.shibasis.reaktor.conductor.workspace.board.InternalWorkGraphApi
import dev.shibasis.reaktor.conductor.workspace.plan.PlanIdentity
import dev.shibasis.reaktor.conductor.workspace.team.AgentLabel
import kotlinx.serialization.Serializable

val RuntimeKind.kind: AgentKind get() = AgentKind(name)

val AgentKind.runtime: RuntimeKind get() = RuntimeKind.entries.firstOrNull { it.name == name }
    ?: throw IllegalArgumentException("Unknown agent $name: choose one of ${RuntimeKind.entries.joinToString()}")

fun TaskSeat(agent: RuntimeKind, model: String? = null, effort: String? = null, access: TaskAccess? = null, lead: Boolean = false,
    profile: String? = null, lenses: List<String> = emptyList(), budget: AgentBudget? = null, escalate: List<TaskSeat> = emptyList()): TaskSeat =
    TaskSeat(agent.kind, model, effort, access, lead, profile, lenses, budget, escalate)

@Serializable
data class PlanAttached(val plan: WorkPlan, val seat: PlanSeat, val run: AgentRunRecord)

fun AgentRunRecord.boardWork(ref: String): BoardWork = when {
    budget.exceeded != null || (status == AgentRunStatus.Running && budget.warning != null) ||
        pendingHandoff != null || recovery == AgentRecovery.NeedsReview || pendingCount > 0 || pending.isNotEmpty() ||
        participants.values.any { it.pending.isNotEmpty() } -> BoardWork(ref, BoardWorkState.Asking, updatedAt)
    status == AgentRunStatus.Running || recovery == AgentRecovery.Pending || recovery == AgentRecovery.Resuming ->
        BoardWork(ref, BoardWorkState.Executing, startedAt)
    else -> BoardWork(ref, BoardWorkState.Stopped, updatedAt)
}

fun BoardRefs.session(runtime: RuntimeKind, id: String): String = when (runtime) {
    RuntimeKind.Codex -> Codex
    RuntimeKind.Gemini -> Antigravity
    else -> Claude
} + id

fun PlanIdentity.actor(actor: BoardActor, run: AgentRunRecord? = null, request: AgentSubmission? = null, profile: AgentProfile? = null): BoardActor {
    if (actor.kind != BoardActorKind.Agent) return actor.copy(agent = null)
    val ref = actor.session ?: return actor.copy(agent = null)
    if (run != null) {
        val participant = run.participants.values.firstOrNull { participant ->
            participant.session?.let { BoardRefs.session(it.runtime, it.sessionId) } == ref
        }
        val provider = participant?.provider ?: run.provider
        val vendor = vendor(provider)
        val seated = request?.resolvedSeat
        val name = AgentLabel.of(provider, seated?.seat?.effort ?: run.effort.resolved?.value, seated?.name, run.model.takeIf { provider == run.provider })
        return actor.copy(name = name, agent = "agent:$vendor:${run.threadId}",
            profile = request?.resolvedSeat?.seat?.profile, profileRevision = request?.resolvedSeat?.profileRevision)
    }
    if (nativeVendor(ref) == null) return actor.copy(agent = null)
    val named = if (profile != null && actor.profile == null) actor.copy(name = AgentLabel.of(profile), profile = profile.id, profileRevision = profile.revision) else actor
    return named.copy(agent = native(ref))
}

fun PlanIdentity.bare(actor: BoardActor): BoardActor {
    val session = actor.session ?: return actor
    val runtime = AgentLabel.runtime(session) ?: return actor
    val native = native(session) ?: return actor
    if (actor.kind != BoardActorKind.Agent || actor.agent != null && actor.agent != native) return actor
    return BoardActor(actor.kind, AgentLabel.of(runtime, null, null), session)
}

private fun vendor(runtime: RuntimeKind): String = when (runtime) {
    RuntimeKind.ClaudeCode -> "claude"
    RuntimeKind.Codex -> "codex"
    RuntimeKind.Gemini -> "agy"
    else -> runtime.name.lowercase()
}
