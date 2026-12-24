package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.board.AgentWorkspaceJson
import dev.shibasis.reaktor.conductor.workspace.mcp.federatedPlanRead
import dev.shibasis.reaktor.mcp.McpTool
import dev.shibasis.reaktor.tooling.operation.jsonSchema
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat

internal const val WorkspacePlanChunkOperation = "agent_plan_document_chunk"
private const val ChunkBytes = 256 * 1024

@Serializable
internal data class WorkspacePlanChunkRequest(val thread: String, val offset: Int = 0)

@Serializable
internal data class WorkspacePlanChunk(
    val revision: Long,
    val totalBytes: Int,
    val sha256: String,
    val offset: Int,
    val chunk: String,
    val nextOffset: Int? = null,
    val incarnation: String = "",
)

internal fun agentPlanChunkTool(
    workspace: AgentWorkspace,
    planDocument: (WorkPlan, Boolean) -> JsonElement,
): McpTool = McpTool(
    WorkspacePlanChunkOperation,
    "Read an authenticated desktop workspace plan with its history as SHA-256 sealed UTF-8 byte chunks encoded in Base64.",
    WorkspacePlanChunkRequest.serializer().descriptor.jsonSchema(),
    readOnly = true,
    idempotent = true,
) { args ->
    require(args.keys.all { it == "thread" || it == "offset" }) { "Expected a plan thread and optional byte offset" }
    val request = AgentWorkspaceJson.decodeFromJsonElement(WorkspacePlanChunkRequest.serializer(), args)
    require(request.offset >= 0 && request.offset % ChunkBytes == 0) { "Invalid plan chunk offset" }
    val plan = if (workspace.plans.plan(request.thread) != null) {
        workspace.plans.read(request.thread).plan
    } else {
        federatedPlanRead(workspace, request.thread, null, null)?.plan ?: workspace.plans.read(request.thread).plan
    }
    val bytes = planDocument(plan, true).toString().encodeToByteArray()
    val offset = request.offset.takeIf { it < bytes.size } ?: 0
    val end = offset + minOf(ChunkBytes, bytes.size - offset)
    val answer = WorkspacePlanChunk(
        revision = plan.revision,
        totalBytes = bytes.size,
        sha256 = sha256(bytes),
        offset = offset,
        chunk = Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, end)),
        nextOffset = end.takeIf { it < bytes.size },
    )
    AgentWorkspaceJson.encodeToJsonElement(WorkspacePlanChunk.serializer(), answer)
}

suspend fun readOwnerWorkPlan(thread: String, call: suspend (String, JsonObject) -> JsonElement): WorkPlan {
    repeat(3) { readPlanDocument(thread, call)?.let { return it } }
    error("The workspace owner or plan revision kept changing during the read")
}

private suspend fun readPlanDocument(thread: String, call: suspend (String, JsonObject) -> JsonElement): WorkPlan? {
    suspend fun fetch(offset: Int): WorkspacePlanChunk {
        val request = AgentWorkspaceJson.encodeToJsonElement(
            WorkspacePlanChunkRequest.serializer(), WorkspacePlanChunkRequest(thread, offset),
        ) as JsonObject
        return AgentWorkspaceJson.decodeFromJsonElement(
            WorkspacePlanChunk.serializer(), call(WorkspacePlanChunkOperation, request),
        )
    }

    val first = fetch(0)
    check(first.incarnation.isNotBlank()) { "The plan chunk did not identify its owner" }
    val document = ByteArrayOutputStream()
    var page = first
    while (true) {
        if (page.incarnation != first.incarnation || page.revision != first.revision) return null
        check(page.totalBytes == first.totalBytes && page.sha256 == first.sha256) { "The plan document changed during the read" }
        check(page.offset == document.size() && page.offset in 0 until first.totalBytes) { "Invalid plan chunk offset" }
        val bytes = Base64.getDecoder().decode(page.chunk)
        val size = minOf(ChunkBytes, first.totalBytes - page.offset)
        check(bytes.size == size) { "Invalid plan chunk length" }
        document.write(bytes)
        val next = document.size().takeIf { it < first.totalBytes }
        check(page.nextOffset == next) { "Invalid next plan chunk offset" }
        if (next == null) break
        page = fetch(next)
    }

    val bytes = document.toByteArray()
    check(sha256(bytes) == first.sha256) { "The plan document failed SHA-256 verification" }
    return AgentWorkspaceJson.decodeFromString(WorkPlan.serializer(), bytes.decodeToString(throwOnInvalidSequence = true)).also {
        check(it.thread == thread && it.revision == first.revision) { "The workspace returned a different plan" }
    }
}

private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
