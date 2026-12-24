package dev.shibasis.reaktor.conductor.workspace.review

import dev.shibasis.reaktor.conductor.worklog.WorkScore
import dev.shibasis.reaktor.conductor.workspace.actor
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.NEVER
import dev.shibasis.reaktor.work.graph.Outcome
import dev.shibasis.reaktor.work.graph.Playbook
import dev.shibasis.reaktor.work.graph.PlaybookAction
import dev.shibasis.reaktor.work.graph.PlaybookCheckpoint
import dev.shibasis.reaktor.work.graph.PlaybookReceipt
import dev.shibasis.reaktor.work.graph.PlaybookRun
import dev.shibasis.reaktor.work.graph.PlaybookStep
import dev.shibasis.reaktor.work.graph.Resource
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.Stance
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Uses
import dev.shibasis.reaktor.work.graph.WorkGraph
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

internal data class BenchCandidate(val id: String, val revision: String?, val verifiedRevision: String?)
internal data class BenchCheck(val id: String, val passed: Boolean)

@Serializable
internal data class MeasuredBenchmark(val report: AgentBenchResult, val comparison: PlaybookCheckpoint)

internal class BenchComparison(private val run: PlaybookRun) {
    fun checkpoint() = run.checkpoint()

    val candidates: Int get() = candidateSteps().count { run.receipt(it.key) != null }
    val accepted: Int get() = candidateSteps().count { run.state(it.key).state == State.DISCHARGED }
    val checksPassed: Boolean? get() = run.template.steps.filter { it.action.handler == "check" }
        .map { run.receipt(it.key)?.success }.takeIf { it.isNotEmpty() && it.none { answer -> answer == null } }
        ?.all { it == true }
    val repairs: Int get() = requireNotNull(total("repairs")).toInt()

    fun total(metric: String): Long? {
        val snapshot = run.snapshot()
        val resource = snapshot.all<Resource>().singleOrNull { it.second.scope == run.scope && it.second.name == metric }?.first
            ?: return null
        return snapshot.all<Uses>().filter { it.second.resource == resource }.sumOf { it.second.amount }
    }

    private fun candidateSteps() = run.template.steps.filter { it.action is PlaybookAction.Review }

    companion object {
        fun measure(
            name: String,
            candidates: List<BenchCandidate>,
            checks: List<BenchCheck>,
            score: WorkScore,
            repairs: Int,
            now: Long,
        ): BenchComparison {
            val run = PlaybookRun.instantiate(WorkGraph(), Playbook(
                name = name,
                actors = mapOf("runner" to ActorRole.AGENT, "reviewer" to ActorRole.PERSON),
                steps = candidates.map { PlaybookStep("candidate:${it.id}", PlaybookAction.Review("candidate"), "runner", "reviewer") } +
                    checks.map { PlaybookStep("check:${it.id}", PlaybookAction.Check("check"), "runner", "reviewer") } +
                    PlaybookStep("measure", PlaybookAction.Check("measure"), "runner", "reviewer"),
            ), emptyMap(), now)
            for (candidate in candidates) {
                val revision = candidate.revision ?: continue
                val key = "candidate:${candidate.id}"
                run.report(key, PlaybookReceipt(revision, true), now)
                if (candidate.verifiedRevision == revision) run.decide(key, run.party("reviewer"), Stance.ADOPT, now)
            }
            for (check in checks) run.report("check:${check.id}", PlaybookReceipt(check.id, check.passed), now)
            val usage = mapOf(
                "repairs" to repairs.toLong(), "inputTokens" to score.inputTokens, "outputTokens" to score.outputTokens,
                "reasoningTokens" to score.reasoningTokens, "workingMillis" to score.workingMillis,
            )
            val resources = usage.mapNotNull { (metric, amount) ->
                amount?.let {
                    require(it >= 0)
                    val (id, outcome) = run.graph.engine.add(Resource(metric, it, run.scope), now)
                    check(outcome is Outcome.Admitted) { outcome.toString() }
                    id to it
                }
            }.toMap()
            val runner = run.party("runner").actor
            val (grant, outcome) = run.graph.engine.grant(runner, setOf(Right.RESERVE), run.scope, now, budget = resources)
            check(outcome is Outcome.Admitted) { outcome.toString() }
            val meter = run.graph.party(runner, grant)
            for ((resource, amount) in resources) {
                if (amount > 0) check(meter.reserve(run.commitment("measure"), resource, amount, now, NEVER, now).second is Outcome.Admitted)
            }
            run.report("measure", PlaybookReceipt("benchmark-score", true, JsonPrimitive(name)), now)
            return BenchComparison(run)
        }
    }
}
