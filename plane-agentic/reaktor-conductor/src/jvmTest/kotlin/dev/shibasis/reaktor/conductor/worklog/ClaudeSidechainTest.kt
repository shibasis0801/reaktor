package dev.shibasis.reaktor.conductor.worklog

import dev.shibasis.reaktor.conductor.ActivityKind
import dev.shibasis.reaktor.conductor.AgentEvent
import dev.shibasis.reaktor.conductor.AgentId
import dev.shibasis.reaktor.conductor.RuntimeKind
import dev.shibasis.reaktor.conductor.telemetry.rollupTelemetry
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClaudeSidechainTest {
    private fun parse(line: String) = Json.parseToJsonElement(line).jsonObject

    @Test
    fun linkedSidechainPreservesParentTopologyAndIsolatesParentMetadataAndChecklist() {
        val parser = ClaudeLog(null) { null }
        linkedSidechainRows().forEach { parser.line(parse(it)) }

        assertEquals("Implement feature", parser.firstPrompt)
        assertEquals("claude-opus-4-6", parser.model)
        assertEquals(listOf("Parent task"), parser.checks.map { it.first.text })
        assertEquals("Done implementing.", parser.answer)

        val sidechain = parser.sidechains().single()
        assertEquals("s1", sidechain.parentSessionId)
        assertEquals("t5", sidechain.parentToolUseId)
        assertEquals(0, sidechain.parentTurnIndex)
        assertEquals("a1", sidechain.agentId)
        assertEquals("claude-haiku-4-5", sidechain.model)
        assertEquals("Inspect callers", sidechain.log.turns.single().prompt)

        val log = parser.log(earlier = false)
        val subagent = log.turns.single().steps.filterIsInstance<WorkStep.Subagent>().single()
        assertEquals("t5", subagent.id)
        assertEquals("claude-haiku-4-5", subagent.model)
        val grep = subagent.steps.filterIsInstance<WorkStep.Tool>().single()
        assertEquals("Search", grep.name)
        assertEquals(StepStatus.Done, grep.status)
        assertEquals("Found 2 callers", subagent.steps.filterIsInstance<WorkStep.Message>().single().text)
    }

    @Test
    fun tokenAndCostAccountingNeverDoubleCountsStreamingSharedIdsOrResultEnvelope() {
        val parser = ClaudeLog(null) { null }
        usageAccountingRows().forEach { parser.line(parse(it)) }

        val parentTurnUsage = requireNotNull(parser.log(earlier = false).turns.single().usage)
        assertEquals(500L, parentTurnUsage.input)
        assertEquals(50L, parentTurnUsage.output)
        assertEquals(0.01, parentTurnUsage.costUsd)
        assertEquals(500L, parser.usage.inputTokens)
        assertEquals(50L, parser.usage.outputTokens)

        val childUsage = parser.sidechains().single().usage
        assertEquals(100L, childUsage.inputTokens)
        assertEquals(30L, childUsage.outputTokens)
        assertEquals(0.005, childUsage.costUsd)

        assertEquals(600L, parser.totalUsage.inputTokens)
        assertEquals(80L, parser.totalUsage.outputTokens)
        assertEquals(0.015, parser.totalUsage.costUsd)

        val rollup = parser.samples.rollupTelemetry()
        assertEquals(600L, rollup.inputTokens)
        assertEquals(80L, rollup.outputTokens)
        assertEquals(0.015, rollup.costUsd)
        assertTrue(rollup.subagentRequests >= 1)

        parser.line(
            parse(
                """{"type":"result","subtype":"success","is_error":false,"result":"Done","total_cost_usd":0.015,""" +
                    """"usage":{"input_tokens":120,"cache_read_input_tokens":480,"cache_creation_input_tokens":0,"output_tokens":80}}""",
            ),
        )
        assertEquals(600L, parser.totalUsage.inputTokens)
        assertEquals(80L, parser.totalUsage.outputTokens)
        assertEquals(0.015, parser.totalUsage.costUsd)
    }

    @Test
    fun externalSubagentFileWithIsSidechainTrueParsesWithoutDoubleWrapping() {
        val home = Files.createTempDirectory("claude-sidechain-ext").toFile().canonicalFile
        try {
            val root = home.resolve("workspace").apply { mkdirs() }.path
            val parentFile = home.resolve(".claude/projects/sample/s9.jsonl").apply { parentFile.mkdirs() }
            parentFile.writeText(externalParentRows().joinToString("\n", postfix = "\n"))
            val folder = home.resolve(".claude/projects/sample/s9/subagents").apply { mkdirs() }
            folder.resolve("agent-a1.meta.json").writeText("""{"toolUseId":"t5","agentType":"Explore"}""")
            val childFile = folder.resolve("agent-a1.jsonl").apply {
                writeText(externalChildRows().joinToString("\n", postfix = "\n"))
            }

            val standalone = WorkLogs.read(RuntimeKind.ClaudeCode, childFile, root)
            assertNull(standalone.turns.single().prompt)
            val standaloneAgent = assertIs<WorkStep.Subagent>(standalone.turns.single().steps.single())
            assertEquals("Search", assertIs<WorkStep.Tool>(standaloneAgent.steps.single()).name)

            val parentLog = WorkLogs.read(RuntimeKind.ClaudeCode, parentFile, root)
            val parentAgent = assertIs<WorkStep.Subagent>(parentLog.turns.single().steps.single())
            assertEquals(1, parentAgent.steps.size)
            assertEquals("Search", assertIs<WorkStep.Tool>(parentAgent.steps.single()).name)
        } finally {
            home.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test
    fun orphanSidechainAttachesIdempotentlyAndReverseRecordIgnoresSidechainPrompt() {
        val parser = ClaudeLog(null) { null }
        parser.line(
            parse(
                """{"type":"user","timestamp":"2026-10-17T10:00:00Z",""" +
                    """"message":{"role":"user","content":"Parent prompt"}}""",
            ),
        )
        parser.line(
            parse(
                """{"type":"assistant","isSidechain":true,"timestamp":"2026-10-17T10:00:01Z",""" +
                    """"message":{"id":"o1","stop_reason":"end_turn",""" +
                    """"content":[{"type":"text","text":"Orphan child note"}]}}""",
            ),
        )

        val first = parser.log(earlier = false)
        val second = parser.log(earlier = false)
        assertEquals(first, second)
        val synthetic = assertIs<WorkStep.Subagent>(first.turns.single().steps.single())
        assertEquals("Orphan child note", assertIs<WorkStep.Message>(synthetic.steps.single()).text)
        assertNull(parser.sidechains().single().parentToolUseId)
        assertEquals(0, parser.sidechains().single().parentTurnIndex)

        val candidate = ClaudeLog(null) { null }
        candidate.line(
            parse(
                """{"type":"user","isSidechain":true,"timestamp":"2026-10-17T10:00:00Z",""" +
                    """"message":{"role":"user","content":"Sidechain prompt only"}}""",
            ),
        )
        assertTrue(candidate.log(earlier = false).turns.none { it.prompt != null })
    }

    @Test
    fun sidechainEventsEmitChildActivityAndReasoningWithoutParentDeltaOrUsage() {
        val parser = ClaudeLog(null, cli = true) { null }
        val agent = AgentId("claude-fixture")
        val childEvents = parser.events(
            parse(
                """{"type":"assistant","isSidechain":true,"parent_tool_use_id":"t1",""" +
                    """"message":{"id":"c1","usage":{"input_tokens":50,"output_tokens":15},"content":[""" +
                    """{"type":"thinking","thinking":"Inspecting tree"},""" +
                    """{"type":"text","text":"Subagent reply"},""" +
                    """{"type":"tool_use","id":"r1","name":"Read","input":{"file_path":"Main.kt"}}]}}""",
            ),
            agent,
        )

        assertTrue(childEvents.filterIsInstance<AgentEvent.Delta>().isEmpty())
        assertTrue(childEvents.filterIsInstance<AgentEvent.Usage>().isEmpty())
        assertEquals("t1", childEvents.filterIsInstance<AgentEvent.Reasoning>().single().parentToolUse)
        assertEquals("Read", childEvents.filterIsInstance<AgentEvent.ToolUse>().single().tool)
        val activities = childEvents.filterIsInstance<AgentEvent.Activity>()
        assertTrue(activities.any { it.item.kind == ActivityKind.Agent && it.item.parentId == "t1" })
        assertTrue(activities.any { it.item.kind == ActivityKind.Tool && it.item.parentId == "t1" })
    }

    private fun linkedSidechainRows(): List<String> = listOf(
        """{"type":"user","sessionId":"s1","timestamp":"2026-10-17T10:00:00Z",""" +
            """"message":{"role":"user","content":"Implement feature"}}""",
        """{"type":"assistant","sessionId":"s1","timestamp":"2026-10-17T10:00:01Z",""" +
            """"message":{"id":"p1","model":"claude-opus-4-6","content":[""" +
            """{"type":"tool_use","id":"todo1","name":"TodoWrite",""" +
            """"input":{"todos":[{"content":"Parent task","status":"in_progress"}]}},""" +
            """{"type":"tool_use","id":"t5","name":"Agent",""" +
            """"input":{"description":"Survey callers","prompt":"Inspect callers"}}]}}""",
        """{"type":"user","sessionId":"s1","isSidechain":true,"agentId":"a1","uuid":"u1",""" +
            """"timestamp":"2026-10-17T10:00:02Z","message":{"role":"user","content":"Inspect callers"}}""",
        """{"type":"assistant","sessionId":"s1","isSidechain":true,"parentUuid":"u1","uuid":"u2",""" +
            """"timestamp":"2026-10-17T10:00:03Z","message":{"id":"c1","model":"claude-haiku-4-5","content":[""" +
            """{"type":"tool_use","id":"ctodo","name":"TodoWrite",""" +
            """"input":{"todos":[{"content":"Child internal task","status":"pending"}]}},""" +
            """{"type":"tool_use","id":"g1","name":"Grep","input":{"pattern":"handle("}}]}}""",
        """{"type":"user","sessionId":"s1","isSidechain":true,"parentUuid":"u2","uuid":"u3",""" +
            """"timestamp":"2026-10-17T10:00:04Z","message":{"role":"user",""" +
            """"content":[{"type":"tool_result","tool_use_id":"g1","content":"src/Main.kt:12"}]}}""",
        """{"type":"assistant","sessionId":"s1","isSidechain":true,"agentId":"a1",""" +
            """"timestamp":"2026-10-17T10:00:05Z","message":{"id":"c2","stop_reason":"end_turn",""" +
            """"content":[{"type":"text","text":"Found 2 callers"}]}}""",
        """{"type":"user","sessionId":"s1","timestamp":"2026-10-17T10:00:06Z",""" +
            """"toolUseResult":{"agentId":"a1","status":"completed"},""" +
            """"message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"t5","content":"Done"}]}}""",
        """{"type":"assistant","sessionId":"s1","timestamp":"2026-10-17T10:00:07Z",""" +
            """"message":{"id":"p2","stop_reason":"end_turn",""" +
            """"content":[{"type":"text","text":"Done implementing."}]}}""",
    )

    private fun usageAccountingRows(): List<String> = listOf(
        """{"type":"user","sessionId":"s2","timestamp":"2026-10-17T10:00:00Z",""" +
            """"message":{"role":"user","content":"Audit module"}}""",
        """{"type":"assistant","sessionId":"s2","timestamp":"2026-10-17T10:00:01Z","costUSD":0.01,""" +
            """"message":{"id":"m-parent","usage":{"input_tokens":100,"cache_read_input_tokens":400,""" +
            """"cache_creation_input_tokens":0,"output_tokens":50},"content":[{"type":"tool_use","id":"t1","name":"Agent",""" +
            """"input":{"description":"Helper"}}]}}""",
        """{"type":"assistant","sessionId":"s2","isSidechain":true,"parent_tool_use_id":"t1",""" +
            """"timestamp":"2026-10-17T10:00:02Z","costUSD":0.002,"message":{"id":"m-child",""" +
            """"usage":{"input_tokens":20,"cache_read_input_tokens":80,"cache_creation_input_tokens":0,"output_tokens":10},""" +
            """"content":[{"type":"text","text":"Checking"}]}}""",
        """{"type":"assistant","sessionId":"s2","isSidechain":true,"parent_tool_use_id":"t1",""" +
            """"timestamp":"2026-10-17T10:00:03Z","costUSD":0.005,"message":{"id":"m-child",""" +
            """"usage":{"input_tokens":20,"cache_read_input_tokens":80,"cache_creation_input_tokens":0,"output_tokens":30},""" +
            """"content":[]}}""",
        """{"type":"assistant","sessionId":"s2","isSidechain":true,"parent_tool_use_id":"t1",""" +
            """"timestamp":"2026-10-17T10:00:04Z","costUSD":0.01,"message":{"id":"m-parent",""" +
            """"usage":{"input_tokens":100,"cache_read_input_tokens":400,"cache_creation_input_tokens":0,"output_tokens":50},""" +
            """"content":[]}}""",
    )

    private fun externalParentRows(): List<String> = listOf(
        """{"type":"user","timestamp":"2026-10-17T10:00:00Z",""" +
            """"message":{"role":"user","content":"Check calls"}}""",
        """{"type":"assistant","timestamp":"2026-10-17T10:00:01Z","message":{"id":"m1",""" +
            """"content":[{"type":"tool_use","id":"t5","name":"Agent",""" +
            """"input":{"description":"Explore","prompt":"Find calls"}}]}}""",
        """{"type":"user","timestamp":"2026-10-17T10:00:10Z",""" +
            """"toolUseResult":{"agentId":"a1","status":"completed"},""" +
            """"message":{"role":"user",""" +
            """"content":[{"type":"tool_result","tool_use_id":"t5","content":"Done"}]}}""",
    )

    private fun externalChildRows(): List<String> = listOf(
        """{"type":"user","isSidechain":true,"agentId":"a1","timestamp":"2026-10-17T10:00:02Z",""" +
            """"message":{"role":"user","content":"Find calls"}}""",
        """{"type":"assistant","isSidechain":true,"agentId":"a1",""" +
            """"timestamp":"2026-10-17T10:00:03Z","message":{"id":"n1",""" +
            """"content":[{"type":"tool_use","id":"u1","name":"Grep",""" +
            """"input":{"pattern":"dispatch("}}]}}""",
    )
}
