package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.AgentKind
import dev.shibasis.reaktor.conductor.AgentUsageLimit
import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.RuntimeKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AgentKindJsonTest {
    @Test fun everyRuntimeIsWrittenUnderTheNameTheEnumWrote() {
        RuntimeKind.entries.forEach { runtime ->
            val seat = ConductorJson.encodeToString(TaskSeat.serializer(), TaskSeat(runtime))
            assertEquals("""{"agent":"${runtime.name}"}""", seat)
            assertEquals(runtime, ConductorJson.decodeFromString(TaskSeat.serializer(), seat).agent?.runtime)
            val limit = ConductorJson.encodeToString(AgentUsageLimit.serializer(), AgentUsageLimit(runtime, "limit"))
            assertEquals("""{"provider":"${runtime.name}","code":"limit"}""", limit)
        }
    }

    @Test fun aGraphEnvelopeListsItsAgentsByName() {
        val envelope = TaskEnvelope(agents = listOf(RuntimeKind.Codex.kind, RuntimeKind.ClaudeCode.kind))
        val json = ConductorJson.encodeToString(TaskEnvelope.serializer(), envelope)
        assertEquals("""{"agents":["Codex","ClaudeCode"]}""", json)
        assertEquals(envelope, ConductorJson.decodeFromString(TaskEnvelope.serializer(), json))
    }

    @Test fun aGraphSummaryListsItsAgentsByName() {
        val summary = TaskGraphSummary("G1", "Land", TaskGraphStatus.Running, 1, 2, 0, 1, 0, 0,
            listOf(RuntimeKind.Gemini.kind, RuntimeKind.Codex.kind), 0, null, null, 0, 0)
        val json = ConductorJson.encodeToString(TaskGraphSummary.serializer(), summary)
        assertEquals("""{"id":"G1","title":"Land","status":"Running","revision":1,"tasks":2,"finished":0,"running":1,""" +
            """"waiting":0,"failed":0,"agents":["Gemini","Codex"],"tokensUsed":0,"changedSinceApproval":0,"updatedAt":0}""", json)
        assertEquals(summary, ConductorJson.decodeFromString(TaskGraphSummary.serializer(), json))
    }

    @Test fun anAgentNoRuntimeKnowsIsReadButRefusedWhenItRuns() {
        val seat = ConductorJson.decodeFromString(TaskSeat.serializer(), """{"agent":"Someday"}""")
        assertEquals(AgentKind("Someday"), seat.agent)
        assertFailsWith<IllegalArgumentException> { seat.agent?.runtime }
    }
}
