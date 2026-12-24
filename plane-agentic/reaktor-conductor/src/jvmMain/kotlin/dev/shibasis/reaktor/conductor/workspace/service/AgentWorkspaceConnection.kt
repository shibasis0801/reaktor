package dev.shibasis.reaktor.conductor.workspace.service

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.appserver.AgentRuntimes
import dev.shibasis.reaktor.conductor.cli.AgentBundle
import dev.shibasis.reaktor.conductor.cli.AntigravityGrants
import dev.shibasis.reaktor.conductor.cli.CliCapabilities
import dev.shibasis.reaktor.conductor.placement.ExecutionPreflight
import dev.shibasis.reaktor.conductor.subject.WorkSubject
import dev.shibasis.reaktor.conductor.workspace.AgentAttachment
import dev.shibasis.reaktor.conductor.workspace.AgentRunControl
import dev.shibasis.reaktor.conductor.workspace.AgentRunRecord
import dev.shibasis.reaktor.conductor.workspace.AgentSubmission
import dev.shibasis.reaktor.conductor.workspace.AgentTasksPage
import dev.shibasis.reaktor.conductor.workspace.AgentTranscript
import dev.shibasis.reaktor.conductor.workspace.AgentWorkspace
import dev.shibasis.reaktor.conductor.workspace.AgentWorkspaceInfo
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardDraft
import dev.shibasis.reaktor.conductor.workspace.BoardEntry
import dev.shibasis.reaktor.conductor.workspace.BoardPage
import dev.shibasis.reaktor.conductor.workspace.BoardPatch
import dev.shibasis.reaktor.conductor.workspace.BoardStage
import dev.shibasis.reaktor.conductor.workspace.BoardTask
import dev.shibasis.reaktor.conductor.workspace.TaskGraph
import dev.shibasis.reaktor.conductor.workspace.TaskGraphDraft
import dev.shibasis.reaktor.conductor.workspace.TaskGraphOp
import dev.shibasis.reaktor.conductor.workspace.TaskGraphPatch
import dev.shibasis.reaktor.conductor.workspace.TaskGraphSummary
import dev.shibasis.reaktor.conductor.workspace.TaskGraphView
import dev.shibasis.reaktor.conductor.workspace.TaskOutcome
import dev.shibasis.reaktor.conductor.workspace.TaskRecoveryAction
import dev.shibasis.reaktor.conductor.workspace.TaskReport
import dev.shibasis.reaktor.conductor.workspace.actor
import dev.shibasis.reaktor.conductor.workspace.atomicWrite
import dev.shibasis.reaktor.conductor.workspace.board.AgentWorkspaceJson
import dev.shibasis.reaktor.conductor.workspace.digest
import dev.shibasis.reaktor.conductor.workspace.execution.TaskGraphTemplate
import dev.shibasis.reaktor.conductor.workspace.hybrid.AgentRemoteProfile
import dev.shibasis.reaktor.conductor.workspace.hybrid.AgentRemoteWorkspace
import dev.shibasis.reaktor.conductor.workspace.hybrid.HybridConnector
import dev.shibasis.reaktor.conductor.workspace.mcp.agentWorkspaceTools
import dev.shibasis.reaktor.conductor.workspace.of
import dev.shibasis.reaktor.conductor.workspace.privateDirectory
import dev.shibasis.reaktor.conductor.workspace.store.AgentRunbook
import dev.shibasis.reaktor.conductor.workspace.taskgraph.definition
import dev.shibasis.reaktor.io.network.middleware
import dev.shibasis.reaktor.mcp.McpTool
import dev.shibasis.reaktor.mcp.REAKTOR_MCP_MAX_REQUEST_BYTES
import dev.shibasis.reaktor.mcp.REAKTOR_MCP_PROTOCOL_VERSION
import dev.shibasis.reaktor.mcp.REAKTOR_MCP_PROTOCOL_VERSIONS
import dev.shibasis.reaktor.tooling.SupervisedProcessExecutor
import dev.shibasis.reaktor.tooling.mcp.LoopbackMcpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Serializable
private data class AgentEndpoint(val version: Int, val workspaceRoot: String, val port: Int, val token: String,
    val processId: Long, val incarnation: String, val catalogDigest: String, val hostKind: String,
    val invocationVersion: Int? = null)

