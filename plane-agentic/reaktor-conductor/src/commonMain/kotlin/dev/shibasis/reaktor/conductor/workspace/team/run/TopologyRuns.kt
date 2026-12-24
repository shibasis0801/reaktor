package dev.shibasis.reaktor.conductor.workspace.team.run

import dev.shibasis.reaktor.conductor.workspace.team.TeamVariant
import dev.shibasis.reaktor.conductor.workspace.team.Topology
import dev.shibasis.reaktor.conductor.workspace.team.TopologyEdge
import dev.shibasis.reaktor.work.graph.ActorRole
import dev.shibasis.reaktor.work.graph.OPEN
import dev.shibasis.reaktor.work.graph.Playbook
import dev.shibasis.reaktor.work.graph.PlaybookAction
import dev.shibasis.reaktor.work.graph.PlaybookNeed
import dev.shibasis.reaktor.work.graph.PlaybookStep
import dev.shibasis.reaktor.work.graph.State
import kotlinx.serialization.Serializable

@Serializable
enum class TopologyNodeStatus { Waiting, Running, Passed, Failed, Skipped }

@Serializable
data class TopologyNodeOutcome(
    val ok: Boolean,
    val summary: String = "",
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val costUsd: Double? = null,
)

@Serializable
data class TopologyCheckOutcome(
    val passed: Int,
    val failed: Int,
    val receipt: String? = null,
    val detail: String = "",
) {
    init { require(passed >= 0 && failed >= 0) }

    val ok: Boolean get() = passed > 0 && failed == 0

    val passRate: Double? get() = (passed + failed).takeIf { it > 0 }?.let { passed.toDouble() / it }
}

@Serializable
data class TopologyStepRecord(
    val status: TopologyNodeStatus,
    val millis: Long,
    val work: String,
    val node: TopologyNodeOutcome? = null,
    val check: TopologyCheckOutcome? = null,
)

@Serializable
data class VariantScore(
    val variant: String,
    val title: String,
    val worktree: String,
    val steps: Map<String, TopologyStepRecord>,
) {
    private val nodes: List<TopologyNodeOutcome> get() = steps.values.mapNotNull { it.node }

    val check: TopologyCheckOutcome? get() = steps[TopologyPlaybooks.CheckStep]?.check

    val finished: Boolean get() = check != null

    val passRate: Double? get() = check?.passRate

    val costUsd: Double? get() = nodes.mapNotNull { it.costUsd }.takeIf(::complete)?.sum()

    val inputTokens: Long? get() = nodes.mapNotNull { it.inputTokens }.takeIf(::complete)?.sum()

    val outputTokens: Long? get() = nodes.mapNotNull { it.outputTokens }.takeIf(::complete)?.sum()

    val latencyMillis: Long get() = steps.values.sumOf { it.millis }

    private fun complete(known: List<*>): Boolean = known.isNotEmpty() && known.size == nodes.size
}

@Serializable
data class TopologyScorecard(
    val runId: String,
    val topology: String,
    val check: String,
    val variants: List<VariantScore>,
) {
    val ranked: List<VariantScore>
        get() = variants.sortedWith(
            compareByDescending<VariantScore> { it.passRate ?: -1.0 }
                .thenBy { it.costUsd ?: Double.MAX_VALUE }
                .thenBy { it.latencyMillis },
        )
}

object TopologyPlaybooks {
    const val Operator = "topology operator"
    const val Checks = "topology checks"
    const val CheckStep = "topology-check"
    private val Settled = State.entries.toSet() - OPEN

    fun actor(node: String): String = "node:$node"

    fun forward(topology: Topology): List<TopologyEdge> {
        val keys = topology.nodes.map { it.key }
        val remaining = topology.edges.filter { it.from != it.to && it.from in keys && it.to in keys }.toMutableList()
        val kept = mutableListOf<TopologyEdge>()
        val pending = keys.toMutableList()
        while (pending.isNotEmpty()) {
            val next = pending.firstOrNull { key -> remaining.none { it.to == key && it.from in pending } }
                ?: pending.first().also { key -> remaining.removeAll { it.to == key && it.from in pending } }
            kept += remaining.filter { it.from == next }
            remaining.removeAll { it.from == next }
            pending.remove(next)
        }
        return kept
    }

    fun handbacks(topology: Topology): List<TopologyEdge> = topology.edges - forward(topology).toSet()

    fun compile(topology: Topology, variant: TeamVariant, check: String): Playbook {
        require(variant.topology == topology.id) { "${variant.title} is not a variant of ${topology.title}" }
        require(check.isNotBlank()) { "A topology run needs a check" }
        require(topology.nodes.none { it.key == CheckStep }) { "$CheckStep is reserved for the scoring check" }
        val empty = topology.nodes.filterNot { variant.occupied(it.key) }
        require(empty.isEmpty()) { "Fill ${empty.joinToString { it.name }} in ${variant.title} before running it" }
        val edges = forward(topology)
        val sinks = topology.nodes.filter { node -> edges.none { it.from == node.key } }
        val steps = topology.nodes.map { node ->
            val needs = edges.filter { it.to == node.key }.map { PlaybookNeed.At(it.from) }
            PlaybookStep(node.key, PlaybookAction.Agent(node.key), actor(node.key), Operator,
                needs.takeIf { it.isNotEmpty() }?.let(PlaybookNeed::All))
        } + PlaybookStep(CheckStep, PlaybookAction.Check(check), Checks, Operator,
            PlaybookNeed.All(sinks.map { PlaybookNeed.At(it.key, Settled) }))
        val actors = topology.nodes.associate { actor(it.key) to ActorRole.AGENT } +
            mapOf(Operator to ActorRole.PERSON, Checks to ActorRole.SERVICE)
        return Playbook("topology:${topology.id}:${variant.key}", actors, steps)
    }
}
