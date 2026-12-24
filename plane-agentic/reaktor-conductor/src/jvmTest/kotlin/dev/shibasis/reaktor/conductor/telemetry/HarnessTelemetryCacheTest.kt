package dev.shibasis.reaktor.conductor.telemetry

import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HarnessTelemetryCacheTest {
    private val temporary = File(System.getProperty("java.io.tmpdir"))

    @Test
    fun repeatedScanHitsStatCacheAndInvalidatesOnAppend() {
        HarnessTelemetryScanner.clearCache()
        val home = Files.createTempDirectory("telemetry-cache-test").toFile()
        try {
            val workspace = File(home, "work/app").apply { mkdirs() }
            val claudeLog = File(home, ".claude/projects/demo/session.jsonl").apply { parentFile.mkdirs() }
            val firstLine = """{"type":"assistant","sessionId":"s1","cwd":"${workspace.canonicalPath}","timestamp":"2026-11-10T10:00:00Z","message":{"id":"msg_1","model":"claude-sonnet-4-6","usage":{"input_tokens":100,"cache_read_input_tokens":400,"output_tokens":20}}}"""
            claudeLog.writeText("$firstLine\nnot-json\n")

            val convId = "11111111-2222-3333-4444-555555555555"
            File(home, ".gemini/antigravity/cache").apply { mkdirs() }
                .resolve("last_conversations.json")
                .writeText("""{"${workspace.canonicalPath}":"$convId"}""")
            val geminiLog = File(home, ".gemini/antigravity/brain/$convId/.system_generated/logs/transcript.jsonl")
                .apply { parentFile.mkdirs() }
            geminiLog.writeText(
                """{"step_index":1,"type":"PLANNER_RESPONSE","created_at":"2026-11-10T11:00:00Z","input_tokens":50,"cache_read_tokens":150,"output_tokens":10}""" + "\n"
            )

            val since = Instant.parse("2026-11-09T00:00:00Z").toEpochMilli()
            val until = Instant.parse("2026-11-12T00:00:00Z").toEpochMilli()

            val first = HarnessTelemetryScanner.scan(home, since, until, workspace)
            val (hits1, misses1) = HarnessTelemetryScanner.cacheStats()
            assertEquals(2, first.requests.size)
            assertEquals(1, first.malformedLines)
            assertEquals(0L, hits1)
            assertTrue(misses1 >= 3L)

            val second = HarnessTelemetryScanner.scan(home, since, until, workspace)
            val (hits2, misses2) = HarnessTelemetryScanner.cacheStats()
            assertEquals(first, second)
            assertTrue(hits2 >= 3L)
            assertEquals(misses1, misses2)

            // Narrower time window still hits cache and filters accurately.
            val mid = Instant.parse("2026-11-10T10:30:00Z").toEpochMilli()
            val narrow = HarnessTelemetryScanner.scan(home, mid, until, workspace)
            val (hits3, misses3) = HarnessTelemetryScanner.cacheStats()
            assertEquals(1, narrow.requests.size)
            assertEquals("$convId:1", narrow.requests.single().requestId)
            assertTrue(hits3 > hits2)
            assertEquals(misses2, misses3)

            // Appending a new request invalidates only the modified file.
            val secondLine = """{"type":"assistant","sessionId":"s1","cwd":"${workspace.canonicalPath}","timestamp":"2026-11-10T12:00:00Z","message":{"id":"msg_2","model":"claude-sonnet-4-6","usage":{"input_tokens":300,"output_tokens":40}}}"""
            claudeLog.appendText("$secondLine\n")

            val updated = HarnessTelemetryScanner.scan(home, since, until, workspace)
            val (hits4, misses4) = HarnessTelemetryScanner.cacheStats()
            assertEquals(3, updated.requests.size)
            assertEquals(1, updated.malformedLines)
            assertEquals(misses3 + 1L, misses4)
            assertTrue(hits4 >= hits3 + 2L)
        } finally {
            home.deleteTreeSafely(within = temporary)
        }
    }
}
