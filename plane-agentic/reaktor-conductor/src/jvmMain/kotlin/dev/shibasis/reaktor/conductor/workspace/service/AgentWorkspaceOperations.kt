package dev.shibasis.reaktor.conductor.workspace.service

import dev.shibasis.reaktor.conductor.workspace.AgentWorkspace
import dev.shibasis.reaktor.conductor.workspace.WorkspacePlanChunkOperation
import dev.shibasis.reaktor.conductor.workspace.execution.TaskGraphRuntime
import dev.shibasis.reaktor.conductor.workspace.mcp.AgentBrowserMcp
import dev.shibasis.reaktor.conductor.workspace.mcp.agentTasksWaitTool
import dev.shibasis.reaktor.conductor.workspace.runtime
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.di.KoinDependencyAdapter
import dev.shibasis.reaktor.graph.served
import dev.shibasis.reaktor.mcp.*
import dev.shibasis.reaktor.service.HttpMethod
import dev.shibasis.reaktor.service.contract.*
import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.kernel.KernelApi
import dev.shibasis.reaktor.tooling.mcp.LoopbackHttpResponse
import dev.shibasis.reaktor.tooling.operation.OperationGate
import dev.shibasis.reaktor.tooling.operation.OperationJson
import dev.shibasis.reaktor.tooling.operation.Outcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import org.koin.dsl.koinApplication
import java.util.Base64
import java.util.concurrent.Executors

internal const val DoorApprovalsPath = "/owner/door-approvals"