/** Both embedded and external hosts attach to the same authenticated operation owner. */
class AgentWorkspaceConnection private constructor(
    @Volatile private var endpoint: AgentEndpoint,
    val discoveryFile: Path,
    val ownsService: Boolean,
    private val remote: AgentRemoteWorkspace? = null,
    private val closeOwner: () -> Unit = {},
    /** The ChatGPT planning surface this process is serving, when it was asked to serve one. */
    val hybridConnector: HybridConnector? = null,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private class TransferGate(val mutex: Mutex = Mutex(), var active: Int = 0)
    private val runTransfers = ConcurrentHashMap<String, TransferGate>()
    internal val activeRunTransferCount: Int get() = runTransfers.size
    private val heldRuns = LinkedHashMap<String, AgentRunRecord>()
    private var heldRunBytes = 0L
    private var heldIncarnation: String? = null
    private val receivedBytes = AtomicLong()
    private val receivedUpdates = AtomicLong()
    internal val receivedRunBytes get() = receivedBytes.get()
    internal val receivedRunUpdates get() = receivedUpdates.get()
    @Volatile private var pinnedIncarnation: String? = null
    @Volatile private var protocolVersion = REAKTOR_MCP_PROTOCOL_VERSION
    private val ownerDir: Path? = discoveryFile.parent?.toAbsolutePath()?.normalize()
    @Volatile private var endpointFileStamp: Pair<Long, Long>? = discoveryFileStamp(discoveryFile)
    val url: String get() = if (remote == null) "http://127.0.0.1:${endpoint.port}/mcp" else "ssh workspace"
    val workspaceRoot: String get() = endpoint.workspaceRoot
    val incarnation: String get() { refreshEndpoint(); return endpoint.incarnation }
    private val kernelClient = lazy { KernelClient(this) }
    private val contractHttp = lazy {
        io.ktor.client.HttpClient(io.ktor.client.engine.okhttp.OkHttp) {
            middleware()
            install(io.ktor.client.plugins.logging.Logging) { level = io.ktor.client.plugins.logging.LogLevel.NONE }
        }
    }
    val kernel: KernelClient get() = kernelClient.value

    fun contractLink(): dev.shibasis.reaktor.service.contract.Link {
        refreshEndpoint()
        check(remote == null) { "This workspace connection does not offer an HTTP contract carrier" }
        val owner = endpoint
        val ownerDir = discoveryFile.parent.toAbsolutePath().normalize()
        if (LocalOwners[ownerDir]?.incarnation == owner.incarnation) {
            return InProcessContractLink(ownerDir, owner, kotlin.time.Duration.parse("35s"))
        }
        return dev.shibasis.reaktor.service.contract.HttpLink("http://127.0.0.1:${owner.port}", client = contractHttp.value,
            deadline = kotlin.time.Duration.parse("35s")).apply {
            intercept(object : dev.shibasis.reaktor.service.contract.Interceptor {
                override val position: Int get() = dev.shibasis.reaktor.service.contract.Position.Security
                override val sides get() = setOf(dev.shibasis.reaktor.service.contract.Side.Client)
                override suspend fun <In, R> intercept(exchange: dev.shibasis.reaktor.service.contract.Exchange<In, R>, next: dev.shibasis.reaktor.service.contract.Next<In, R>): R {
                    val caller = exchange.attributes[dev.shibasis.reaktor.tooling.operation.OperationGate.CallerAttribute] as? dev.shibasis.reaktor.tooling.CallCaller
                        ?: dev.shibasis.reaktor.service.contract.reject(403, "Authenticated caller required")
                    exchange.metadata["Authorization"] = "Bearer ${owner.token}"
                    exchange.metadata[dev.shibasis.reaktor.tooling.kernel.KernelApi.WorkspaceHeader] = owner.workspaceRoot
                    exchange.metadata[dev.shibasis.reaktor.tooling.kernel.KernelApi.CallerHeader] = Base64.getUrlEncoder().withoutPadding().encodeToString(
                        dev.shibasis.reaktor.tooling.operation.OperationJson.encodeToString(dev.shibasis.reaktor.tooling.CallCaller.serializer(), caller).toByteArray(Charsets.UTF_8))
                    (exchange.attributes[dev.shibasis.reaktor.tooling.operation.OperationGate.RequestIdAttribute] as? String)?.let {
                        exchange.metadata[dev.shibasis.reaktor.service.contract.Metadata.IdempotencyKey] = it
                    }
                    return next(exchange)
                }
            })
        }
    }

    private inner class InProcessContractLink(
        private val ownerDir: Path,
        private val owner: AgentEndpoint,
        deadline: kotlin.time.Duration,
    ) : dev.shibasis.reaktor.service.contract.Link(deadline) {
        override val transport: String get() = "local"

        override suspend fun <In, Out> transmit(
            operation: dev.shibasis.reaktor.service.contract.Call<In, Out>,
            exchange: dev.shibasis.reaktor.service.contract.Exchange<In, Out>,
        ): Out {
            if (closed.get()) {
                throw dev.shibasis.reaktor.service.contract.Unavailable("Connection is closed", 503, notExecuted = true)
            }
            val held = LocalOwners[ownerDir]?.takeIf { it.incarnation == owner.incarnation }
                ?: throw dev.shibasis.reaktor.service.contract.Unavailable(
                    "Workspace owner changed; reconnect to its current owner",
                    503,
                    notExecuted = true,
                )
            return held.operations.dispatchContract(owner.workspaceRoot, operation, exchange)
        }
    }

    suspend fun info(): AgentWorkspaceInfo = ConductorJson.decodeFromJsonElement(AgentWorkspaceInfo.serializer(), call("agent_workspace_info"))
    suspend fun localDoorApprovals(arguments: JsonObject): JsonElement {
        check(!closed.get() && remote == null) { "Door approvals require a local workspace owner" }
        val response = requireNotNull(request(buildJsonObject {
            put("workspaceRoot", endpoint.workspaceRoot)
            put("arguments", arguments)
        }.toString(), DoorApprovalsPath, Patience)).jsonObject
        response["error"]?.let { error(it.jsonPrimitive.content) }
        return response.getValue("result")
    }
    suspend fun submit(request: AgentSubmission): AgentRunRecord = decode(call("agent_submit", ConductorJson.encodeToJsonElement(AgentSubmission.serializer(), request).jsonObject))
    suspend fun preflight(request: AgentSubmission): ExecutionPreflight {
        val arguments = ConductorJson.encodeToJsonElement(AgentSubmission.serializer(), request).jsonObject
        return ConductorJson.decodeFromJsonElement(ExecutionPreflight.serializer(), call("agent_preflight", arguments))
    }
    suspend fun subject(runId: String): WorkSubject {
        val reply = call("agent_subject", buildJsonObject { put("runId", runId) })
        return ConductorJson.decodeFromJsonElement(WorkSubject.serializer(), reply)
    }
    suspend fun get(id: String): AgentRunRecord = receiveRun(id)
    suspend fun list(limit: Int = 20, offset: Int = 0): List<AgentRunRecord> = ConductorJson.decodeFromJsonElement(ListSerializer(AgentRunRecord.serializer()),
        call("agent_runs", buildJsonObject { put("limit", limit); put("offset", offset) }).jsonObject.getValue("runs"))
    suspend fun listActive(): List<AgentRunRecord> = ConductorJson.decodeFromJsonElement(ListSerializer(AgentRunRecord.serializer()),
        call("agent_active").jsonObject.getValue("runs"))
    suspend fun control(id: String): AgentRunControl = ConductorJson.decodeFromJsonElement(AgentRunControl.serializer(),
        call("agent_control", buildJsonObject { put("runId", id) }))
    suspend fun restart(id: String, expectedRevision: Long, requestId: String): AgentRunRecord = changeRun("agent_restart", buildJsonObject {
        put("runId", id); put("expectedRevision", expectedRevision); put("requestId", requestId)
    })
    fun taskChanges(query: String = ""): Flow<AgentTasksPage>? {
        refreshEndpoint()
        val held = LocalOwners[discoveryFile.parent.toAbsolutePath().normalize()] ?: return null
        if (remote != null || held.incarnation != endpoint.incarnation) return null
        return held.workspace.taskChanges(query).onEach {
            check(!closed.get()) { "Connection is closed" }
            check(LocalOwners[discoveryFile.parent.toAbsolutePath().normalize()] === held) { "Workspace owner changed. Refresh the task and review the action again." }
        }
    }

    suspend fun tasks(query: String = "", offset: Int = 0): AgentTasksPage = ConductorJson.decodeFromJsonElement(AgentTasksPage.serializer(),
        call("agent_tasks_wait", buildJsonObject { put("revision", 0); put("query", query); put("offset", offset); put("limit", 50); put("timeoutMillis", 0) }))
    suspend fun waitTasks(revision: Long, query: String = ""): AgentTasksPage = ConductorJson.decodeFromJsonElement(AgentTasksPage.serializer(),
        call("agent_tasks_wait", buildJsonObject { put("revision", revision); put("query", query); put("limit", 50) }))
    suspend fun wait(id: String, afterRevision: Long, timeoutMillis: Long = 30000): AgentRunRecord = receiveRun(id, afterRevision, timeoutMillis)
    suspend fun cancel(id: String, expectedRevision: Long? = null): AgentRunRecord = changeRun("agent_cancel", buildJsonObject {
        put("runId", id); expectedRevision?.let { put("expectedRevision", it) }
    })
    suspend fun resume(id: String, expectedRevision: Long? = null): AgentRunRecord = changeRun("agent_resume", buildJsonObject {
        put("runId", id); expectedRevision?.let { put("expectedRevision", it) }
    })

    private suspend fun changeRun(operation: String, arguments: JsonObject): AgentRunRecord {
        val first = call(operation, JsonObject(arguments + ("delta" to JsonPrimitive(true))))
        val id = first.jsonObject["record"]?.jsonObject?.get("id")?.jsonPrimitive?.content
            ?: return decode(first)
        return receiveRun(id, initial = first)
    }

    /** Re-attaches to a run after a disconnect. Observation only; never takes the execution lease. */
    suspend fun attach(runId: String): AgentAttachment {
        val value = call("agent_attach", buildJsonObject { put("runId", runId); put("delta", true) }).jsonObject
        val attachment = ConductorJson.decodeFromJsonElement(AgentAttachment.serializer(), value["attachment"] ?: value)
        return if (value["attachment"] == null) attachment else attachment.copy(run = get(runId))
    }

    private suspend fun <T> withRunTransferLock(id: String, block: suspend () -> T): T {
        val gate = requireNotNull(runTransfers.compute(id) { _, existing ->
            (existing ?: TransferGate()).also { it.active++ }
        })
        try {
            return gate.mutex.withLock { block() }
        } finally {
            runTransfers.computeIfPresent(id) { _, existing ->
                if (existing === gate && --existing.active == 0) null else existing
            }
        }
    }

    private suspend fun receiveRun(id: String, afterRevision: Long? = null, timeoutMillis: Long = 0, initial: JsonElement? = null): AgentRunRecord = withRunTransferLock(id) {
        val owner = incarnation
        var current = synchronized(heldRuns) {
            if (heldIncarnation != owner) { heldRuns.clear(); heldRunBytes = 0; heldIncarnation = owner }
            heldRuns[id]
        }
        var waiting = afterRevision
        var first = initial
        var complete: Boolean
        do {
            val value = first ?: call(if (waiting == null) "agent_run" else "agent_wait", buildJsonObject {
                put("runId", id); put("delta", true); put("held", AgentRunTransfer.held(current))
                current?.let { put("heldRevision", it.revision) }
                waiting?.let { put("afterRevision", it); put("timeoutMillis", timeoutMillis) }
            })
            first = null
            receivedBytes.addAndGet(value.toString().toByteArray(Charsets.UTF_8).size.toLong())
            receivedUpdates.incrementAndGet()
            current = AgentRunTransfer.apply(value, current)
            synchronized(heldRuns) {
                heldRuns.remove(id)?.let { heldRunBytes -= AgentRunTransfer.retainedBytes(it) }
                heldRuns[id] = current
                heldRunBytes += AgentRunTransfer.retainedBytes(requireNotNull(current))
                while (heldRuns.size > 100 || heldRunBytes > AgentRunTransfer.CacheBudget) {
                    heldRunBytes -= AgentRunTransfer.retainedBytes(requireNotNull(heldRuns.remove(heldRuns.keys.first())))
                }
            }
            complete = value.jsonObject["complete"]?.jsonPrimitive?.booleanOrNull != false
            waiting = null
        } while (!complete)
        requireNotNull(current)
    }

    /** Answers a request a provider is blocked on. Unsupported when that run holds no session. */
    suspend fun answer(runId: String, agent: String, requestId: String, decision: AgentDecision): CommandOutcome =
        ConductorJson.decodeFromJsonElement(CommandOutcome.serializer(), call("agent_answer", buildJsonObject {
            put("runId", runId); put("agent", agent); put("requestId", requestId)
            when (decision) {
                AgentDecision.Approve -> put("decision", "approve")
                is AgentDecision.Deny -> { put("decision", "deny"); decision.reason?.let { put("text", it) } }
                is AgentDecision.Answer -> { put("decision", "answer"); put("text", decision.text) }
                is AgentDecision.Answers -> { put("decision", "answers"); put("answers", buildJsonObject {
                    decision.values.forEach { (id, values) -> put(id, JsonArray(values.map(::JsonPrimitive))) }
                }) }
                is AgentDecision.Form -> { put("decision", "form"); put("form", decision.values) }
            }
        }))

    suspend fun steer(runId: String, agent: String, text: String, expectedTurn: String? = null): CommandOutcome =
        ConductorJson.decodeFromJsonElement(CommandOutcome.serializer(), call("agent_steer", buildJsonObject {
            put("runId", runId); put("agent", agent); put("text", text)
            expectedTurn?.let { put("expectedTurn", it) }
        }))
    suspend fun transcript(id: String, before: Int? = null, limit: Int = 20): AgentTranscript = ConductorJson.decodeFromJsonElement(AgentTranscript.serializer(),
        call("agent_transcript", buildJsonObject { put("threadId", id); before?.let { put("before", it) }; put("limit", limit) }))

    suspend fun board(query: String = ""): BoardPage = ConductorJson.decodeFromJsonElement(BoardPage.serializer(),
        call("agent_board", buildJsonObject { put("query", query) }))
    suspend fun boardTask(id: String): BoardEntry = boardEntry(call("agent_board_task", buildJsonObject { put("taskId", id) }))
    suspend fun createBoardTask(draft: BoardDraft, by: BoardActor): BoardEntry = boardEntry(call("agent_board_create",
        JsonObject(AgentWorkspaceJson.encodeToJsonElement(BoardDraft.serializer(), draft).jsonObject + ("by" to actor(by)))))
    suspend fun updateBoardTask(id: String, patch: BoardPatch, by: BoardActor, revision: Long? = null): BoardEntry = boardEntry(call("agent_board_update",
        JsonObject(ConductorJson.encodeToJsonElement(BoardPatch.serializer(), patch).jsonObject + buildJsonObject {
            put("taskId", id); put("by", actor(by)); revision?.let { put("revision", it) }
        })))
    suspend fun moveBoardTask(id: String, stage: BoardStage, by: BoardActor, revision: Long? = null): BoardEntry = boardEntry(call("agent_board_move", buildJsonObject {
        put("taskId", id); put("stage", stage.name); put("by", actor(by)); revision?.let { put("revision", it) }
    }))
    suspend fun linkBoardWork(id: String, work: String, linked: Boolean, by: BoardActor): BoardEntry = boardEntry(call("agent_board_link", buildJsonObject {
        put("taskId", id); put("work", work); put("linked", linked); put("by", actor(by))
    }))
    suspend fun taskGraphs(): List<TaskGraphSummary> = ConductorJson.decodeFromJsonElement(ListSerializer(TaskGraphSummary.serializer()),
        call("agent_taskgraph_list").jsonObject.getValue("graphs"))
    suspend fun graphTemplates(): List<TaskGraphTemplate> = ConductorJson.decodeFromJsonElement(ListSerializer(TaskGraphTemplate.serializer()),
        call("agent_taskgraph_templates").jsonObject.getValue("templates"))

    suspend fun saveGraphTemplate(id: String, draft: TaskGraphDraft, by: BoardActor, expectedRevision: String? = null): TaskGraphTemplate =
        ConductorJson.decodeFromJsonElement(TaskGraphTemplate.serializer(), call("agent_taskgraph_template_save", buildJsonObject {
            put("id", id); put("draft", AgentWorkspaceJson.encodeToJsonElement(TaskGraphDraft.serializer(), draft)); put("by", actor(by))
            expectedRevision?.let { put("expectedRevision", it) }
        }))

    suspend fun convertGraphTemplate(book: AgentRunbook, id: String, by: BoardActor, expectedRevision: String? = null): TaskGraphTemplate =
        ConductorJson.decodeFromJsonElement(TaskGraphTemplate.serializer(), call("agent_taskgraph_template_convert", buildJsonObject {
            put("runbook", book.definition.id); put("revision", book.revision); put("id", id); put("by", actor(by))
            expectedRevision?.let { put("expectedRevision", it) }
        }))

    suspend fun taskGraph(id: String): TaskGraphView = ConductorJson.decodeFromJsonElement(TaskGraphView.serializer(), call("agent_taskgraph_read", buildJsonObject { put("graph", id) }))
    suspend fun taskGraphShape(id: String): dev.shibasis.reaktor.graph.core.GraphShape =
        ConductorJson.decodeFromJsonElement(dev.shibasis.reaktor.graph.core.GraphShape.serializer(), call("agent_taskgraph_shape", buildJsonObject { put("graph", id) }))
    suspend fun proposeTaskGraph(draft: TaskGraphDraft, by: BoardActor): TaskGraphView = ConductorJson.decodeFromJsonElement(TaskGraphView.serializer(),
        call("agent_taskgraph_propose", JsonObject(AgentWorkspaceJson.encodeToJsonElement(TaskGraphDraft.serializer(), draft).jsonObject + ("by" to actor(by)))))
    suspend fun patchTaskGraph(id: String, patch: TaskGraphPatch, by: BoardActor): TaskGraph = graphOf(call("agent_taskgraph_patch", buildJsonObject {
        put("graph", id); put("ops", AgentWorkspaceJson.encodeToJsonElement(ListSerializer(TaskGraphOp.serializer()), patch.ops)); put("reason", patch.reason)
        patch.expectedRevision?.let { put("expectedRevision", it) }
        patch.resolution?.let { put("resolution", it.name) }; put("by", actor(by))
    }).jsonObject.getValue("graph"))
    suspend fun startTaskGraph(id: String, revision: Long?, by: BoardActor): TaskGraph = graphOf(call("agent_taskgraph_start", buildJsonObject {
        put("graph", id); revision?.let { put("expectedRevision", it) }; put("by", actor(by))
    }))
    suspend fun pauseTaskGraph(id: String, reason: String, by: BoardActor): TaskGraph = graphOf(call("agent_taskgraph_pause", buildJsonObject {
        put("graph", id); put("reason", reason); put("by", actor(by))
    }))
    suspend fun cancelTaskGraph(id: String, by: BoardActor): TaskGraph = graphOf(call("agent_taskgraph_cancel", buildJsonObject { put("graph", id); put("by", actor(by)) }))
    suspend fun revertTaskGraph(id: String, revision: Long, by: BoardActor): TaskGraph = graphOf(call("agent_taskgraph_revert", buildJsonObject {
        put("graph", id); put("revision", revision); put("by", actor(by))
    }).jsonObject.getValue("graph"))
    suspend fun reportTaskGraph(id: String, task: String, report: TaskReport, outcome: TaskOutcome, by: BoardActor): BoardTask =
        ConductorJson.decodeFromJsonElement(BoardTask.serializer(), call("agent_taskgraph_report", buildJsonObject {
            put("graph", id); put("task", task); put("status", report.name); put("summary", outcome.summary)
            outcome.verdict?.let { put("verdict", it) }; outcome.attempt?.let { put("attempt", it) }
            outcome.selectedTask?.let { put("selectedTask", it) }; outcome.candidateId?.let { put("candidate", it) }
            putJsonArray("unverified") { outcome.unverified.forEach { add(it) } }
            put("by", actor(by))
        }))
    suspend fun recoverTaskGraph(id: String, task: String, revision: Long, attempt: Int, action: TaskRecoveryAction, by: BoardActor): TaskGraphView =
        ConductorJson.decodeFromJsonElement(TaskGraphView.serializer(), call("agent_taskgraph_recover", buildJsonObject {
            put("graph", id); put("task", task); put("expectedRevision", revision); put("attempt", attempt); put("action", action.name); put("by", actor(by))
        }))
    suspend fun resumeTaskGraphAfterLimit(id: String, task: String, revision: Long, attempt: Int, atReset: Boolean, by: BoardActor): TaskGraphView =
        ConductorJson.decodeFromJsonElement(TaskGraphView.serializer(), call("agent_taskgraph_limit_resume", buildJsonObject {
            put("graph", id); put("task", task); put("expectedRevision", revision); put("attempt", attempt); put("atReset", atReset); put("by", actor(by))
        }))
    private fun graphOf(value: JsonElement) = ConductorJson.decodeFromJsonElement(TaskGraph.serializer(), value)
    private fun boardEntry(value: JsonElement) = ConductorJson.decodeFromJsonElement(BoardEntry.serializer(), value)
    private fun actor(by: BoardActor) = ConductorJson.encodeToJsonElement(BoardActor.serializer(), by)

    suspend fun call(name: String, args: JsonObject = buildJsonObject {}, timeout: Duration? = null): JsonElement {
        val current = fastEndpointOrNull() ?: withContext(Dispatchers.IO) { refreshEndpoint() }
        val patience = patience(args, if (name == "kernel" && timeout == null) LongestPatience else timeout)
        if (remote != null || current.invocationVersion == null) return callMcp(name, args, patience, current)
        check(current.invocationVersion == 1) { "Unsupported workspace invocation version" }
        val payload = buildJsonObject {
            put("version", 1); put("workspaceRoot", current.workspaceRoot)
            put("operation", name); put("arguments", args)
        }
        val result = request(payload.toString(), "/operations", patience, current)?.jsonObject ?: error("Expected workspace response")
        check(result["isError"]?.jsonPrimitive?.booleanOrNull != true) {
            result["data"]?.jsonObject?.get("error")?.jsonPrimitive?.content
                ?: result["content"]?.jsonArray?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content
                ?: "Workspace operation failed"
        }
        return result.getValue("data")
    }

    private suspend fun callMcp(name: String, args: JsonObject, patience: Duration, current: AgentEndpoint): JsonElement {
        val request = buildJsonObject {
            put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
            putJsonObject("params") { put("name", name); put("arguments", args) }
        }
        val envelope = request(request.toString(), "/mcp", patience, current)?.jsonObject ?: error("Expected workspace response")
        envelope["error"]?.let { error("Workspace protocol error: $it") }
        val result = envelope.getValue("result").jsonObject
        check(result["isError"]?.jsonPrimitive?.booleanOrNull != true) {
            result["content"]?.jsonArray?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content ?: "Workspace tool failed"
        }
        return result.getValue("structuredContent")
    }

    suspend fun exchange(message: String, patience: Duration = Patience): JsonElement? = request(message, "/mcp", patience)

    fun pinIncarnation(expected: String): AgentWorkspaceConnection {
        require(expected.isNotBlank()) { "An owner incarnation is required" }
        check(pinnedIncarnation == null || pinnedIncarnation == expected) { "Connection is already pinned to another owner" }
        pinnedIncarnation = expected
        refreshEndpoint(force = true)
        return this
    }

    private fun fastEndpointOrNull(): AgentEndpoint? {
        check(!closed.get()) { "Connection is closed" }
        val current = endpoint
        val pinned = pinnedIncarnation
        if (ownsService) {
            check(pinned == null || current.incarnation == pinned) { "Workspace owner changed. Refresh the task and review the action again." }
            return current
        }
        if (pinned != null) return null
        val local = ownerDir?.let(LocalOwners::get)
        if (local != null && local.incarnation == current.incarnation) return current
        if (local == null && endpointFileStamp != null && discoveryFileStamp(discoveryFile) == endpointFileStamp) return current
        return null
    }

    private fun refreshEndpoint(force: Boolean = false): AgentEndpoint {
        check(!closed.get()) { "Connection is closed" }
        val current = endpoint
        val pinned = pinnedIncarnation
        if (ownsService) {
            check(pinned == null || current.incarnation == pinned) { "Workspace owner changed. Refresh the task and review the action again." }
            return current
        }
        val currentStamp = if (pinned == null && !force) discoveryFileStamp(discoveryFile) else null
        if (!force && pinned == null) {
            val local = ownerDir?.let(LocalOwners::get)
            if (local != null && local.incarnation == current.incarnation) {
                return current
            }
            if (local == null && currentStamp != null && currentStamp == endpointFileStamp) {
                return current
            }
        }
        val observed = if (Files.exists(discoveryFile)) readEndpoint(discoveryFile, current.workspaceRoot) else current
        check(pinned == null || observed.incarnation == pinned) { "Workspace owner changed. Refresh the task and review the action again." }
        endpoint = observed
        endpointFileStamp = discoveryFileStamp(discoveryFile)
        return observed
    }

    private fun discoveryFileStamp(file: Path): Pair<Long, Long>? = runCatching {
        val attrs = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes::class.java)
        attrs.lastModifiedTime().toInstant().let { it.epochSecond * 1_000_000_000L + it.nano } to attrs.size()
    }.getOrNull()

    private suspend fun request(message: String, path: String, patience: Duration, current: AgentEndpoint? = null): JsonElement? {
        val owner = current ?: fastEndpointOrNull() ?: withContext(Dispatchers.IO) { refreshEndpoint() }
        val body = message.encodeToByteArray()
        require(body.size <= REAKTOR_MCP_MAX_REQUEST_BYTES) { "Workspace message exceeds the transport budget" }
        if (remote != null) return remote.exchange(message)
        ownerDir?.let(LocalOwners::get)?.takeIf { it.incarnation == owner.incarnation }
            ?.let { held -> return within(patience, path) { held.operations.receive(path, message).await() } }
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:${owner.port}$path")).timeout(patience)
            .header("Authorization", "Bearer ${owner.token}").header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
        if (path == "/mcp") builder.header("MCP-Protocol-Version", protocolVersion)
        val response = try {
            within(patience, path) { SharedHttp.sendAsync(builder.build(), BoundedResponse).await() }
        } catch (failure: Throwable) {
            endpointFileStamp = null
            throw failure
        }
        val bytes = response.body()
        if (response.statusCode() == 202 && bytes.isEmpty()) return null
        if (response.statusCode() != 200) {
            endpointFileStamp = null
            error("Workspace connection failed (HTTP ${response.statusCode()}); reconnect to its current owner")
        }
        return ConductorJson.parseToJsonElement(bytes.decodeToString()).also { envelope ->
            (envelope as? JsonObject)?.get("result")?.let { it as? JsonObject }?.get("protocolVersion")
                ?.jsonPrimitive?.contentOrNull?.takeIf { it in REAKTOR_MCP_PROTOCOL_VERSIONS }?.let { protocolVersion = it }
        }
    }

    private fun decode(value: JsonElement) = ConductorJson.decodeFromJsonElement(AgentRunRecord.serializer(), value)
    override fun close() { if (closed.compareAndSet(false, true)) { try { if (kernelClient.isInitialized()) kernelClient.value.close() }
        finally { try { if (contractHttp.isInitialized()) contractHttp.value.close() }
            finally { closeOwner() } } } }

    companion object {
        private val SharedHttp: HttpClient by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build() }
        private val BoundedResponse = HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), 2_000_000)
        private val Patience = Duration.ofSeconds(35)
        private val LongestPatience = Duration.ofMinutes(15)

        internal fun patience(args: JsonObject, timeout: Duration? = null): Duration {
            fun JsonObject.seconds(): Long? = (this["timeoutSeconds"] as? JsonPrimitive)?.longOrNull
                ?: (this["timeoutMillis"] as? JsonPrimitive)?.longOrNull?.let { (it + 999) / 1000 }
            val asked = args.seconds() ?: (args["arguments"] as? JsonObject)?.seconds()
            val wait = asked?.let { Duration.ofSeconds(it + 10) } ?: Patience
            return maxOf(wait, timeout ?: Patience).coerceIn(Patience, LongestPatience)
        }

        fun remote(profile: AgentRemoteProfile): AgentWorkspaceConnection = AgentWorkspaceConnection(
            AgentEndpoint(version = 2, workspaceRoot = profile.workspaceRoot, port = 0, token = "",
                processId = 0, incarnation = "", catalogDigest = "", hostKind = "service"), Path.of("."), false, remote = AgentRemoteWorkspace(profile))
        private class LocalOwner(val incarnation: String, val workspace: AgentWorkspace, val operations: AgentWorkspaceOperations)
        private val LocalOwners = ConcurrentHashMap<Path, LocalOwner>()

        internal suspend fun <T> within(patience: Duration, path: String, answer: suspend () -> T): T {
            val timeoutMillis = patience.toMillis()
            val response = withTimeoutOrNull(timeoutMillis) { Result.success(answer()) }
                ?: throw TimeoutException("The workspace owner did not answer $path within $timeoutMillis ms")
            return response.getOrThrow()
        }
        private val Owned: MutableSet<Path> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        private fun owns(directory: Path): Boolean = directory.toAbsolutePath().normalize() in Owned

        internal fun hosted(directory: Path): AgentWorkspace? = LocalOwners[directory.toAbsolutePath().normalize()]?.workspace

        fun defaultDirectory(root: File): Path = defaultDirectory(root, File(System.getProperty("user.home")))

        fun defaultDirectory(root: File, home: File): Path = home.toPath().resolve(".reaktor/agents").resolve(digest(root.canonicalPath))

        fun retainedRunOwners(runId: String, home: File): List<File> {
            require(runId.matches(Regex("[a-f0-9]{64}"))) { "Invalid run id" }
            return AgentServiceHost.hosted(AgentServiceHost.directory(home)).map { File(it.root).canonicalFile }.distinct()
                .filter { Files.isRegularFile(defaultDirectory(it, home).resolve("runs/$runId.json"), java.nio.file.LinkOption.NOFOLLOW_LINKS) }
        }

        private val HarnessTokenPattern = Regex("^[A-Fa-f0-9]{32,128}$")

        internal fun enrichHarnessMcp(
            entry: JsonObject,
            kernelDirectory: Path = AgentServiceHost.directory(),
        ): JsonObject {
            val rawUrl = (entry["url"] as? JsonPrimitive)?.contentOrNull ?: return entry
            val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return entry
            val host = uri.host?.removePrefix("[")?.removeSuffix("]")?.lowercase()
            if (uri.scheme !in setOf("http", "https") || host !in setOf("127.0.0.1", "localhost", "::1") || !uri.path.orEmpty().startsWith("/mcp/")) {
                return entry
            }
            val additions = LinkedHashMap<String, JsonElement>()
            if ("headersHelper" !in entry) {
                val helper = kernelDirectory.resolve("mcp-headers")
                if (Files.isRegularFile(helper, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.isExecutable(helper)) {
                    additions["headersHelper"] = JsonPrimitive(helper.toAbsolutePath().toString())
                }
            }
            if ("headers" !in entry) {
                val tokenFile = kernelDirectory.resolve("mcp-token")
                val token = tokenFile.takeIf { Files.isRegularFile(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }
                    ?.let { runCatching { Files.readString(it).trim() }.getOrNull() }
                    ?.takeIf { HarnessTokenPattern.matches(it) }
                if (token != null) {
                    additions["headers"] = buildJsonObject { put("Authorization", "Bearer $token") }
                }
            }
            return if (additions.isEmpty()) entry else JsonObject(entry + additions)
        }

        /** A published record is a reason to attach and validate, never to create a replacement owner. */
        fun ownerRecorded(root: File, directory: Path = defaultDirectory(root)): Boolean =
            Files.exists(directory.resolve("owner.json"), java.nio.file.LinkOption.NOFOLLOW_LINKS)

        private fun readEndpoint(discovery: Path, workspaceRoot: String): AgentEndpoint {
            require(Files.isRegularFile(discovery, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.size(discovery) <= 4096) { "Invalid workspace owner record" }
            return ConductorJson.decodeFromString(AgentEndpoint.serializer(), Files.readString(discovery)).also {
                require(it.version == 2 && it.workspaceRoot == workspaceRoot && it.port in 1..65535 && it.token.length >= 32 &&
                    it.processId > 0 && it.incarnation.matches(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) &&
                    it.catalogDigest.matches(Regex("[0-9a-f]{64}")) && it.hostKind in setOf("service", "hangar")) { "Invalid workspace owner record" }
            }
        }

        fun open(root: File, directory: Path = defaultDirectory(root), runtimes: Map<RuntimeKind, AgentRuntime>? = null,
                 allowStart: Boolean = true,
                 background: Boolean = false,
                 hostKind: String = "service",
                 graphUrl: String? = null,
                 extraTools: (AgentWorkspace) -> List<dev.shibasis.reaktor.mcp.McpTool> = { emptyList() },
                 workflowCheck: (suspend (String, String, WorkflowStage) -> WorkflowCheckResult)? = null,
                 externalBusy: () -> Boolean = { false },
                 graphOwner: () -> dev.shibasis.reaktor.graph.core.Graph? = { null },
                 mcpProjection: Set<String>? = null,
                 bindOperations: (dev.shibasis.reaktor.mcp.ToolNode) -> AutoCloseable = { AutoCloseable {} },
                 // Injectable so a test states a capability instead of probing whichever CLIs the host has.
                 discover: (RuntimeKind) -> ProviderCapability = CliCapabilities::probe,
                 /**
                  * Serve the narrow ChatGPT planning surface from this process.
                  *
                  * Default off, and it stays a decision rather than a configuration: this is the one
                  * surface here meant to be reachable from outside the machine, and it should exist
                  * only while somebody is deliberately letting ChatGPT drive.
                  */
                 hybridConnector: Boolean = false,
                 plus: Boolean = false,
                 kernelRead: (suspend (String, JsonObject) -> JsonElement)? = null,
                 harnessMcp: JsonObject? = null,
                 scopeModules: (List<String>) -> List<String> = { emptyList() },
                 grantAdvisory: (File, Boolean) -> String? = AntigravityGrants::advisory,
                 transcriptRevision: (ProviderSession) -> String? = { null },
                 inFlightCalls: () -> Boolean = { false },
                 doorApprovals: (suspend (JsonObject) -> JsonElement)? = null): AgentWorkspaceConnection {
            require(root.isDirectory)
            require(hostKind in setOf("service", "hangar")) { "Unknown workspace owner host" }
            require(harnessMcp == null || "command" in harnessMcp || "url" in harnessMcp) { "A harness MCP server needs a command or a url" }
            val discovery = directory.resolve("owner.json")
            if (owns(directory)) {
                repeat(100) { if (!Files.exists(discovery)) Thread.sleep(20) }
                return AgentWorkspaceConnection(readEndpoint(discovery, root.canonicalPath), discovery, false)
            }
            if (!allowStart) {
                require(Files.isRegularFile(discovery) && Files.isRegularFile(directory.resolve("owner.lock"))) { "No workspace owner is running" }
                FileChannel.open(directory.resolve("owner.lock"), READ).use { channel ->
                    val lock = try { channel.tryLock(0, Long.MAX_VALUE, true) } catch (_: OverlappingFileLockException) { null }
                    if (lock != null) {
                        lock.release()
                        error("No workspace owner is running")
                    }
                    return AgentWorkspaceConnection(readEndpoint(discovery, root.canonicalPath), discovery, false)
                }
            }
            privateDirectory(directory)
            val channel = FileChannel.open(directory.resolve("owner.lock"), CREATE, WRITE)
            val ownerLock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            if (ownerLock == null) {
                channel.close()
                // A different process may hold the lock while it publishes its first endpoint.
                repeat(100) { if (!Files.exists(discovery)) Thread.sleep(20) }
                return AgentWorkspaceConnection(readEndpoint(discovery, root.canonicalPath), discovery, false)
            }
            Owned.add(directory.toAbsolutePath().normalize())
            var executor: SupervisedProcessExecutor? = null
            var workspace: AgentWorkspace? = null
            var server: LoopbackMcpServer? = null
            var operations: AgentWorkspaceOperations? = null
            var operationBinding: AutoCloseable? = null
            var startupConnector: HybridConnector? = null
            val graphDiscovery = directory.resolve("graph-connection.json")
            var preparedDiscovery = false
            val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val binding = directory.resolve("workspace-root")
                if (Files.exists(binding)) require(Files.readString(binding) == root.canonicalPath) { "Agent data belongs to a different workspace" }
                else atomicWrite(binding, root.canonicalPath)
                Files.deleteIfExists(discovery)
                preparedDiscovery = true
                if (graphUrl != null) atomicWrite(graphDiscovery, buildJsonObject { put("workspaceRoot", root.canonicalPath); put("url", graphUrl) }.toString())
                else Files.deleteIfExists(graphDiscovery)
                val configured = runtimes ?: AgentRuntimes.interactive(runtimeScope)
                val batch = if (runtimes == null) AgentRuntimes.workspaceBatch(SupervisedProcessExecutor().also { executor = it }, configured) else emptyMap()
                val mcpConfig = if (runtimes == null && harnessMcp != null) directory.resolve("harness-mcp.json").also { path ->
                    val enriched = enrichHarnessMcp(harnessMcp)
                    atomicWrite(path, buildJsonObject { putJsonObject("mcpServers") { put(AgentBundle.SERVER_NAME, enriched) } }.toString())
                }.toString() else null
                val hostedWorkspace = AgentWorkspace(root.canonicalFile, directory, configured, discover = discover, batchRuntimes = batch,
                    harnessMcpConfig = mcpConfig, background = background, workflowCheck = workflowCheck, externalBusy = externalBusy,
                    kernelRead = kernelRead, scopeModules = scopeModules, grantAdvisory = grantAdvisory, transcriptRevision = transcriptRevision,
                    inFlightCalls = inFlightCalls).also { workspace = it }
                val registry = AgentWorkspaceOperations(hostedWorkspace, runTransferTools(hostedWorkspace, agentWorkspaceTools(hostedWorkspace, extraTools(hostedWorkspace))),
                    graphOwner(), mcpProjection, directory, doorApprovals).also { operations = it }
                if (plus || Files.isRegularFile(directory.resolve("browser-inference/plus"))) registry.browser.startPlus()
                val hostedBinding = bindOperations(registry.node).also { operationBinding = it }
                registry.incarnation = java.util.UUID.randomUUID().toString()
                val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
                val hostedServer = LoopbackMcpServer.start(0, { registry }, bearerToken = token, post = registry::post,
                    postWithHeaders = registry::contractPost, browser = registry.browser.endpoint).also { server = it }
                val endpoint = AgentEndpoint(version = 2, workspaceRoot = root.canonicalPath, port = hostedServer.port(), token = token, invocationVersion = 1,
                    processId = ProcessHandle.current().pid(), incarnation = requireNotNull(registry.incarnation),
                    catalogDigest = digest(registry.node.definitions.sortedBy { it.name }.joinToString("\n")), hostKind = hostKind)
                LocalOwners[directory.toAbsolutePath().normalize()] = LocalOwner(endpoint.incarnation, hostedWorkspace, registry)
                atomicWrite(discovery, ConductorJson.encodeToString(AgentEndpoint.serializer(), endpoint))
                // Off unless the caller says otherwise. Opening a workspace must never publish it.
                // Reuse the port and secret this workspace published before. A tunnel points at a
                // port and a connector stores a URL, so regenerating either on every restart means
                // reconfiguring both by hand; the identity belongs to the workspace, not the process.
                val connectorFile = directory.resolve("hybrid-connector.json")
                val connector = if (hybridConnector) {
                    val saved = runCatching { ConductorJson.parseToJsonElement(Files.readString(connectorFile)).jsonObject }.getOrNull()
                    val secret = (saved?.get("secret") as? JsonPrimitive)?.contentOrNull?.takeIf { it.length >= 32 }
                        ?: HybridConnector.newSecret()
                    val preferred = (saved?.get("port") as? JsonPrimitive)?.intOrNull ?: 0
                    // A port something else has taken is not a reason to refuse to serve.
                    val auditPath = directory.resolve("hybrid-connector-audit.jsonl")
                    (runCatching { HybridConnector.start(hostedWorkspace, preferred, secret, auditPath) }
                        .getOrElse { HybridConnector.start(hostedWorkspace, 0, secret, auditPath) }).also {
                        startupConnector = it
                        atomicWrite(connectorFile, buildJsonObject {
                            put("port", it.port()); put("secret", it.secret); put("path", "/mcp/" + it.secret)
                        }.toString())
                    }
                } else null
                hostedWorkspace.recoverInBackground()
                return AgentWorkspaceConnection(endpoint, discovery, true, hybridConnector = connector, closeOwner = {
                    LocalOwners.remove(directory.toAbsolutePath().normalize())
                    closeWorkspaceResources(
                        { connector?.close() }, hostedServer::close, hostedBinding::close, registry::close,
                        { if (background) hostedWorkspace.suspendAndClose() else hostedWorkspace.close() },
                        { runtimeScope.cancel() }, { executor?.close() },
                        { Files.deleteIfExists(discovery) }, { Files.deleteIfExists(graphDiscovery) },
                        { Owned.remove(directory.toAbsolutePath().normalize()) }, ownerLock::release, channel::close,
                    )
                })
            } catch (failure: Throwable) {
                LocalOwners.remove(directory.toAbsolutePath().normalize())
                val cleanupFailure = runCatching {
                    closeWorkspaceResources(
                        { startupConnector?.close() }, { server?.close() }, { operationBinding?.close() },
                        { operations?.close() }, { workspace?.close() },
                        { runtimeScope.cancel() }, { executor?.close() },
                        { if (preparedDiscovery) Files.deleteIfExists(discovery) },
                        { if (preparedDiscovery) Files.deleteIfExists(graphDiscovery) },
                        { Owned.remove(directory.toAbsolutePath().normalize()) }, ownerLock::release, channel::close,
                    )
                }.exceptionOrNull()
                if (cleanupFailure != null && failure !== cleanupFailure) {
                    failure.addSuppressed(cleanupFailure)
                }
                throw failure
            }
        }
    }
}

