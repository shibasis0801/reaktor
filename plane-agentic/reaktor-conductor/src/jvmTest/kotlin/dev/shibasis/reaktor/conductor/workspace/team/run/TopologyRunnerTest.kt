package dev.shibasis.reaktor.conductor.workspace.team.run

import dev.shibasis.reaktor.conductor.workspace.service.AgentWorktrees
import dev.shibasis.reaktor.conductor.workspace.store.LocalAgentArtifacts
import dev.shibasis.reaktor.conductor.workspace.team.TeamVariant
import dev.shibasis.reaktor.conductor.workspace.team.Topologies
import dev.shibasis.reaktor.conductor.workspace.team.Topology
import dev.shibasis.reaktor.conductor.workspace.team.TopologyEdge
import dev.shibasis.reaktor.conductor.workspace.team.TopologyNode
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import dev.shibasis.reaktor.work.graph.PlaybookAction
import dev.shibasis.reaktor.work.graph.PlaybookNeed
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TopologyRunnerTest {
    private val pair = Topology(
        "sample-pair", "Sample pair", "",
        listOf(TopologyNode("a", "Writer"), TopologyNode("b", "Reviewer")),
        listOf(TopologyEdge("a", "b", "draft"), TopologyEdge("b", "a")),
    )
    private val runId = "sample-run"
    private val sampleCheck = "sample-check"

    private fun variant(key: String) = TeamVariant(key, pair.id, "Variant $key", "Write the answer file",
        models = mapOf("a" to "claude-sonnet", "b" to "claude-sonnet"))

    @Test fun cyclesBreakAtTheFirstDeclaredNodeAndTheCheckWaitsOnEverySink() {
        val loop = requireNotNull(Topologies.builtIn("loop"))
        val forward = TopologyPlaybooks.forward(loop).map { it.from to it.to }
        assertEquals(listOf("step-1" to "step-2", "step-2" to "step-3"), forward)
        assertEquals(listOf("step-3" to "step-1"), TopologyPlaybooks.handbacks(loop).map { it.from to it.to })
        val fanIn = requireNotNull(Topologies.builtIn("fan-in"))
        val models = fanIn.nodes.associate { it.key to "claude-sonnet" }
        val council = TeamVariant("council", fanIn.id, "Council", models = models)
        val playbook = TopologyPlaybooks.compile(fanIn, council, "unit")
        val check = playbook.steps.single { it.key == TopologyPlaybooks.CheckStep }
        assertEquals(PlaybookAction.Check("unit"), check.action)
        assertEquals(listOf("join"), (check.needs as PlaybookNeed.All).items.map { (it as PlaybookNeed.At).step })
        val join = playbook.steps.single { it.key == "join" }.needs as PlaybookNeed.All
        val joined = join.items.mapTo(HashSet()) { (it as PlaybookNeed.At).step }
        assertEquals(setOf("branch-1", "branch-2", "branch-3"), joined)
        val empty = council.copy(models = emptyMap())
        assertFailsWith<IllegalArgumentException> { TopologyPlaybooks.compile(fanIn, empty, "unit") }
    }

    @Test fun twoVariantsRunIsolatedResumeAfterAKernelStopAndScore() {
        val workspace = Files.createTempDirectory("reaktor-topology-run-").toFile().canonicalFile
        val root = File(workspace, "sample").apply { mkdirs() }
        val data = File(workspace, "agents").toPath()
        fun git(vararg args: String): String {
            val process = ProcessBuilder(listOf("git", "-C", root.path) + args).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { output }
            return output
        }
        try {
            File(workspace, ".remote-dev").mkdir()
            File(workspace, ".remote-dev/config.json").writeText("""{"projects":["sample"]}""")
            git("init", "-q")
            File(root, "task.txt").writeText("answer = 42\n")
            git("add", ".")
            git("-c", "user.name=Test", "-c", "user.email=test@localhost", "commit", "-qm", "base")
            val tick = AtomicLong(1_000)
            val clock = { tick.addAndGet(25) }
            val calls = ConcurrentHashMap<String, AtomicInteger>()
            var stopKernel = true
            val work = TopologyNodeWork { task ->
                val key = "${task.variant.key}/${task.node.key}"
                val count = calls.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
                if (task.variant.key == "v1" && task.node.key == "b" && stopKernel) {
                    stopKernel = false
                    error("kernel stopped")
                }
                if (task.node.key == "b") assertEquals("wrote answer in ${task.variant.key}", task.inputs["draft"])
                val answer = if (task.variant.key == "v2" && task.node.key == "b") "answer = 41" else "answer = 42"
                File(task.worktree, "${task.node.key}.out").writeText("$answer\n")
                val summary = if (task.node.key == "a") "wrote answer in ${task.variant.key}" else "reviewed $count"
                val cost = if (task.variant.key == "v1") 0.01 else 0.02
                TopologyNodeOutcome(true, summary, inputTokens = 100, outputTokens = 20, costUsd = cost)
            }
            val check = TopologyCheck { task ->
                val outputs = listOf("a", "b").map { File(task.worktree, "$it.out").readText().trim() }
                val passed = outputs.count { it == "answer = 42" }
                TopologyCheckOutcome(passed, outputs.size - passed, "receipt-${task.variant.key}")
            }
            val artifacts = LocalAgentArtifacts(data.resolve("artifacts"))
            fun worktrees() = AgentWorktrees(root, data.resolve("worktrees"), artifacts)
            val ledger = data.resolve("topology-runs")
            val variants = listOf(variant("v1"), variant("v2"))
            val first = TopologyRunner(worktrees(), ledger, work, check, clock)
            val stopped = runCatching { runBlocking { first.run(runId, pair, variants, sampleCheck) } }
            assertNotNull(stopped.exceptionOrNull())
            assertFalse(stopKernel)
            assertEquals(TopologyNodeStatus.Passed, first.status.value.getValue("v1")["a"])
            val saved = first.recorded(runId, pair, variants, sampleCheck).variants.single { it.variant == "v1" }
            assertNull(saved.steps["b"])

            val second = TopologyRunner(worktrees(), ledger, work, check, clock)
            val card = runBlocking { second.run(runId, pair, variants, sampleCheck) }

            assertEquals(1, calls.getValue("v1/a").get())
            assertEquals(2, calls.getValue("v1/b").get())
            val (v1, v2) = card.variants
            assertNotEquals(v1.worktree, v2.worktree)
            assertFalse(File(v1.worktree).toPath().startsWith(root.toPath()))
            assertEquals("answer = 42", File(v1.worktree, "b.out").readText().trim())
            assertEquals("answer = 41", File(v2.worktree, "b.out").readText().trim())
            assertFalse(File(root, "a.out").exists())
            assertEquals("answer = 42\n", File(root, "task.txt").readText())

            assertEquals(1.0, v1.passRate)
            assertEquals(0.5, v2.passRate)
            assertEquals(0.02, assertNotNull(v1.costUsd), 1e-9)
            assertEquals(0.04, assertNotNull(v2.costUsd), 1e-9)
            assertEquals(200L, v1.inputTokens)
            assertTrue(v1.latencyMillis > 0 && v2.latencyMillis > 0)
            assertEquals("receipt-v1", v1.check?.receipt)
            assertEquals(listOf("v1", "v2"), card.ranked.map { it.variant })
            val live = second.status.value
            assertEquals(TopologyNodeStatus.Passed, live.getValue("v1")[TopologyPlaybooks.CheckStep])
            assertEquals(TopologyNodeStatus.Failed, live.getValue("v2")[TopologyPlaybooks.CheckStep])
            assertTrue(card.variants.all { it.finished })
            assertEquals(card.variants, second.recorded(runId, pair, variants, sampleCheck).variants)
        } finally {
            workspace.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
