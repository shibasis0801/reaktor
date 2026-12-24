package dev.shibasis.reaktor.tooling.mcp.output

import dev.shibasis.reaktor.tooling.mcp.door.ResultGate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DisclosureTest {
    @Test
    fun arbitraryProjectionsAreCleanedBeforeTheyCanBeMirrored() {
        val confidential = buildJsonObject {
            put("classification", "Restricted")
            put("artifact", "unprintable")
        }
        val rows = JsonArray(listOf(confidential, buildJsonObject {
            put("access_token", "unprintable")
            put("count", 17)
        }))
        for (field in listOf("structuredContent", "error", "logs", "progress", "exports", "artifacts", "_meta")) {
            val reply = buildJsonObject {
                put(field, rows)
                put("text", rows.toString())
                put("message", "Bearer unprintable")
            }
            val safe = ResultGate.apply(reply, 4096)
            assertFalse(safe.truncated)
            assertFalse("unprintable" in safe.result.toString())
            assertTrue("17" in safe.result.getValue(field).toString())
            assertTrue(safe.redactions >= 3)
        }
        val duplicated = buildJsonObject {
            put("content", "unprintable")
            put("structuredContent", rows)
        }
        assertFalse("unprintable" in ResultGate.apply(duplicated, 4096).result.toString())
    }

    @Test
    fun classifiedLogDataAndPartialJsonCannotLeakThroughTextClipping() {
        val classified = """{"classification":"private","detail":"unprintable"}"""
        assertFalse("unprintable" in ResultGate.text(classified))
        assertFalse("unprintable" in ResultGate.text("ERROR $classified"))
        val conflicting = buildJsonObject {
            put("classification", "Public")
            put("data_class", "Private")
            put("value", "unprintable")
        }
        assertFalse("unprintable" in ResultGate.apply(conflicting, 128).result.toString())
        assertFalse("unprintable" in ResultGate.text("""failure {"access_token": "unprintable""", 64))
        val clipped = ResultGate.text("🙂".repeat(100), 15)
        assertTrue(clipped.encodeToByteArray().size <= 15)
        assertFalse('�' in clipped)
    }

    @Test
    fun secretParameterSchemasRemainValidWithoutLeakingExamplesOrDefaults() {
        val schema = buildJsonObject {
            put("properties", buildJsonObject {
                put("token", buildJsonObject {
                    put("type", "string")
                    put("default", "hidden")
                })
                put("api_key", "hidden")
            })
        }
        val result = ResultGate.apply(schema, 1024).result
        assertFalse("hidden" in result.toString())
        val token = result.getValue("properties").jsonObject.getValue("token").jsonObject
        assertEquals(JsonPrimitive("string"), token["type"])
    }

    @Test
    fun theBudgetCountsAllKeysPunctuationEscapesAndUtf8IncludingImages() {
        val reply = buildJsonObject {
            put("images", JsonArray(List(30) { JsonPrimitive("😺\n\"\\") }))
            put("other", "界".repeat(10))
        }
        val size = reply.toString().encodeToByteArray().size
        assertEquals(reply, ResultGate.apply(reply, size).result)
        for (budget in listOf(2, 127, size - 1)) {
            val cut = ResultGate.apply(reply, budget)
            assertTrue(cut.truncated)
            assertTrue(cut.result.toString().encodeToByteArray().size <= budget)
        }
    }

    @Test
    fun excessiveNestingAndRpcErrorsFailClosedWithCorrelation() {
        val nested = (1..100).fold(JsonObject(emptyMap())) { item, _ -> JsonObject(mapOf("deep" to item)) }
        val response = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 42)
            put("result", nested)
        }
        val error = ResultGate.rpc(response, 512).jsonObject
        assertEquals(JsonPrimitive(42), error["id"])
        assertTrue("error" in error)
        assertFalse("deep" in error.toString())
    }

    @Test
    fun restrictedObjectsInArraysPreserveSummaryEnvelopeAndRedactSensitiveFields() {
        val sensitiveRun = buildJsonObject {
            put("id", "run-123")
            put("taskId", "db/session/read")
            put("taskTitle", "Session query")
            put("environment", "prod")
            put("status", "Succeeded")
            put("startedAtMillis", 1_000L)
            put("finishedAtMillis", 2_000L)
            put("exitCode", 0)
            put("sensitive", true)
            put("failure", "secret-error-detail")
            put("artifacts", JsonArray(listOf(buildJsonObject { put("path", "/secret/dump.csv") })))
            put("events", JsonArray(listOf(buildJsonObject { put("text", "secret-row-value") })))
        }
        val response = buildJsonObject {
            put("runs", JsonArray(listOf(sensitiveRun)))
        }

        val gated = ResultGate.apply(response, 4096)
        assertFalse(gated.truncated)
        assertTrue(gated.redactions >= 3)
        assertFalse("secret-error-detail" in gated.result.toString())
        assertFalse("secret-row-value" in gated.result.toString())
        assertFalse("/secret/dump.csv" in gated.result.toString())

        val redactedRun = gated.result.getValue("runs").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("run-123"), redactedRun["id"])
        assertEquals(JsonPrimitive("db/session/read"), redactedRun["taskId"])
        assertEquals(JsonPrimitive("Session query"), redactedRun["taskTitle"])
        assertEquals(JsonPrimitive("prod"), redactedRun["environment"])
        assertEquals(JsonPrimitive("Succeeded"), redactedRun["status"])
        assertEquals(JsonPrimitive(1_000L), redactedRun["startedAtMillis"])
        assertEquals(JsonPrimitive(2_000L), redactedRun["finishedAtMillis"])
        assertEquals(JsonPrimitive(0), redactedRun["exitCode"])
        assertEquals(JsonPrimitive(true), redactedRun["sensitive"])
        assertEquals(JsonPrimitive("[withheld]"), redactedRun["failure"])
        assertEquals(JsonPrimitive("[withheld]"), redactedRun["artifacts"])
        assertEquals(JsonPrimitive("[withheld]"), redactedRun["events"])
    }
}