private fun closeWorkspaceResources(vararg release: () -> Unit) {
    var firstFailure: Throwable? = null
    for (close in release) {
        val failure = runCatching(close).exceptionOrNull() ?: continue
        val previous = firstFailure
        if (previous == null) {
            firstFailure = failure
        } else if (previous !== failure) {
            previous.addSuppressed(failure)
        }
    }
    firstFailure?.let { throw it }
}

internal object AgentRunTransfer {
    const val CacheBudget = 33_554_432L
    fun retainedBytes(run: AgentRunRecord): Long = streams(run).values.sumOf { it.length.toLong() * 3 } +
        ConductorJson.encodeToString(AgentRunRecord.serializer(), header(run)).length.toLong() * 3

    const val Budget = 256_000

    private fun streams(run: AgentRunRecord): LinkedHashMap<String, String> = linkedMapOf("output" to run.output, "reasoning" to run.reasoning).apply {
        run.participants.forEach { (id, part) ->
            put("participant:$id:output", part.output)
            put("participant:$id:reasoning", part.reasoning)
        }
    }

    fun header(run: AgentRunRecord): AgentRunRecord = run.copy(output = "", reasoning = "", participants = run.participants.mapValues { (_, part) -> part.copy(output = "", reasoning = "") })

    fun held(run: AgentRunRecord?): JsonObject = buildJsonObject {
        run?.let { streams(it).forEach { (key, text) -> put(key, buildJsonObject { put("length", text.length); put("sha256", digest(text)) }) } }
    }

