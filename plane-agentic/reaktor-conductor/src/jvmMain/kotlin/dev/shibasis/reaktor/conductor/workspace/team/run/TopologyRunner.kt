package dev.shibasis.reaktor.conductor.workspace.team.run

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.PlaybookEffects
import dev.shibasis.reaktor.conductor.workspace.AgentProfile
import dev.shibasis.reaktor.conductor.workspace.atomicWrite
import dev.shibasis.reaktor.conductor.workspace.digest
import dev.shibasis.reaktor.conductor.workspace.privateDirectory
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorktrees
import dev.shibasis.reaktor.conductor.workspace.team.NodeBrief
import dev.shibasis.reaktor.conductor.workspace.team.TeamVariant
import dev.shibasis.reaktor.conductor.workspace.team.Topology
import dev.shibasis.reaktor.conductor.workspace.team.TopologyNode
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.work.graph.PlaybookCheckpoint
import dev.shibasis.reaktor.work.graph.PlaybookReceipt
import dev.shibasis.reaktor.work.graph.PlaybookRun
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.WorkGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

data class TopologyNodeTask(
    val runId: String,
    val topology: Topology,
    val variant: TeamVariant,
    val node: TopologyNode,
    val brief: NodeBrief,
    val worktree: File,
    val inputs: Map<String, String>,
    val attempt: Int,
)

data class TopologyCheckTask(val runId: String, val variant: TeamVariant, val check: String, val worktree: File)

fun interface TopologyNodeWork {
    suspend fun run(task: TopologyNodeTask): TopologyNodeOutcome
}

fun interface TopologyCheck {
    suspend fun check(task: TopologyCheckTask): TopologyCheckOutcome
}

@Serializable
internal data class TopologyVariantRecord(
    val checkpoint: PlaybookCheckpoint,
    val worktree: String,
    val steps: Map<String, TopologyStepRecord> = emptyMap(),
)

class TopologyRunner(
    private val worktrees: AgentWorktrees,
    private val directory: Path,
    private val work: TopologyNodeWork,
    private val check: TopologyCheck,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val live = MutableStateFlow<Map<String, Map<String, TopologyNodeStatus>>>(emptyMap())
    val status: StateFlow<Map<String, Map<String, TopologyNodeStatus>>> = live.asStateFlow()
    private val effects = PlaybookEffects({ 0 }, { _, _ -> }, { _, _, _ -> })

    suspend fun run(
        runId: String,
        topology: Topology,
        variants: List<TeamVariant>,
        checkId: String,
        profile: (String) -> AgentProfile? = { null },
    ): TopologyScorecard {
        require(runId.matches(RunId)) { "A topology run id is 1 to 64 lowercase letters, digits or dashes" }
        require(variants.size in 1..MaxVariants && variants.map { it.key }.distinct().size == variants.size)
        variants.forEach { TopologyPlaybooks.compile(topology, it, checkId) }
        val scores = coroutineScope {
            variants.map { variant -> async { variant(runId, topology, variant, checkId, profile) } }.awaitAll()
        }
        return TopologyScorecard(runId, topology.id, checkId, scores)
    }

    fun recorded(runId: String, topology: Topology, variants: List<TeamVariant>, checkId: String): TopologyScorecard =
        TopologyScorecard(runId, topology.id, checkId, variants.mapNotNull { variant ->
            read(file(runId, variant.key))?.let { VariantScore(variant.key, variant.title, it.worktree, it.steps) }
        })

    private suspend fun variant(
        runId: String,
        topology: Topology,
        variant: TeamVariant,
        checkId: String,
        profile: (String) -> AgentProfile?,
    ): VariantScore {
        val template = TopologyPlaybooks.compile(topology, variant, checkId)
        val tree = withContext(Dispatchers.IO) { worktrees.prepare(runId, variant.key) }
        val checkout = File(tree.roots.first().path)
        val file = file(runId, variant.key)
        val saved = read(file)?.takeIf { it.checkpoint.template == template && it.worktree == checkout.path }
        val run = saved?.let { PlaybookRun.restore(it.checkpoint) }
            ?: PlaybookRun.instantiate(WorkGraph(), template, emptyMap(), clock())
        var steps = saved?.steps.orEmpty()
        val statuses = template.steps
            .associateTo(LinkedHashMap()) { it.key to (steps[it.key]?.status ?: TopologyNodeStatus.Waiting) }
        val partition = "topology-${digest("$runId:${variant.key}").take(16)}"
        val edges = TopologyPlaybooks.forward(topology)
        fun publish() = live.update { it + (variant.key to statuses.toMap()) }
        fun settle(key: String, record: TopologyStepRecord) {
            steps = steps + (key to record)
            statuses[key] = record.status
            write(file, TopologyVariantRecord(run.checkpoint(), checkout.path, steps))
            publish()
        }
        write(file, TopologyVariantRecord(run.checkpoint(), checkout.path, steps))
        publish()
        while (!run.finished()) {
            val ready = run.ready().mapTo(HashSet()) { it.key }
            val step = run.template.steps.firstOrNull { it.key in ready || run.skipUnavailable(it.key, clock()) }
                ?: error("${variant.title} has no runnable node")
            if (run.state(step.key).state == State.RELEASED) {
                settle(step.key, TopologyStepRecord(TopologyNodeStatus.Skipped, 0, "released"))
                continue
            }
            statuses[step.key] = TopologyNodeStatus.Running
            publish()
            val invocation = run.invocation(step.key, clock())
            val started = clock()
            val record = if (step.key == TopologyPlaybooks.CheckStep) {
                val done = effects.run(partition, invocation, Effect.LocalArtifactWrite, TopologyCheckOutcome.serializer()) {
                    check.check(TopologyCheckTask(runId, variant, checkId, checkout))
                }
                TopologyStepRecord(done.value.ok.status(), clock() - started, done.runId, check = done.value)
            } else {
                val node = requireNotNull(topology.node(step.key))
                val inputs = edges.filter { it.to == node.key }
                    .mapNotNull { edge -> steps[edge.from]?.node?.summary?.let { topology.port(edge) to it } }.toMap()
                val brief = variant.brief(topology, node.key, profile)
                val task = TopologyNodeTask(runId, topology, variant, node, brief, checkout, inputs, invocation.attempt)
                val done = effects.run(partition, invocation, Effect.SourceWrite, TopologyNodeOutcome.serializer()) { work.run(task) }
                TopologyStepRecord(done.value.ok.status(), clock() - started, done.runId, node = done.value)
            }
            val data = ConductorJson.encodeToJsonElement(TopologyStepRecord.serializer(), record)
            val passed = record.status == TopologyNodeStatus.Passed
            run.report(step.key, PlaybookReceipt(record.work, passed, data), clock())
            settle(step.key, record)
        }
        return VariantScore(variant.key, variant.title, checkout.path, steps)
    }

    private fun Boolean.status(): TopologyNodeStatus =
        if (this) TopologyNodeStatus.Passed else TopologyNodeStatus.Failed

    private fun file(runId: String, variant: String): Path =
        directory.resolve(digest(runId)).resolve("${digest(variant)}.json")

    private fun read(file: Path): TopologyVariantRecord? =
        if (!Files.exists(file)) null
        else ConductorJson.decodeFromString(TopologyVariantRecord.serializer(), Files.readString(file))

    private fun write(file: Path, record: TopologyVariantRecord) {
        privateDirectory(file.parent)
        atomicWrite(file, ConductorJson.encodeToString(TopologyVariantRecord.serializer(), record))
    }

    companion object {
        const val MaxVariants = 8
        private val RunId = Regex("[a-z0-9-]{1,64}")
    }
}