internal class AgentWorkspaceOperations(private val workspace: AgentWorkspace, tools: List<McpTool>, owner: Graph? = null,
    projection: Set<String>? = null, directory: java.nio.file.Path = AgentWorkspaceConnection.defaultDirectory(java.io.File(workspace.info().workspaceRoot)),
    private val doorApprovals: (suspend (JsonObject) -> JsonElement)? = null) : McpMessageHandler, AutoCloseable {
    private val root = workspace.info().workspaceRoot
    var incarnation: String? = null
    private val dependencies = if (owner == null) koinApplication {} else null
    private val graph = owner ?: Graph(dependencyAdapter = KoinDependencyAdapter(requireNotNull(dependencies)))
    val browser = AgentBrowserMcp(directory, graph)
    private val legacyCalls = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("workspace-tool/", 0).factory()).asCoroutineDispatcher()
    private val legacyAdmission = Semaphore(8)
    private val inProcessCalls = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("workspace-call/", 0).factory()).asCoroutineDispatcher()
    private val inProcess = CoroutineScope(SupervisorJob() + inProcessCalls)
    val node = ToolNode(graph, tools.map { tool ->
        Tool(ToolDefinition(tool.name, tool.description, tool.inputSchema,
            readOnly = tool.readOnly, idempotent = tool.idempotent, destructive = tool.destructive, openWorld = tool.openWorld,
            effect = tool.effect)) { arguments ->
            val value = tool.executeSuspending?.invoke(arguments) ?: legacyAdmission.withPermit {
                runInterruptible(legacyCalls) { tool.execute(arguments) }
            }
            if (tool.raw && value is JsonObject) ToolResult(
                value["structuredContent"] ?: buildJsonObject {},
                value["isError"]?.jsonPrimitive?.booleanOrNull == true,
                value["content"] as? JsonArray,
            ) else ToolResult(value)
        }
    } + agentTasksWaitTool(workspace)).also(graph::attach)
    private val runtime = TaskGraphRuntime(workspace, graph).also { workspace.graphs = it }
    private val adapter = McpAdapter(node, "reaktor-agent-workspace", "1.0.0",
        "Authenticated local workspace agent control. Source records, provider sessions and retrieved context are distinct. Do not resubmit an uncertain action automatically; inspect the saved run and workspace first.",
        projection = (projection ?: node.definitions.mapTo(HashSet()) { it.name }) - WorkspacePlanChunkOperation)

    override fun handle(body: String): JsonElement? = runBlocking { adapter.handle(body) }

    @Suppress("UNCHECKED_CAST")
    fun contractPost(path: String, body: String, headers: Map<String, List<String>>): LoopbackHttpResponse? {
        val served = graph.served().firstOrNull { it.find(HttpMethod.POST, path) != null } ?: return null
        fun response(outbound: Outbound) = LoopbackHttpResponse(Json.parseToJsonElement(outbound.body), outbound.status, outbound.headers)
        if (headers[KernelApi.WorkspaceHeader]?.singleOrNull() != root)
            return response(Served.failure(409, "The contract belongs to a different workspace"))
        val caller = runCatching {
            val encoded = requireNotNull(headers[KernelApi.CallerHeader]?.singleOrNull())
            require(encoded.length <= 16384)
            OperationJson.decodeFromString(CallCaller.serializer(), Base64.getUrlDecoder().decode(encoded).toString(Charsets.UTF_8))
        }.getOrElse { return response(Served.failure(403, "Authenticated caller required")) }
        val (operation, parameters) = requireNotNull(served.find(HttpMethod.POST, path))
        val fingerprint = headers[Metadata.Contract]?.singleOrNull()
        val handshake = served.service.id == KernelApi.Id && operation.name == "hello"
        if (fingerprint != "${served.service.id}@${served.service.fingerprint}" &&
            !(handshake && fingerprint?.startsWith("${KernelApi.Id}@") == true))
            return response(Served.failure(409, "The owner contract changed; reconnect before calling ${operation.id}",
                OperationJson.encodeToJsonElement(Outcome.serializer(), Outcome.Failed("Owner contract changed", "contract-drift"))))
        val attributes = buildMap<String, Any?> {
            put(OperationGate.CallerAttribute, caller)
            put(KernelApi.IncarnationAttribute, requireNotNull(incarnation))
            headers[Metadata.IdempotencyKey]?.singleOrNull()?.let { put(OperationGate.RequestIdAttribute, it) }
        }
        val inbound = Inbound(pathParams = parameters, headers = headers.filterKeys { !it.equals("Authorization", ignoreCase = true) }.mapValues { it.value.joinToString(", ") },
            body = body, attributes = attributes)
        val call = operation as Call<Any?, Any?>
        try { call.binding.decode(call.request, inbound, OperationJson) }
        catch (invalid: Exception) {
            return response(Served.failure(400, "Invalid arguments for ${call.id}: ${invalid.message}",
                OperationJson.encodeToJsonElement(Outcome.serializer(), Outcome.Failed("Invalid arguments for ${call.id}: ${invalid.message}", "invalid-arguments"))))
        }
        return response(runBlocking { served.dispatch(HttpMethod.POST, path, inbound) })
    }

    @Suppress("UNCHECKED_CAST")
    internal suspend fun <In, Out> dispatchContract(
        workspaceRoot: String,
        operation: Call<In, Out>,
        exchange: Exchange<In, Out>,
    ): Out {
        if (workspaceRoot != root) {
            reject(409, "The contract belongs to a different workspace")
        }
        val caller = exchange.attributes[OperationGate.CallerAttribute] as? CallCaller
            ?: reject(403, "Authenticated caller required")
        val served = graph.served().firstOrNull { it.service.id == operation.service.id }
            ?: reject(404, "The workspace owner does not serve ${operation.service.id}")
        val serverOp = served.service.operation(operation.name) as? Call<Any?, Any?>
            ?: reject(404, "${served.service.id} does not answer call '${operation.name}'")
        val fingerprint = exchange.metadata[Metadata.Contract]
        val handshake = served.service.id == KernelApi.Id && operation.name == "hello"
        if (fingerprint != "${served.service.id}@${served.service.fingerprint}" &&
            !(handshake && fingerprint?.startsWith("${KernelApi.Id}@") == true)
        ) {
            throw Rejected(
                409,
                "The owner contract changed; reconnect before calling ${operation.id}",
                problem = OperationJson.encodeToJsonElement(
                    Outcome.serializer(),
                    Outcome.Failed("Owner contract changed", "contract-drift"),
                ),
            )
        }
        val requestId = (exchange.attributes[OperationGate.RequestIdAttribute] as? String)
            ?: exchange.metadata[Metadata.IdempotencyKey]
        val attributes = buildMap<String, Any?> {
            put(OperationGate.CallerAttribute, caller)
            put(KernelApi.IncarnationAttribute, requireNotNull(incarnation))
            requestId?.let { put(OperationGate.RequestIdAttribute, it) }
        }
        val metadata = exchange.metadata.copy().apply {
            remove("Authorization")
            requestId?.let { this[Metadata.IdempotencyKey] = it }
        }
        val sameRequest = operation.request === serverOp.request ||
            operation.request.descriptor == serverOp.request.descriptor
        val sameResponse = operation.response === serverOp.response ||
            operation.response.descriptor == serverOp.response.descriptor
        val requestValue: Any? = if (sameRequest) {
            exchange.request
        } else {
            try {
                val encoded = OperationJson.encodeToJsonElement(operation.request, exchange.request)
                OperationJson.decodeFromJsonElement(serverOp.request, encoded)
            } catch (invalid: Exception) {
                throw Rejected(
                    400,
                    "Invalid arguments for ${serverOp.id}: ${invalid.message}",
                    problem = OperationJson.encodeToJsonElement(
                        Outcome.serializer(),
                        Outcome.Failed("Invalid arguments for ${serverOp.id}: ${invalid.message}", "invalid-arguments"),
                    ),
                )
            }
        }
        val responseValue = served.call(serverOp, requestValue, metadata, attributes)
        return if (sameResponse) {
            responseValue as Out
        } else {
            val encoded = OperationJson.encodeToJsonElement(serverOp.response, responseValue)
            OperationJson.decodeFromJsonElement(operation.response, encoded)
        }
    }

    fun post(path: String, body: String): LoopbackHttpResponse? {
        if (path == DoorApprovalsPath && doorApprovals != null) return LoopbackHttpResponse(runBlocking { answerDoor(body) })
        if (path != "/operations") return null
        val request = runCatching { invocation(body) }
            .getOrElse { return LoopbackHttpResponse(buildJsonObject { put("error", it.message ?: "Invalid operation request") }, 400) }
        return LoopbackHttpResponse(runBlocking { answer(request) })
    }

    internal fun receive(path: String, body: String): Deferred<JsonElement?> = inProcess.async {
        when (path) {
            DoorApprovalsPath -> answerDoor(body)
            "/operations" -> answer(invocation(body))
            "/mcp" -> adapter.handle(body)
            else -> throw IllegalArgumentException("The workspace owner serves no $path")
        }
    }

    private suspend fun answerDoor(body: String): JsonObject = try {
        val request = Json.parseToJsonElement(body).jsonObject
        val answer = requireNotNull(doorApprovals) { "The workspace owner does not serve door approvals" }
        require(request.keys == setOf("workspaceRoot", "arguments") && request["workspaceRoot"] == JsonPrimitive(root)) {
            "Invalid approval request or workspace"
        }
        val result = answer(request.getValue("arguments").jsonObject)
        buildJsonObject { put("result", result) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        buildJsonObject { put("error", failure.message ?: "Door approval unavailable") }
    }

    private fun invocation(body: String): JsonObject {
        val value = Json.parseToJsonElement(body).jsonObject
        require(value.keys == setOf("version", "workspaceRoot", "operation", "arguments")) { "Invalid operation request fields" }
        require(value["version"] == JsonPrimitive(1)) { "Unsupported invocation version" }
        require(value["workspaceRoot"] == JsonPrimitive(root)) { "Operation belongs to a different workspace" }
        require(value["operation"] is JsonPrimitive && value.getValue("operation").jsonPrimitive.isString) { "Operation must be a string" }
        require(value["arguments"] is JsonObject) { "Operation arguments must be an object" }
        return value
    }

    private suspend fun answer(request: JsonObject): JsonObject {
        val operation = request.getValue("operation").jsonPrimitive.content
        val result = adapter.execute(operation, request.getValue("arguments").jsonObject)
        val data = result.data as? JsonObject ?: buildJsonObject { put("result", result.data) }
        val response = if (operation == WorkspacePlanChunkOperation && !result.isError)
            JsonObject(data + ("incarnation" to JsonPrimitive(requireNotNull(incarnation)))) else data
        return buildJsonObject {
            put("data", response)
            put("isError", result.isError)
            result.content?.let { put("content", it) }
        }
    }

    override fun close() {
        try { inProcess.cancel(); if (workspace.graphs === runtime) workspace.graphs = null; runtime.close(); browser.close(); adapter.close(); graph.detach(node) }
        finally {
            inProcessCalls.close()
            legacyCalls.close()
            if (dependencies != null) try { graph.close() } finally { dependencies.close() }
        }
    }
}