    fun delta(run: AgentRunRecord, held: JsonObject, budget: Int = Budget, includeHeader: Boolean = true): JsonObject {
        val texts = streams(run)
        val patches = linkedMapOf<String, JsonElement>()
        val unique = linkedMapOf<String, String>()
        var complete = true
        fun envelope(done: Boolean) = buildJsonObject {
            put("runDelta", 1)
            if (includeHeader) put("record", ConductorJson.encodeToJsonElement(AgentRunRecord.serializer(), header(run)))
            put("streams", JsonObject(patches))
            put("complete", done)
        }
        texts.forEach { (key, text) ->
            val alias = unique.entries.firstOrNull { it.value == text }?.key
            if (alias != null) {
                patches[key] = buildJsonObject { put("alias", alias) }
            } else {
                unique[key] = text
                val prior = held[key] as? JsonObject
                val length = (prior?.get("length") as? JsonPrimitive)?.intOrNull ?: 0
                val start = length.takeIf { it in 0..text.length && prior?.get("sha256")?.jsonPrimitive?.contentOrNull == digest(text.take(it)) } ?: 0
                fun patch(end: Int) = buildJsonObject { put("offset", start); put("text", text.substring(start, end)); put("total", text.length) }
                patches[key] = patch(start)
                var low = start
                var high = minOf(text.length.toLong(), start.toLong() + budget).toInt()
                if (budget == Int.MAX_VALUE) low = high
                else {
                    patches[key] = patch(high)
                    if (envelope(false).toString().toByteArray(Charsets.UTF_8).size <= budget - 2048) low = high
                }
                while (low < high) {
                    val middle = low + (high - low + 1) / 2
                    patches[key] = patch(middle)
                    if (envelope(false).toString().toByteArray(Charsets.UTF_8).size <= budget - 2048) low = middle else high = middle - 1
                }
                if (low in 1 until text.length && text[low - 1].isHighSurrogate() && text[low].isLowSurrogate()) low--
                patches[key] = patch(low)
                complete = complete && low == text.length
            }
        }
        return envelope(complete).also {
            if (budget != Int.MAX_VALUE) require(it.toString().toByteArray(Charsets.UTF_8).size <= budget) { "Run metadata exceeds the transfer budget" }
        }
    }

