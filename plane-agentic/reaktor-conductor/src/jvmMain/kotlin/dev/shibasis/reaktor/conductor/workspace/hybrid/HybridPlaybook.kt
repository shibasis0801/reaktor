package dev.shibasis.reaktor.conductor.workspace.hybrid

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.HARNESS_HEADROOM
import dev.shibasis.reaktor.conductor.HybridHandoff
import dev.shibasis.reaktor.conductor.HybridPhase
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Playbook
import dev.shibasis.reaktor.work.graph.PlaybookAction
import dev.shibasis.reaktor.work.graph.PlaybookCheckpoint
import dev.shibasis.reaktor.work.graph.PlaybookCycles
import dev.shibasis.reaktor.work.graph.PlaybookNeed
import dev.shibasis.reaktor.work.graph.PlaybookReceipt
import dev.shibasis.reaktor.work.graph.PlaybookRun
import dev.shibasis.reaktor.work.graph.PlaybookStep
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Uses
import dev.shibasis.reaktor.work.graph.WorkGraph
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull

private const val Planner = "planner"
private const val Executor = "executor"
private const val Plan = "plan"
private const val Cycle = "cycle"
private const val Execute = "execute"
private const val Iterations = "hybrid-cycles"
private const val Attempts = "hybrid-attempts"

@Serializable
internal data class HybridCheckpoint(val packet: HybridHandoff, val ledger: PlaybookCheckpoint)

internal class HybridPlaybook private constructor(val run: PlaybookRun) {
    val phase: HybridPhase
        get() {
            val plan = run.state(Plan)
            val cycle = run.state(Cycle)
            return when {
                plan.state != State.DISCHARGED -> HybridPhase.Planning
                cycle.state !in setOf(State.ACTIVE, State.CONDITIONAL) -> HybridPhase.Completed
                cycle.inReview -> HybridPhase.Reviewing
                else -> HybridPhase.Executing
            }
        }

    fun plan(value: HybridHandoff, execute: Boolean, at: Long) {
        check(phase == HybridPhase.Planning)
        run.report(Plan, PlaybookReceipt("${value.id}-plan", true,
            ConductorJson.encodeToJsonElement(HybridHandoff.serializer(), value), if (execute) setOf(Execute) else emptySet()), at)
        run.skipUnavailable(at)
    }

    fun observe(value: HybridHandoff, counted: Boolean, at: Long) {
        check(phase == HybridPhase.Executing)
        check(run.reserveCycle(Attempts, Cycle, at) is Outcome.Admitted) { "Hybrid executor attempt budget exhausted" }
        if (counted) check(run.reserveCycle(Iterations, Cycle, at) is Outcome.Admitted) { "Hybrid cycle budget exhausted" }
        val data = value.observation?.let { ConductorJson.encodeToJsonElement(dev.shibasis.reaktor.conductor.HybridObservation.serializer(), it) }
        run.report(Cycle, PlaybookReceipt("${value.id}-${value.completedCycles}", true, data ?: JsonNull), at)
    }

    fun hasNext(): Boolean {
        val snapshot = run.snapshot()
        val reservations = snapshot.incident(run.commitment(Cycle)).mapNotNull { snapshot[it] as? Uses }
            .groupBy(Uses::resource)
        return snapshot.all<Resource>().filter { it.second.scope == run.scope }.all { (id, resource) ->
            reservations[id].orEmpty().sumOf(Uses::amount) < resource.capacity
        }
    }

    fun review(defects: String?, capped: Boolean, at: Long) {
        check(phase == HybridPhase.Reviewing)
        val planner = run.party(Planner)
        if (defects == null) run.decide(Cycle, planner, Stance.ADOPT, at)
        else {
            run.decide(Cycle, planner, Stance.REJECT, at, listOf(defects))
            if (capped) check(planner.release(run.commitment(Cycle), at) is Outcome.Admitted)
        }
    }

    companion object {
        fun start(maxCycles: Int, at: Long): HybridPlaybook {
            val stages = listOf(
                PlaybookStep(Plan, PlaybookAction.Agent("plan the work"), Planner, Executor, signals = setOf(Execute)),
                PlaybookStep(Cycle, PlaybookAction.Decision("review executor evidence", creditorDecides = true), Executor, Planner,
                    PlaybookNeed.All(listOf(PlaybookNeed.At(Plan), PlaybookNeed.Signal(Plan, Execute)))),
            )
            val playbook = Playbook("hybrid handoff", mapOf(Planner to ActorRole.AGENT, Executor to ActorRole.AGENT),
                stages, cycles = listOf(PlaybookCycles(Iterations, maxCycles.toLong(), Planner),
                    PlaybookCycles(Attempts, maxCycles.toLong() * HARNESS_HEADROOM, Planner)))
            return HybridPlaybook(PlaybookRun.instantiate(WorkGraph(), playbook, emptyMap(), at))
        }

        fun restore(ledger: PlaybookCheckpoint) = HybridPlaybook(PlaybookRun.restore(ledger))
    }
}
