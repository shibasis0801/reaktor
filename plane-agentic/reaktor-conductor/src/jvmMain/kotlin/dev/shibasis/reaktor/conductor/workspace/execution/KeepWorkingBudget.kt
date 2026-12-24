package dev.shibasis.reaktor.conductor.workspace.execution

import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Playbook
import dev.shibasis.reaktor.work.graph.PlaybookAction
import dev.shibasis.reaktor.work.graph.PlaybookCheckpoint
import dev.shibasis.reaktor.work.graph.PlaybookCycles
import dev.shibasis.reaktor.work.graph.PlaybookNeed
import dev.shibasis.reaktor.work.graph.PlaybookReceipt
import dev.shibasis.reaktor.work.graph.PlaybookRun
import dev.shibasis.reaktor.work.graph.PlaybookStep
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.WorkGraph
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

@Serializable
internal data class ContinuationBinding(
    val seat: KeepWorkingSeat,
    val budget: PlaybookCheckpoint? = null,
) {
    fun projected(): KeepWorkingSeat {
        val run = budget?.let { PlaybookRun.restore(it) } ?: return seat
        val last = run.template.steps.lastOrNull { run.state(it.key).state == State.DISCHARGED }
        return seat.copy(
            fingerprint = run.parameters.getValue("progress").jsonPrimitive.content,
            nudges = run.template.steps.count { run.state(it.key).state == State.DISCHARGED },
            lastNudge = last?.let { run.receipt(it.key)?.data?.jsonPrimitive?.content },
            lastNudgeAt = last?.let { run.state(it.key).closedAt },
        )
    }

    fun take(fingerprint: String, reason: String, now: Long): ContinuationBinding? {
        val run = budget?.takeIf { it.parameters["progress"] == JsonPrimitive(fingerprint) }
            ?.let { PlaybookRun.restore(it) } ?: start(fingerprint, now)
        val next = run.ready().singleOrNull() ?: return null
        spend(run, next, reason, now)
        return ContinuationBinding(seat.copy(revision = seat.revision + 1, updatedAt = now), run.checkpoint())
    }

    companion object {
        fun migrate(seat: KeepWorkingSeat): ContinuationBinding {
            require(seat.nudges in 0..2)
            val at = seat.lastNudgeAt ?: seat.updatedAt
            val budget = if (seat.nudges > 0) start(seat.fingerprint, at).also { run ->
                repeat(seat.nudges) { spend(run, run.ready().single(), seat.lastNudge.orEmpty(), at) }
            }.checkpoint() else null
            return ContinuationBinding(seat.copy(fingerprint = "", nudges = 0, lastNudge = null, lastNudgeAt = null), budget)
        }

        private fun start(fingerprint: String, now: Long) = PlaybookRun.instantiate(WorkGraph(), Playbook(
            name = "Keep working",
            actors = mapOf("seat" to ActorRole.AGENT),
            parameters = setOf("progress"),
            cycles = listOf(PlaybookCycles("nudges", 2, "seat")),
            steps = listOf(
                PlaybookStep("offer-first", PlaybookAction.Decision("continue"), "seat", "seat", cycle = "nudges"),
                PlaybookStep("offer-again", PlaybookAction.Decision("continue"), "seat", "seat", PlaybookNeed.At("offer-first"), cycle = "nudges"),
            ),
        ), mapOf("progress" to JsonPrimitive(fingerprint)), now)

        private fun spend(run: PlaybookRun, step: PlaybookStep, reason: String, now: Long) {
            run.invocation(step.key, now)
            run.report(step.key, PlaybookReceipt(step.key, true, JsonPrimitive(reason)), now)
        }
    }
}