    fun apply(value: JsonElement, prior: AgentRunRecord?): AgentRunRecord {
        val body = value.jsonObject
        if (body["runDelta"] == null) return ConductorJson.decodeFromJsonElement(AgentRunRecord.serializer(), value)
        val run = body["record"]?.let { ConductorJson.decodeFromJsonElement(AgentRunRecord.serializer(), it) } ?: requireNotNull(prior) { "Run journal needs its complete record" }
        require(prior == null || prior.id == run.id) { "Run delta belongs to another run" }
        val previous = prior?.let(::streams).orEmpty()
        val received = linkedMapOf<String, String>()
        body.getValue("streams").jsonObject.forEach { (key, element) ->
            val patch = element.jsonObject
            received[key] = patch["alias"]?.jsonPrimitive?.contentOrNull?.let { requireNotNull(received[it]) }
                ?: run {
                    val offset = patch.getValue("offset").jsonPrimitive.int
                    val old = previous[key].orEmpty()
                    require(offset in 0..old.length) { "Run delta needs an earlier sample" }
                    old.take(offset) + patch.getValue("text").jsonPrimitive.content
                }
        }
        require(body["complete"]?.jsonPrimitive?.booleanOrNull != false || received.any { (key, text) -> text != previous[key].orEmpty() }) {
            "Run delta is incomplete and made no progress"
        }
        return run.copy(output = received["output"].orEmpty(), reasoning = received["reasoning"].orEmpty(),
            participants = run.participants.mapValues { (id, part) -> part.copy(output = received["participant:$id:output"].orEmpty(), reasoning = received["participant:$id:reasoning"].orEmpty()) })
    }

