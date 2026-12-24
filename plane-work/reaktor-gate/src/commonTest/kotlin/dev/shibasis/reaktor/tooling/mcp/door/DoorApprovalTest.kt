package dev.shibasis.reaktor.tooling.mcp.door

import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.SafetyClass
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DoorApprovalTest {
    private val minimal = """{"id":"approval-1","fingerprint":"f1","provider":"gradle","call":"gradle.build",""" +
        """"effect":"SourceWrite","arguments":{},"requestedAtEpochMillis":1000,"expiresAtEpochMillis":61000}"""

    private fun read(text: String) = Json.decodeFromString(DoorApproval.serializer(), text)

    @Test
    fun anApprovalWithOnlyTheRequiredFieldsIsPendingAndUndecided() {
        assertEquals(
            DoorApproval(
                id = "approval-1",
                fingerprint = "f1",
                provider = "gradle",
                call = "gradle.build",
                effect = SafetyClass.SourceWrite,
                arguments = JsonObject(emptyMap()),
                requestedAtEpochMillis = 1000,
                expiresAtEpochMillis = 61000,
            ),
            read(minimal),
        )
    }

    @Test
    fun aDecidedApprovalSurvivesTheWire() {
        val approval = DoorApproval(
            id = "approval-2",
            fingerprint = "f2",
            seat = "planner",
            provider = "cloudflare",
            call = "cloudflare.deploy",
            effect = SafetyClass.ProductionReversibleWrite,
            arguments = buildJsonObject {
                put("worker", "web")
                put("retries", 2)
            },
            requestedAtEpochMillis = 1_000,
            expiresAtEpochMillis = 61_000,
            state = DoorApproval.State.Approved,
            decidedBy = "owner",
            confirmationPhrase = "deploy web",
            caller = CallCaller(seat = "planner", runId = "run-7", principal = "agent:claude"),
        )
        val text = Json.encodeToString(DoorApproval.serializer(), approval)
        assertTrue("\"state\":\"Approved\"" in text)
        assertTrue("\"effect\":\"ProductionReversibleWrite\"" in text)
        assertEquals(approval, read(text))
    }

    @Test
    fun approvalsStoredUnderTheOldEffectNamesStillRead() {
        listOf(
            "Read" to SafetyClass.LiveRead,
            "Write" to SafetyClass.ProductionReversibleWrite,
            "SourceRead" to SafetyClass.ReadOnly,
        ).forEach { (old, effect) ->
            assertEquals(effect, read(minimal.replace("\"SourceWrite\"", "\"$old\"")).effect)
        }
    }

    @Test
    fun statesKeepTheirNamesOnTheWire() {
        assertEquals(
            listOf("Pending", "Approved", "Denied", "Used", "Expired"),
            DoorApproval.State.entries.map { it.name },
        )
        assertEquals(DoorApproval.State.Used, read(minimal.dropLast(1) + ",\"state\":\"Used\"}").state)
        assertEquals(CallerProof.UnsignedAgent, read(minimal).callerProof)
    }
}
