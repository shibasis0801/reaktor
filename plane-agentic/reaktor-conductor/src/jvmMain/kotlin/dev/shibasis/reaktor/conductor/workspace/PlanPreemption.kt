@file:OptIn(InternalWorkGraphApi::class)

package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.message.MessageKind
import dev.shibasis.reaktor.conductor.message.MessageRecipient
import dev.shibasis.reaktor.conductor.message.SendMessage
import dev.shibasis.reaktor.conductor.workspace.board.InternalWorkGraphApi
import dev.shibasis.reaktor.conductor.workspace.board.WorkspacePlans
import dev.shibasis.reaktor.conductor.workspace.plan.PlanNext
import dev.shibasis.reaktor.conductor.workspace.plan.PlanSchedule
import dev.shibasis.reaktor.conductor.workspace.taskgraph.PlanProfile
import kotlinx.coroutines.runBlocking

private data class EffectivePreemptionMandate(
    val actor: BoardActor,
    val profile: AgentProfile?,
    val allowWrites: Boolean,
)

private class ReadOnlyPlanProfile(
    override val planKinds: Set<PlanKind>,
    override val planRefs: List<String>,
) : PlanProfile

internal fun AgentWorkspace.preemptPlans(): Unit {
    val resolvedByActor = HashMap<BoardActor, EffectivePreemptionMandate>()
    fun resolve(actor: BoardActor): EffectivePreemptionMandate = resolvedByActor.getOrPut(actor) {
        effectivePreemptionActor(actor)
    }
    plans.preemptPlans(
        nextFor = { actor ->
            val mandate = resolve(actor)
            val primary = nextPlan(null, mandate.actor)
            if (!mandate.allowWrites && primary.candidate != null && PlanPreemption.isWriteWork(primary.candidate!!.item)) {
                plans.next(null, mandate.actor) { id ->
                    val base = mandate.profile?.takeIf { it.id == id } ?: profiles.read(id)
                    val allowedKinds = (base.planKinds.ifEmpty { setOf(PlanKind.Check) } - PlanKind.Task)
                    ReadOnlyPlanProfile(
                        planKinds = allowedKinds.ifEmpty { setOf(PlanKind.Check) },
                        planRefs = base.planRefs,
                    )
                }
            } else {
                primary
            }
        },
        allowWritesFor = { actor -> resolve(actor).allowWrites },
    ) { actor, choice ->
        val requestId = "preempt:${digest(choice.key)}"
        val messageId = digest("system:scheduler\u0000$requestId")
        runBlocking {
            if (messages.runtime.store.get(messageId) != null) return@runBlocking
            try {
                messages.api.send(
                    SendMessage(
                        requestId,
                        "system:scheduler",
                        MessageRecipient.Agent(actor.agent!!),
                        MessageKind.Preempt,
                        choice.text,
                        item = choice.item,
                    ),
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Skip colliding or transiently failing preemption delivery without aborting other held items.
            }
        }
    }
}

private fun AgentWorkspace.effectivePreemptionActor(actor: BoardActor): EffectivePreemptionMandate {
    val resolved = runCatching { identity(actor.copy(profile = null, profileRevision = null)) }.getOrNull()
    if (resolved != null) {
        val profile = resolved.profile
        val isUnboundNative = profile.builtIn && profile.id.startsWith("native-")
        val effectiveActor = if (isUnboundNative && actor.profile != null) actor else resolved.actor
        val effectiveProfile = if (isUnboundNative && actor.profile != null) {
            runCatching { profiles.read(actor.profile!!) }.getOrNull() ?: profile
        } else {
            profile
        }
        val allowWrites = (effectiveProfile.builtIn && effectiveProfile.id.startsWith("native-")) ||
            effectiveProfile.access == TaskAccess.Write ||
            effectiveProfile.tools.allowWrites
        return EffectivePreemptionMandate(effectiveActor, effectiveProfile, allowWrites)
    }
    return EffectivePreemptionMandate(actor, null, true)
}

internal fun WorkspacePlans.preemptPlans(
    nextFor: (BoardActor) -> PlanNext,
    send: (BoardActor, PlanPreemptionChoice) -> Unit,
): Unit = preemptPlans(nextFor, { true }, send)

internal fun WorkspacePlans.preemptPlans(
    nextFor: (BoardActor) -> PlanNext,
    allowWritesFor: (BoardActor) -> Boolean,
    send: (BoardActor, PlanPreemptionChoice) -> Unit,
): Unit = withPreemptionReads {
    val held = list().flatMap { summary -> plan(summary.thread)?.let(PlanSchedule::ranked).orEmpty() }
        .filter { it.item.status == PlanStatus.Doing }
        .sortedWith(compareBy({ it.priority.ordinal }, { it.thread }, { it.item.id }))
    val seenKeys = HashSet<String>()
    for (current in held) {
        val actor = PlanPreemption.actor(current) ?: continue
        val allowWrites = runCatching { allowWritesFor(actor) }.getOrDefault(true)
        val next = runCatching { nextFor(actor) }.getOrNull()?.candidate ?: continue
        val choice = PlanPreemption.choose(current, next, allowWrites = allowWrites) ?: continue
        if (seenKeys.add(choice.key)) send(actor, choice)
    }
}