    internal data class Replay(val run: AgentRunRecord?, val completeBytes: Int, val torn: Boolean, val tornPath: Path? = null, val readOnly: Boolean = false)

    fun read(path: Path): AgentRunRecord? = replay(path).run

    internal fun replay(path: Path): Replay {
        var header: AgentRunRecord? = null
        val builders = linkedMapOf<String, StringBuilder>()
        var complete = 0
        var bad: Path? = null
        var readOnly = false
        var baseRevision: Long? = null
        fun accept(value: JsonElement, journal: Boolean) {
            val body = value.jsonObject
            if (body["runDelta"] == null) {
                val record = ConductorJson.decodeFromJsonElement(AgentRunRecord.serializer(), value)
                header = AgentRunTransfer.header(record)
                builders.clear()
                streams(record).forEach { (key, text) -> builders[key] = StringBuilder(text) }
                return
            }
            val revision = body["revision"]?.jsonPrimitive?.longOrNull
            if (journal && revision != null && baseRevision != null && revision <= baseRevision!!) return
            val next = body["record"]?.let { ConductorJson.decodeFromJsonElement(AgentRunRecord.serializer(), it) }
                ?: requireNotNull(header) { "Run journal needs its complete record" }
            require(header == null || header!!.id == next.id) { "Run delta belongs to another run" }
            val patches = body.getValue("streams").jsonObject
            val lengths = builders.mapValuesTo(linkedMapOf()) { it.value.length }
            patches.forEach { (key, element) ->
                val patch = element.jsonObject
                val alias = patch["alias"]?.jsonPrimitive?.contentOrNull
                if (alias != null) lengths[key] = requireNotNull(lengths[alias])
                else {
                    val offset = patch.getValue("offset").jsonPrimitive.int
                    require(offset in 0..(lengths[key] ?: 0)) { "Run journal needs an earlier sample" }
                    lengths[key] = offset + patch.getValue("text").jsonPrimitive.content.length
                }
            }
            patches.forEach { (key, element) ->
                val patch = element.jsonObject
                val alias = patch["alias"]?.jsonPrimitive?.contentOrNull
                if (alias != null) builders[key] = requireNotNull(builders[alias])
                else {
                    val old = builders[key] ?: StringBuilder()
                    val text = if (builders.any { it.key != key && it.value === old }) StringBuilder(old) else old
                    val offset = patch.getValue("offset").jsonPrimitive.int
                    require(offset in 0..text.length) { "Run journal needs an earlier sample" }
                    text.setLength(offset)
                    text.append(patch.getValue("text").jsonPrimitive.content)
                    builders[key] = text
                }
            }
            header = next
        }
        fun lines(file: Path, journal: Boolean) {
            val bytes = Files.readAllBytes(file)
            var start = 0
            for (end in 0..bytes.size) {
                if (end < bytes.size && bytes[end] != '\n'.code.toByte()) continue
                try {
                    if (end > start) {
                        val line = bytes.decodeToString(start, end, throwOnInvalidSequence = true)
                        if (line.isNotBlank()) accept(ConductorJson.parseToJsonElement(line), journal)
                    }
                    complete = minOf(end + 1, bytes.size)
                } catch (failure: Exception) {
                    if (end == bytes.size) bad = file else readOnly = true
                    return
                }
                start = end + 1
            }
        }
        lines(path, false)
        baseRevision = header?.revision
        val journal = path.resolveSibling(path.fileName.toString().removeSuffix(".json") + ".journal")
        if (bad == null && !readOnly && Files.exists(journal)) lines(journal, true)
        val run = header?.let { value -> value.copy(output = builders["output"]?.toString().orEmpty(),
            reasoning = builders["reasoning"]?.toString().orEmpty(), participants = value.participants.mapValues { (id, part) ->
                part.copy(output = builders["participant:$id:output"]?.toString().orEmpty(),
                    reasoning = builders["participant:$id:reasoning"]?.toString().orEmpty())
            }) }
        return Replay(run, complete, bad != null || run == null && !readOnly, bad, readOnly)
    }

