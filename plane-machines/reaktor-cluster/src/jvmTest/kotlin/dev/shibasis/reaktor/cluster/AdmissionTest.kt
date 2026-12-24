package dev.shibasis.reaktor.cluster

import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import kotlin.test.*

class AdmissionTest {
    private val at = 1_793_480_000_000L
    private val gib = 1_073_741_824L

    @Test fun defaultsKeepTodaysCountsAndHeadlessRouting() {
        val config = AdmissionConfig()
        assertEquals(1, config.localSlots)
        assertEquals(2, config.workerSlots)
        assertEquals(6, config.localWorkers)
        assertEquals(10, config.workerParallelism(0, false))
        assertEquals(6, config.workerParallelism(1, true))
        assertFalse(config.headlessOnWorker)
        assertEquals(4, config.localReserveCores)
        assertEquals(12 * gib, config.localReserveBytes)
    }

    @Test fun requesterReadsOnlyTheIdentityAllowListAndRecordsNoOtherEnvironmentValues() {
        val names = mutableListOf<String>()
        val requester = requesterIdentity("cluster-admission", { name -> names += name; when (name) { "CODEX_THREAD_ID" -> "fixture-thread"; else -> error("Unexpected environment read") } }, 19)
        assertEquals(listOf("CODEX_THREAD_ID"), names)
        assertEquals(Requester("Codex", "cluster-admission", 19, "fixture-thread"), requester)
        val absent = mutableListOf<String>()
        assertNull(requesterIdentity(environment = { absent += it; null }).seat)
        assertEquals(listOf("CODEX_THREAD_ID", "CODEX_SESSION_ID", "CLAUDE_CODE_SESSION_ID", "CLAUDE_SESSION_ID"), absent)
        assertEquals("ClaudeCode", requesterIdentity(environment = { if (it == "CLAUDE_SESSION_ID") "fixture-claude" else null }).seat)
        assertNull(requesterIdentity(environment = { "invalid identity with spaces" }).session)
    }

    @Test fun jobReadersKeepLegacyUnknownRequesterAndDecodeTheAdditiveSession() = temporary { root ->
        val logs = Files.createDirectories(root.resolve("logs"))
        Files.writeString(logs.resolve("recorded.json"), buildJsonObject {
            put("exit_code", 0)
            put("owner", buildJsonObject { put("seat", "Codex"); put("session", "fixture-thread"); put("plan_item", "cluster-admission"); put("pid", 19) })
        }.toString())
        assertEquals(Requester("Codex", "cluster-admission", 19, "fixture-thread"), ClusterReader(root, now = { at }).jobs(since = 0).jobs.single().requester)
        Files.writeString(logs.resolve("legacy.json"), "{\"exit_code\":0}")
        assertNull(ClusterReader(root, now = { at }).jobs(since = 0).jobs.first { it.id == "legacy" }.requester.session)
    }

    @Test fun workflowWireShapeRoundTripsThroughTheGraphShape() {
        val document = """{"id":"delivery","title":"Delivery","stages":[{"id":"build","title":"Build","action":"Run","agent":"worker","state":"Completed"},{"id":"check","title":"Verify","action":"Check"}],"edges":[{"from":"build","to":"check","condition":"Success"}]}"""
        val workflow = Json.decodeFromString(ClusterWorkflowCodec, document)
        assertEquals("delivery", workflow.scopes.single().id)
        assertEquals(listOf("build", "check"), workflow.nodes.map { it.id })
        assertEquals("Success", workflow.routes.single().exit)
        val wire = Json.parseToJsonElement(Json.encodeToString(ClusterWorkflowCodec, workflow)).jsonObject
        assertEquals(2, wire.getValue("stages").jsonArray.size)
        assertEquals(Json.parseToJsonElement(document), wire)
    }

    private inline fun temporary(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("cluster-admission-")
        try { block(root) } finally { assertTrue(root.toFile().deleteTreeSafely(within = root.parent.toFile())) }
    }
}
