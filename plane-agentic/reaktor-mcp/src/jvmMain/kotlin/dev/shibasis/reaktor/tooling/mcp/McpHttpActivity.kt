package dev.shibasis.reaktor.tooling.mcp

import dev.shibasis.reaktor.mcp.MCP_REQUEST_VERSION
import dev.shibasis.reaktor.mcp.MCP_TASKS_VERSION
import dev.shibasis.reaktor.mcp.ReaktorMcpServer
import dev.shibasis.reaktor.tooling.mcp.door.ResultGate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Request ids, progress tokens and form replies never cross a transport session. */
internal class McpHttpActivity(
    private val server: ReaktorMcpServer,
    private val work: CoroutineScope,
    private val progress: (JsonObject) -> Flow<String>?,
    private val emit: (JsonElement) -> Unit,
) {
    private val running = ConcurrentHashMap<JsonElement, Job>()
    private val streams = ConcurrentHashMap<JsonElement, Job>()
    @Volatile private var closed = false
    private val forms = ConcurrentHashMap<JsonElement, CompletableDeferred<JsonObject?>>()

    fun control(message: JsonObject): Boolean {
        val id = message["id"]
        if (id == null && message["method"] == JsonPrimitive("notifications/cancelled")) {
            val target = (message["params"] as? JsonObject)?.get("requestId") ?: return true
            running[target]?.cancel()
            streams.remove(target)?.cancel()
            return true
        }
        if (message["method"] != null || id == null || "result" !in message && "error" !in message) return false
        forms.remove(id)?.complete(message["result"] as? JsonObject)
        return true
    }

    suspend fun exchange(
        request: JsonObject,
        allowForm: Boolean,
        dispatch: suspend (JsonObject) -> JsonElement?,
        dispatchBlocking: (JsonObject) -> JsonElement?,
    ): JsonElement? {
        val id = request["id"]
        val method = (request["method"] as? JsonPrimitive)?.contentOrNull
        if (id == null || id == JsonNull || method !in Tracked) return dispatch(request)
        suspend fun runOne(target: JsonObject): JsonElement? =
            if (server.isSuspendingRequest(target)) dispatch(target) else runInterruptible { dispatchBlocking(target) }
        return supervisorScope {
            val call = async(start = CoroutineStart.LAZY) {
                val stream = if (method == "tools/call") startProgress(id, request) else null
                var keep = false
                try {
                    val answer = runOne(request)
                    val result = (answer as? JsonObject)?.get("result") as? JsonObject
                    keep = result?.get("resultType") == JsonPrimitive("task")
                    if (allowForm && method == "tools/call" && result != null) {
                        elicit(request, result)?.let { return@async runOne(it) }
                    }
                    answer
                } finally {
                    if (!keep) stream?.cancel()
                }
            }
            if (running.putIfAbsent(id, call) != null) {
                call.cancel()
                throw dev.shibasis.reaktor.service.contract.Rejected(409, "Request id is already in use")
            }
            try {
                call.await()
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
                null
            } finally {
                running.remove(id, call)
            }
        }
    }

    private fun startProgress(id: JsonElement, request: JsonObject): Job? {
        val params = request["params"] as? JsonObject ?: return null
        val token = (params["_meta"] as? JsonObject)?.get("progressToken") as? JsonPrimitive ?: return null
        if ((!token.isString && token.longOrNull == null) || token.content.length > 256) return null
        if (!server.permitsProgress(params)) return null
        val updates = runCatching { progress(params) }.getOrNull() ?: return null
        if (streams.size >= MaxStreams) return null
        val job = work.launch(start = CoroutineStart.LAZY) {
            var count = 0L
            withTimeoutOrNull(MaxProgressMillis) {
                updates.collect { message ->
                    emit(server.progressNotification(token, ++count, message = message))
                }
            }
        }
        streams.put(id, job)?.cancel()
        job.invokeOnCompletion { streams.remove(id, job) }
        if (closed) job.cancel() else job.start()
        return job
    }

    /** Only an advertised form can resume an ordinary approval. A signed presence challenge stays out of band. */
    private suspend fun elicit(request: JsonObject, result: JsonObject): JsonObject? {
        val params = request["params"] as? JsonObject ?: return null
        val outcome = result["structuredContent"] as? JsonObject ?: return null
        if (outcome["type"] != JsonPrimitive("approval-required")) return null
        if (outcome["proofBinding"]?.let { it != JsonNull } == true || !server.acceptsInput) return null
        val approval = (outcome["approval"] as? JsonPrimitive)?.contentOrNull ?: return null
        val expires = (outcome["expiresAtEpochMillis"] as? JsonPrimitive)?.longOrNull ?: return null
        val timeout = minOf(MaxFormMillis, expires - System.currentTimeMillis())
        if (timeout <= 0) return null
        val form = form(params, outcome)
        val id = form.getValue("id")
        val reply = CompletableDeferred<JsonObject?>()
        forms[id] = reply
        val answer = try {
            if (closed) return null
            emit(form)
            withTimeoutOrNull(timeout) { reply.await() }
        } finally {
            forms.remove(id, reply)
        } ?: return null
        val decision = when (answer["action"]) {
            JsonPrimitive("accept") -> answer["content"] as? JsonObject ?: return null
            JsonPrimitive("decline") -> buildJsonObject { put("approved", false) }
            else -> return null
        }
        val meta = (params["_meta"] as? JsonObject).orEmpty() +
            (MCP_REQUEST_VERSION to JsonPrimitive(MCP_TASKS_VERSION))
        val retry = buildJsonObject {
            params.forEach { (key, value) -> put(key, value) }
            put("_meta", JsonObject(meta))
            putJsonObject("inputResponses") { put(approval, decision) }
            putJsonObject("requestState") { put("approval", approval) }
        }
        return JsonObject(request + ("params" to retry))
    }

    private fun form(params: JsonObject, outcome: JsonObject) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", "elicit-${UUID.randomUUID()}")
        put("method", "elicitation/create")
        putJsonObject("params") {
            val args = params["arguments"] as? JsonObject
            val name = (args?.get("operation") ?: params["name"]) as? JsonPrimitive
            val phrase = (outcome["confirmationPhrase"] as? JsonPrimitive)?.contentOrNull
            val hint = phrase?.let { " Enter the exact confirmation phrase $it." }.orEmpty()
            put("message", ResultGate.text("Approve ${name?.content} (${outcome["approval"]})?$hint"))
            putJsonObject("requestedSchema") {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("approved") { put("type", "boolean") }
                    if (phrase != null) putJsonObject("confirmationPhrase") { put("type", "string") }
                }
                put("required", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("approved"))))
            }
        }
    }

    fun close() {
        closed = true
        forms.values.forEach { it.complete(null) }
        streams.values.forEach { it.cancel() }
    }

    private companion object {
        val Tracked = setOf("tools/call", "resources/read", "tasks/get")
        const val MaxStreams = 128
        const val MaxFormMillis = 120_000L
        const val MaxProgressMillis = 2 * 60 * 60 * 1000L
    }
}