    fun endsInNewline(path: Path): Boolean = Files.size(path) == 0L || Files.newByteChannel(path).use { channel ->
        channel.position(channel.size() - 1)
        val byte = java.nio.ByteBuffer.allocate(1)
        channel.read(byte)
        byte.array()[0] == '\n'.code.toByte()
    }


}

private fun runTransferTools(workspace: AgentWorkspace, tools: List<McpTool>): List<McpTool> {
    return tools.map { tool ->
        if (tool.name !in setOf("agent_run", "agent_wait", "agent_attach", "agent_cancel", "agent_resume", "agent_restart")) tool else {
            val properties = tool.inputSchema["properties"]?.jsonObject.orEmpty() + buildJsonObject {
                put("delta", buildJsonObject { put("type", "boolean") })
                put("heldRevision", buildJsonObject { put("type", "integer") })
                put("held", buildJsonObject { put("type", "object") })
            }
            tool.copy(inputSchema = JsonObject(tool.inputSchema + ("properties" to JsonObject(properties))), execute = { args ->
                if (args["delta"]?.jsonPrimitive?.booleanOrNull != true) tool.execute(args) else {
                    val id = args.getValue("runId").jsonPrimitive.content
                    if (tool.name == "agent_attach") {
                        buildJsonObject { put("attachment", ConductorJson.encodeToJsonElement(AgentAttachment.serializer(), workspace.attach(id).let { it.copy(run = AgentRunTransfer.header(it.run)) })) }
                    } else {
                        val record = when (tool.name) {
                            "agent_cancel" -> runBlocking { workspace.cancel(id, args["expectedRevision"]?.jsonPrimitive?.long) }
                            "agent_resume" -> workspace.resume(id, args["expectedRevision"]?.jsonPrimitive?.long)
                            "agent_restart" -> workspace.restart(id, args.getValue("expectedRevision").jsonPrimitive.long, args.getValue("requestId").jsonPrimitive.content)
                            "agent_wait" -> runBlocking { workspace.awaitChange(id, args["afterRevision"]?.jsonPrimitive?.longOrNull ?: 0, args["timeoutMillis"]?.jsonPrimitive?.longOrNull ?: 30000) }
                            else -> workspace.get(id)
                        }
                        AgentRunTransfer.delta(record, args["held"] as? JsonObject ?: JsonObject(emptyMap()))
                    }
                }
            })
        }
    }
}
