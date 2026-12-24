package dev.shibasis.reaktor.tooling.mcp

import dev.shibasis.reaktor.tooling.mcp.door.ResultGate
import dev.shibasis.reaktor.core.network.StatusCode
import dev.shibasis.reaktor.mcp.MCP_REQUEST_VERSION
import dev.shibasis.reaktor.mcp.REAKTOR_MCP_PROTOCOL_VERSION
import dev.shibasis.reaktor.mcp.REAKTOR_MCP_PROTOCOL_VERSIONS
import dev.shibasis.reaktor.mcp.McpCatalogue
import dev.shibasis.reaktor.mcp.ReaktorMcpServer
import dev.shibasis.reaktor.service.HttpMethod
import dev.shibasis.reaktor.service.Request
import dev.shibasis.reaktor.service.Response
import dev.shibasis.reaktor.service.contract.CallFailure
import dev.shibasis.reaktor.service.contract.OutcomeUnknown
import dev.shibasis.reaktor.service.contract.Rejected
import dev.shibasis.reaktor.service.contract.Route
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.Unavailable
import dev.shibasis.reaktor.service.contract.httpAcceptedNanos
import dev.shibasis.reaktor.service.contract.onHttpResponseWritten
import dev.shibasis.reaktor.service.contract.sendHttpProcessing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encodeToString
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

@Serializable
class McpPost(
    val jsonrpc: String? = null,
    val id: JsonElement? = null,
    val method: String? = null,
    val params: JsonElement? = null,
    val result: JsonElement? = null,
    val error: JsonElement? = null,
) : Request() {
    fun message(): JsonObject = buildJsonObject {
        jsonrpc?.let { put("jsonrpc", it) }
        id?.let { put("id", it) }
        method?.let { put("method", it) }
        params?.let { put("params", it) }
        result?.let { put("result", it) }
        error?.let { put("error", it) }
    }
}

@Serializable
class McpListen : Request()

@Serializable
class McpEnd : Request()

@Serializable(with = McpReply.Body::class)
class McpReply(val message: JsonElement?, headers: Map<String, String> = emptyMap(), status: StatusCode = StatusCode.OK) :
    Response(headers.toMutableMap(), status) {
    object Body : KSerializer<McpReply> {
        override val descriptor: SerialDescriptor = JsonElement.serializer().descriptor
        override fun serialize(encoder: Encoder, value: McpReply) = encoder.encodeSerializableValue(JsonElement.serializer(), value.message ?: JsonNull)
        override fun deserialize(decoder: Decoder): McpReply = McpReply(decoder.decodeSerializableValue(JsonElement.serializer()))
    }
}

class McpHttpArrival(val scope: String, val headers: Map<String, String>, val query: Map<String, String>) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

class McpHttpScope(
    val server: ReaktorMcpServer,
    val admit: (McpHttpArrival) -> JsonObject?,
    val opened: (McpHttpSession) -> Unit = {},
    val closed: (McpHttpSession) -> Unit = {},
    val progress: (JsonObject) -> Flow<String>? = { null },
)

class McpHttpSession internal constructor(
    val id: String,
    val scope: String,
    val stamp: JsonObject,
    private val server: ReaktorMcpServer,
    internal val started: Long,
    internal val client: String,
    private val replayFiles: McpReplayFiles?,
    private val clock: () -> Long,
    private val protocolVersion: String? = null,
    private val form: Boolean = false,
    progress: (JsonObject) -> Flow<String>? = { null },
) : AutoCloseable {
    private val notices = MutableSharedFlow<JsonElement>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val listeners = AtomicInteger()
    private val calls = AtomicInteger()
    private val threads = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("mcp/$scope/${id.take(8)}/", 0).factory())
    private val dispatcher = threads.asCoroutineDispatcher()
    private val supervisor = SupervisorJob()
    private val work = CoroutineScope(supervisor + dispatcher)
    private val admission = Semaphore(Concurrency)
    private val connection = server.filteredConnection(::safeResource, ::emit)
    private val activity = McpHttpActivity(server, work, progress, ::emit)

    private fun emit(value: JsonElement) {
        notices.tryEmit(ResultGate.rpc(value, 64 * 1024))
    }

    private fun safeResource(text: String): String {
        val gated = ResultGate.apply(JsonObject(mapOf("text" to JsonPrimitive(text))), 16 * 1024 * 1024)
        check(!gated.truncated) { "Resource exceeds the disclosure limit" }
        return (gated.result.getValue("text") as JsonPrimitive).content
    }

    private val pending = mutableMapOf<String, Pending>()
    private val completedReplays = object : LinkedHashMap<String, CompletedReplay>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CompletedReplay>?): Boolean =
            size > MaxInMemoryReplays
    }
    internal val pendingCount: Int get() = synchronized(pending) { pending.size }
    internal val completedReplayCount: Int get() = synchronized(pending) { completedReplays.size }

    @Volatile var seen: Long = clock()
        private set

    val listening: Boolean get() = listeners.get() > 0

    internal val busy: Boolean get() = calls.get() > 0

    val idle: Boolean get() = !listening && !busy

    internal fun exchange(message: JsonObject, headers: Map<String, String>): Deferred<JsonElement?> {
        if (activity.control(message)) return CompletableDeferred<JsonElement?>().also { it.complete(null) }
        val requestId = message["id"]?.takeUnless { it == JsonNull }
        val method = (message["method"] as? JsonPrimitive)?.contentOrNull
        if (requestId == null || method == null || method !in Replayable) return dispatch { handle(message, headers) }
        val persistReplay = shouldPersistReplay(method, message, headers)
        val key = replayDigest(requestId.toString())
        val fingerprint = replayFingerprint(message)
        return synchronized(pending) {
            pending[key]?.let { original ->
                if (original.fingerprint != fingerprint) throw Rejected(409, "Request ID was used for another call in this session")
                return@synchronized original.reply
            }
            if (replayFiles == null) {
                completedReplays[key]?.let { completed ->
                    if (clock() - completed.completedAt > McpStreamableHttp.ReplayMillis) {
                        completedReplays.remove(key)
                    } else {
                        if (completed.fingerprint != fingerprint) {
                            throw Rejected(409, "Request ID was used for another call in this session")
                        }
                        return@synchronized CompletableDeferred(completed.answer)
                    }
                }
            }
            val reply = dispatch {
                if (persistReplay && replayFiles != null) {
                    val original = replayFiles.reserve(id, key, McpReplayRecord(fingerprint))
                    if (original != null) {
                        return@dispatch resolveReplay(original, fingerprint)
                    }
                    val result = handle(message, headers, key)
                    replayFiles.write(id, key, McpReplayRecord(fingerprint, complete = true, answer = result))
                    result
                } else {
                    replayFiles?.read(id, key)?.let { original ->
                        return@dispatch resolveReplay(original, fingerprint)
                    }
                    val result = handle(message, headers, key)
                    if (persistReplay && replayFiles == null) {
                        rememberCompletedReplay(key, fingerprint, result)
                    }
                    result
                }
            }
            pending[key] = Pending(fingerprint, reply)
            reply.invokeOnCompletion { synchronized(pending) { pending.remove(key) } }
            reply
        }
    }

    private fun shouldPersistReplay(method: String, message: JsonObject, headers: Map<String, String>): Boolean {
        if (hasIdempotencyKey(message, headers)) return true
        if (method != "tools/call") return true
        val params = message["params"] as? JsonObject ?: return false
        val toolName = (params["name"] as? JsonPrimitive)?.contentOrNull ?: return false
        val arguments = params["arguments"] as? JsonObject
        return server.isMutatingTool(toolName, arguments)
    }

    private fun hasIdempotencyKey(message: JsonObject, headers: Map<String, String>): Boolean {
        if (headers.entries.any { (name, value) -> name.equals("Idempotency-Key", ignoreCase = true) && value.isNotBlank() }) {
            return true
        }
        val params = message["params"] as? JsonObject
        val meta = (params?.get("_meta") ?: message["_meta"]) as? JsonObject ?: return false
        return IdempotencyMetaKeys.any { key ->
            (meta[key] as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true
        }
    }

    private fun resolveReplay(original: McpReplayRecord, fingerprint: String): JsonElement? {
        if (original.fingerprint != fingerprint) {
            throw Rejected(409, "Request ID was used for another call in this session")
        }
        if (!original.complete) {
            throw OutcomeUnknown("The previous host did not confirm this request. Inspect its effect before starting a new request.")
        }
        if (original.answerOmitted) {
            throw OutcomeUnknown("The previous call finished and its answer exceeded the replay budget.")
        }
        return original.answer
    }

    private fun rememberCompletedReplay(key: String, fingerprint: String, answer: JsonElement?) {
        val now = clock()
        synchronized(pending) {
            completedReplays[key] = CompletedReplay(fingerprint, answer, now)
        }
    }

    private fun dispatch(block: suspend () -> JsonElement?): Deferred<JsonElement?> {
        seen = clock()
        calls.incrementAndGet()
        return work.async { admission.withPermit { block() } }.also { call ->
            call.invokeOnCompletion { seen = clock(); calls.decrementAndGet() }
        }
    }

    private suspend fun handle(
        message: JsonObject, headers: Map<String, String>, key: String? = null,
    ): JsonElement? {
        val params = message["params"] as? JsonObject
        val meta = (params?.get("_meta") ?: message["_meta"]) as? JsonObject
        val state = (params?.get("requestState") ?: meta?.get("requestState")) as? JsonObject
        val original = (state?.get("transportId") as? JsonPrimitive)?.contentOrNull?.takeIf {
            (params?.get("inputResponses") ?: meta?.get("inputResponses")) != null &&
                it.startsWith("$id:") && Digest.matches(it.substringAfter(':'))
        }
        val request = stamped(message, stamp, original ?: key?.let { "$id:$it" })
        val implicit = headers.keys.none { it.equals(VersionHeader, true) } && meta?.get(MCP_REQUEST_VERSION) == null
        val negotiated = if (implicit && protocolVersion != null && message["method"] != JsonPrimitive("initialize")) {
            headers + (VersionHeader to protocolVersion)
        } else headers
        fun unwrapFormReply(next: JsonObject, reply: JsonElement?): JsonElement? {
            val result = (reply as? JsonObject)?.get("result") as? JsonObject
            return if (next !== request && reply is JsonObject && result != null) {
                JsonObject(reply + ("result" to JsonObject(result - "resultType" - "_meta")))
            } else reply
        }
        return activity.exchange(
            request = request,
            allowForm = form && listening,
            dispatch = { next ->
                val inbound = if (next === request) negotiated else headers.filterKeys { !it.equals(VersionHeader, true) }
                unwrapFormReply(next, connection.handleSuspending(next.toString(), inbound))
            },
            dispatchBlocking = { next ->
                val inbound = if (next === request) negotiated else headers.filterKeys { !it.equals(VersionHeader, true) }
                unwrapFormReply(next, connection.handle(next.toString(), inbound))
            },
        )?.let { ResultGate.rpc(it) }
    }

    private class Pending(val fingerprint: String, val reply: Deferred<JsonElement?>)
    private class CompletedReplay(val fingerprint: String, val answer: JsonElement?, val completedAt: Long)

    internal fun notices(): Flow<JsonElement> {
        seen = clock()
        return notices.onSubscription {
            listeners.incrementAndGet()
            if (!supervisor.isActive) emit(JsonNull)
        }.takeWhile { it != JsonNull }
            .onCompletion { seen = clock(); listeners.decrementAndGet() }
    }

    override fun close() = retire()

    internal fun retire(after: () -> Unit = {}) {
        activity.close()
        notices.tryEmit(JsonNull)
        supervisor.invokeOnCompletion {
            synchronized(pending) { completedReplays.clear() }
            try { connection.close() } finally { try { after() } finally { dispatcher.close() } }
        }
        supervisor.complete()
    }

    private companion object {
        const val Concurrency = 8
        const val MaxInMemoryReplays = 256
        const val VersionHeader = "MCP-Protocol-Version"
        val Digest = Regex("[0-9a-f]{64}")
        val Replayable = setOf("tools/call", "tasks/update", "tasks/cancel")
        val IdempotencyMetaKeys = listOf("idempotencyKey", "idempotency-key", "Idempotency-Key")
    }
}

private fun stamped(message: JsonObject, stamp: JsonObject, requestId: String? = null): JsonObject {
    val params = message["params"] ?: JsonObject(emptyMap())
    if (message["method"] == null || params !is JsonObject) return message
    val supplied = params["_meta"] ?: message["_meta"]
    if (supplied != null && supplied !is JsonObject) return message
    val meta = (supplied as? JsonObject).orEmpty() - stamp.keys - McpStreamableHttp.RequestKey + stamp +
        (requestId?.let { mapOf(McpStreamableHttp.RequestKey to JsonPrimitive(it)) } ?: emptyMap())
    return JsonObject(message + ("params" to JsonObject(params + ("_meta" to JsonObject(meta)))))
}

@Serializable
data class McpSessionRecord(
    val id: String,
    val scope: String,
    val stamp: JsonObject,
    val seen: Long,
    val started: Long = seen,
    val client: String = "unknown",
    val protocolVersion: String? = null,
    val form: Boolean = false,
)

interface McpSessionTable {
    fun read(): List<McpSessionRecord>
    fun write(records: List<McpSessionRecord>)
}

class McpSessionFile(private val path: Path) : McpSessionTable {
    internal val replays = McpReplayFiles(path.resolveSibling(path.fileName.toString() + ".requests"))

    override fun read(): List<McpSessionRecord> =
        runCatching { Json.decodeFromString<List<McpSessionRecord>>(Files.readString(path)) }.getOrDefault(emptyList())

    @Synchronized override fun write(records: List<McpSessionRecord>) {
        Files.createDirectories(path.parent)
        val staged = Files.createTempFile(path.parent, path.fileName.toString(), ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        try {
            Files.writeString(staged, Json.encodeToString(records))
            Files.move(staged, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally { Files.deleteIfExists(staged) }
    }
}

class McpStreamableHttp(
    private val table: McpSessionTable? = null,
    private val retainMillis: Long = RetainMillis,
    private val knownScope: (String) -> Boolean = { false },
    private val requestMillis: Long = RequestMillis,
    private val log: (String) -> Unit = ::println,
    warming: Boolean = false,
    private val standIn: (String) -> McpHttpScope? = { null },
    private val clock: () -> Long = System::currentTimeMillis,
    private val authenticate: (McpHttpArrival) -> Boolean = { true },
    private val closeConnection: Boolean = false,
    private val oauthDiscoveryConfigured: Boolean = false,
    private val scopes: (String) -> McpHttpScope?,
) : Service("mcp.http"), AutoCloseable {
    private val sessions = ConcurrentHashMap<String, McpHttpSession>()
    private val retained = ConcurrentHashMap<String, McpSessionRecord>()
    private val activation = CompletableDeferred<Unit>()
    private val replays = (table as? McpSessionFile)?.replays
    private val persistLock = Any()
    private val admission = Any()
    private val streamEpoch = MutableStateFlow(0L)
    private var retired = false
    private var accepting = true
    private var requests = 0
    private var sealed = false

    val message by post<McpPost, McpReply>("/mcp/{scope}")
    val events by stream<McpListen, JsonElement>(Route(HttpMethod.GET, "/mcp/{scope}"))
    val end by delete<McpEnd, McpReply>("/mcp/{scope}")

    init {
        message.handle(::receive)
        events.handleOpening(::listen)
        end.handle(::finish)
        if (!warming) activate()
    }

    fun activate() {
        val changed = synchronized(retained) {
            if (activation.isCompleted) return
            val now = clock()
            val saved = table?.read().orEmpty()
            saved.sortedByDescending { it.seen }.forEach { record ->
                if (retained.size < Capacity && now - record.seen <= retainMillis && fits(record)) retained[record.id] = record
            }
            saved.forEach { if (!retained.containsKey(it.id)) forgetReplay(it.id) }
            runCatching { replays?.sweepOrphans(retained.keys) }
                .onFailure { log("MCP session replay cleanup failed") }
            activation.complete(Unit)
            saved.size != retained.size
        }
        if (changed) persist()
    }

    fun sessions(scope: String): List<McpHttpSession> = sessions.values.filter { it.scope == scope }

    fun release(scope: String) {
        val released = synchronized(retained) {
            if (sealed) return
            sessions(scope).forEach { close(it, "close", "scope-unmounted", forget = false) }
            true
        }
        if (released) persist()
    }

    fun expire(idleMillis: Long, now: Long = clock()) {
        val (expiredIds, replaySessionIds) = synchronized(retained) {
            if (sealed || !activation.isCompleted) return
            sessions.values.filter { it.idle && now - it.seen > idleMillis }.forEach {
                close(it, "suspend", "idle", forget = false, now)
            }
            val expired = pruneRetainedInMemory(now)
            expired to retained.keys.toList()
        }
        expiredIds.forEach(::forgetReplay)
        replays?.let { files ->
            val cutoff = now - minOf(retainMillis, ReplayMillis)
            replaySessionIds.forEach { id ->
                runCatching { files.expire(id, cutoff) }
                    .onFailure { log("MCP session replay cleanup failed") }
            }
        }
        persist()
    }

    private fun cutoff(permanent: Boolean) = synchronized(admission) {
        retired = retired || permanent
        accepting = false
        streamEpoch.value++
    }

    suspend fun drain(waitMillis: Long, idle: () -> Boolean = { true }): Boolean {
        cutoff(permanent = false)
        return withTimeoutOrNull(waitMillis) {
            while (synchronized(admission) { requests > 0 } || sessions.values.any { it.busy } || !idle()) delay(10)
            true
        } ?: false
    }

    fun resumeAdmission() {
        synchronized(admission) { accepting = !retired }
    }

    override fun close() {
        cutoff(permanent = true)
        val shouldPersist = synchronized(retained) {
            if (sealed) return
            sessions.values.toList().forEach { close(it, "close", "host-retired", forget = false) }
            sealed = true
            true
        }
        if (shouldPersist) persist(allowSealed = true)
    }

    private suspend fun receive(request: McpPost): McpReply {
        val arrival = arrival(request)
        val trace = RequestTiming(request.httpAcceptedNanos ?: System.nanoTime(), requestMillis)
        refusal(arrival)?.let { (status, reason) -> return refused(status, reason) }
        var reached = false
        val reply = try {
            admitted {
                withContext(Dispatchers.IO) { standInReply(request, arrival, trace) }?.let { return@admitted it }
                val opening = request.method == Opening && request.id != null && arrival.header(SessionHeader) == null
                val (id, call) = withContext(Dispatchers.IO) {
                    resolve(arrival, trace, if (opening) request else null) { it.id to it.exchange(request.message(), arrival.headers) }
                }
                reached = true
                reply(id, trace.owner { call.await() })
            }
        } catch (failure: CallFailure) {
            val call = request.id?.takeUnless { it == JsonNull }?.takeIf { request.method == "tools/call" && failure is Unavailable && !reached }
            if (call != null) unanswered(call, arrival, failure.message.orEmpty())
            else refused(failure.status, failure.message.orEmpty(), request.id, failure is Unavailable && failure.retryAfter != null)
        }
        if (!request.onHttpResponseWritten { trace.report(arrival.scope, reply.transportStatusCode.code, it, log) }) {
            trace.report(arrival.scope, reply.transportStatusCode.code, 0, log)
        }
        val clientClose = arrival.header("Connection")
            ?.split(',')
            ?.any { it.trim().equals("close", ignoreCase = true) } == true
        if (closeConnection || clientClose || synchronized(admission) { !accepting || retired }) {
            reply.headers["Connection"] = "close"
        }
        return reply
    }

    private fun standInReply(request: McpPost, arrival: McpHttpArrival, trace: RequestTiming): McpReply? {
        val notice = request.id == null || request.id == JsonNull
        if (!notice && request.method !in Handshake) return null
        val id = arrival.header(SessionHeader)
            ?: return if (!notice && request.method == Opening) greet(request, arrival, trace) else null
        if (request.method == Opening) return null
        val scope = standIn(arrival.scope) ?: return null
        val record = trace.lookup {
            synchronized(retained) {
                if (sealed || scopes(arrival.scope) != null) return null
                val saved = if (activation.isCompleted) retained[id] else table?.read()?.firstOrNull { it.id == id }
                saved?.takeIf { it.scope == arrival.scope && clock() - it.seen <= retainMillis }
            }
        } ?: return null
        if (scope.admit(arrival) == null) return null
        val answer = if (notice) null else scope.server.handle(stamped(request.message(), record.stamp).toString(), arrival.headers)
        synchronized(retained) {
            retained[id]?.takeIf { it == record }?.let { retained[id] = it.copy(seen = clock()) }
        }
        return reply(id, answer)
    }

    private fun greet(request: McpPost, arrival: McpHttpArrival, trace: RequestTiming): McpReply? {
        val scope = standIn(arrival.scope) ?: return null
        val expiredIds = ArrayList<String>()
        val record = try {
            trace.lookup {
                synchronized(retained) {
                    if (sealed || !activation.isCompleted || scopes(arrival.scope) != null) return null
                    val stamp = scope.admit(arrival) ?: throw Rejected(403, AuthHintMessage)
                    record(arrival, stamp, request, expiredIds).also { retained[it.id] = it }
                }
            }
        } finally {
            if (expiredIds.isNotEmpty()) expiredIds.forEach(::forgetReplay)
        }
        persist()
        lifecycle("open", "stand-in", record)
        return reply(record.id, scope.server.handle(stamped(request.message(), record.stamp).toString(), arrival.headers))
    }

    private fun reply(id: String, answer: JsonElement?) =
        McpReply(
            answer?.let { ResultGate.rpc(it) }, mapOf(SessionHeader to id),
            if (answer == null) StatusCode.ACCEPTED else StatusCode.OK,
        )

    private fun unanswered(id: JsonElement, arrival: McpHttpArrival, reason: String) = McpReply(buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        putJsonObject("result") {
            putJsonArray("content") {
                addJsonObject {
                    put("type", "text")
                    put("text", "${ResultGate.text(reason)} Nothing ran.".trim())
                }
            }
            put("isError", true)
        }
    }, arrival.header(SessionHeader)?.let { mapOf(SessionHeader to it) }.orEmpty())

    private suspend fun listen(request: McpListen): Flow<JsonElement> {
        val arrival = arrival(request)
        refusal(arrival)?.let { (status, reason) -> throw Rejected(status, reason) }
        return admitted {
            val generation = streamEpoch.value
            awaiting(arrival)?.let { return@admitted untilCutoff(generation, it) }
            val trace = RequestTiming(request.httpAcceptedNanos ?: System.nanoTime(), requestMillis)
            val notices = try {
                withContext(Dispatchers.IO) {
                    resolve(arrival, trace, processing = request::sendHttpProcessing, use = McpHttpSession::notices)
                }
            } catch (failure: CallFailure) {
                if (!request.onHttpResponseWritten { trace.report(arrival.scope, failure.status, it, log) }) {
                    trace.report(arrival.scope, failure.status, 0, log)
                }
                throw failure
            }
            trace.report(arrival.scope, 200, 0, log)
            untilCutoff(generation, notices)
        }
    }

    /** A GET may start collecting after its handshake. Re-check admission and terminate even a silent stream. */
    private fun untilCutoff(generation: Long, source: Flow<JsonElement>): Flow<JsonElement> = channelFlow {
        synchronized(admission) {
            if (!accepting || generation != streamEpoch.value) return@channelFlow
            requests++
        }
        try {
            val pump = launch { source.collect { send(it) } }
            val stop = launch {
                streamEpoch.first { it != generation }
                pump.cancel()
            }
            try {
                pump.join()
            } finally {
                stop.cancel()
            }
        } finally {
            synchronized(admission) { requests-- }
        }
    }

    private fun awaiting(arrival: McpHttpArrival): Flow<JsonElement>? {
        val id = arrival.header(SessionHeader) ?: return null
        val standing = standIn(arrival.scope) ?: return null
        synchronized(retained) {
            if (sealed || !activation.isCompleted || scopes(arrival.scope) != null) return null
            retainedFor(id, arrival) ?: return null
        }
        if (standing.admit(arrival) == null) return null
        return flow {
            var mounted = scopes(arrival.scope)
            while (mounted == null) {
                if (synchronized(retained) { sealed || retainedFor(id, arrival) == null }) return@flow
                delay(WaitMillis)
                mounted = scopes(arrival.scope)
            }
            val session = synchronized(retained) { if (sealed) null else reopen(id, mounted, arrival) } ?: return@flow
            if (McpCatalogue.tools(standing.server) != McpCatalogue.tools(mounted.server)) emit(ToolsChanged)
            emitAll(session.notices())
        }
    }

    private inline fun <T> admitted(block: () -> T): T {
        synchronized(admission) {
            if (!accepting) throw Unavailable("The kernel is handing over this connection. Retry the same request.", retryAfter = 1.seconds)
            requests++
        }
        try {
            return block()
        } finally {
            synchronized(admission) { requests-- }
        }
    }

    private suspend fun finish(request: McpEnd): McpReply {
        val arrival = arrival(request)
        refusal(arrival)?.let { (status, reason) -> return refused(status, reason) }
        val id = arrival.header(SessionHeader) ?: return refused(400, "$SessionHeader is required")
        return try {
            withContext(Dispatchers.IO) {
                admitted {
                    awaitActivation(requestMillis, null)
                    val forgetReplayNow = synchronized(retained) {
                        val session = sessions[id]?.takeIf { it.scope == arrival.scope }
                        when {
                            session != null -> {
                                close(session, "close", "client-ended", forget = true)
                                false
                            }
                            retainedFor(id, arrival) != null -> {
                                retained.remove(id)?.let { lifecycle("close", "client-ended", it) }
                                true
                            }
                            else -> return@withContext refused(404, "Session is not open")
                        }
                    }
                    if (forgetReplayNow) forgetReplay(id)
                    persist()
                    McpReply(null, status = StatusCode.NO_CONTENT)
                }
            }
        } catch (failure: CallFailure) {
            refused(failure.status, failure.message.orEmpty(), retry = failure is Unavailable && failure.retryAfter != null)
        }
    }

    private suspend fun awaitActivation(waitMillis: Long, processing: (() -> Unit)?) {
        if (activation.isCompleted) return
        awaitAvailable(waitMillis, processing) { Unit.takeIf { activation.isCompleted } }
            ?: throw Unavailable("The replacement kernel is still preparing. Retry this request.", retryAfter = 1.seconds)
    }

    private suspend fun <T> resolve(
        arrival: McpHttpArrival, trace: RequestTiming, opening: McpPost? = null, processing: (() -> Unit)? = null,
        use: (McpHttpSession) -> T,
    ): T {
        val id = arrival.header(SessionHeader)
        if (id == null && opening == null) throw Rejected(400, "$SessionHeader is required after initialize")
        if (!activation.isCompleted) trace.mount { awaitActivation(trace.remaining, processing) }
        val record = trace.lookup {
            synchronized(retained) {
                id?.let(sessions::get)?.takeIf { it.scope == arrival.scope }?.let { return use(it) }
                if (id == null) null else retainedFor(id, arrival) ?: throw Rejected(404, "Session is not open; initialize again")
            }
        }
        val scope = trace.mount {
            scopes(arrival.scope) ?: if (record != null || knownScope(arrival.scope)) {
                awaitAvailable(trace.remaining, processing) { scopes(arrival.scope) }
                    ?: throw Unavailable("The workspace is still mounting. Retry this request.", retryAfter = 1.seconds)
            } else throw Rejected(404, "No MCP server is mounted at /mcp/${arrival.scope}")
        }
        val expiredIds = ArrayList<String>()
        var openedNew = false
        val answer = try {
            synchronized(retained) {
                val session = if (record != null) {
                    reopen(record.id, scope, arrival) ?: throw Rejected(404, "Session is not open; initialize again")
                } else {
                    open(arrival, scope, opening, expiredIds)?.also { openedNew = true }
                        ?: throw Rejected(403, AuthHintMessage)
                }
                use(session)
            }
        } finally {
            if (expiredIds.isNotEmpty()) expiredIds.forEach(::forgetReplay)
        }
        if (openedNew) persist()
        return answer
    }

    private fun open(
        arrival: McpHttpArrival,
        scope: McpHttpScope,
        opening: McpPost?,
        expiredOut: MutableList<String>,
    ): McpHttpSession? {
        val stamp = scope.admit(arrival) ?: return null
        val record = record(arrival, stamp, opening, expiredOut)
        return McpHttpSession(
            record.id, record.scope, record.stamp, scope.server, record.started, record.client,
            replays, clock, record.protocolVersion, record.form, scope.progress,
        ).also { session ->
            sessions[record.id] = session
            retained[record.id] = record
            scope.opened(session)
        }
    }

    private fun record(
        arrival: McpHttpArrival,
        stamp: JsonObject,
        opening: McpPost?,
        expiredOut: MutableList<String>,
    ): McpSessionRecord {
        val now = clock()
        if (retained.size >= Capacity) {
            expiredOut.addAll(pruneRetainedInMemory(now))
            if (retained.size >= Capacity) throw Unavailable("MCP session capacity is reserved for existing sessions.", retryAfter = 1.seconds)
        }
        val id = UUID.randomUUID().toString()
        val params = opening?.params as? JsonObject
        val requested = (params?.get("protocolVersion") as? JsonPrimitive)?.contentOrNull
        val capabilities = params?.get("capabilities") as? JsonObject
        val elicitation = capabilities?.get("elicitation") as? JsonObject
        val version = requested?.takeIf { it in REAKTOR_MCP_PROTOCOL_VERSIONS } ?: REAKTOR_MCP_PROTOCOL_VERSION
        val record = McpSessionRecord(
            id, arrival.scope, JsonObject(stamp + (SessionKey to JsonPrimitive(id))), now, now, clientName(opening),
            version, elicitation != null && (elicitation.isEmpty() || elicitation["form"] is JsonObject),
        )
        if (!fits(record)) throw Rejected(400, "MCP session metadata exceeds its size limit")
        return record
    }

    private suspend fun <T : Any> awaitAvailable(waitMillis: Long, processing: (() -> Unit)?, ready: () -> T?): T? =
        withTimeoutOrNull(waitMillis) {
            var lastBeat = 0L
            var value = ready()
            while (value == null) {
                val now = System.nanoTime()
                if (processing != null && (lastBeat == 0L || NANOSECONDS.toMillis(now - lastBeat) >= WarmingBeatMillis)) {
                    processing()
                    lastBeat = now
                }
                delay(50)
                value = ready()
            }
            value
        }

    private fun retainedFor(id: String, arrival: McpHttpArrival): McpSessionRecord? =
        retained[id]?.takeIf { it.scope == arrival.scope && clock() - it.seen <= retainMillis }

    private fun reopen(id: String, scope: McpHttpScope, arrival: McpHttpArrival): McpHttpSession? {
        sessions[id]?.let { return it }
        val record = retainedFor(id, arrival) ?: return null
        if (scope.admit(arrival) == null) return null
        return McpHttpSession(
            record.id, record.scope, record.stamp, scope.server, record.started, record.client,
            replays, clock, record.protocolVersion, record.form, scope.progress,
        ).also { session ->
            sessions[record.id] = session
            scope.opened(session)
            lifecycle("resume", "retained-session", record)
        }
    }

    private fun pruneRetainedInMemory(now: Long): List<String> {
        val expired = ArrayList<String>()
        retained.values.filter { !sessions.containsKey(it.id) && now - it.seen > retainMillis }
            .forEach {
                retained.remove(it.id)?.let { record ->
                    lifecycle("expire", "retention-ended", record, now)
                    expired.add(record.id)
                }
            }
        return expired
    }

    private fun fits(record: McpSessionRecord) =
        SessionRecordJson.encodeToString(record.copy(seen = Long.MIN_VALUE)).encodeToByteArray().size <= MaxRecordBytes

    private fun close(session: McpHttpSession, event: String, reason: String, forget: Boolean, now: Long = clock()) {
        if (!sessions.remove(session.id, session)) return
        val record = if (forget) retained.remove(session.id) else retained.computeIfPresent(session.id) { _, old -> old.copy(seen = session.seen) }
        record?.let { lifecycle(event, reason, it, now) }
        try { scopes(session.scope)?.closed?.invoke(session) } finally {
            session.retire { if (forget) forgetReplay(session.id) }
        }
    }

    private fun forgetReplay(id: String) {
        runCatching { replays?.forget(id) }.onFailure { log("MCP session replay cleanup failed") }
    }

    private fun persist(allowSealed: Boolean = false) {
        val store = table ?: return
        synchronized(persistLock) {
            val snapshot = synchronized(retained) {
                if (!activation.isCompleted || (!allowSealed && sealed)) return@synchronized null
                sessions.values.forEach { session ->
                    retained.computeIfPresent(session.id) { _, record -> record.copy(seen = session.seen) }
                }
                retained.values.sortedBy { it.seen }
            } ?: return
            runCatching { store.write(snapshot) }
                .onFailure { log("MCP sessions were not saved") }
        }
    }

    private fun lifecycle(event: String, reason: String, record: McpSessionRecord, now: Long = clock()) {
        log("MCP session event=$event reason=$reason id=${record.id} scope=${label(record.scope)} client=${label(record.client)} age_ms=${(now - record.started).coerceAtLeast(0)}")
    }

    private fun clientName(request: McpPost?): String {
        val client = (request?.params as? JsonObject)?.get("clientInfo") as? JsonObject
        return label((client?.get("name") as? JsonPrimitive)?.contentOrNull.orEmpty())
    }

    private class RequestTiming(private val accepted: Long, private val budget: Long) {
        private val accept = System.nanoTime() - accepted
        private var lookup = 0L
        private var mount = 0L
        private var owner = 0L
        val remaining: Long get() = budget - NANOSECONDS.toMillis(System.nanoTime() - accepted)

        inline fun <T> lookup(block: () -> T): T {
            val started = System.nanoTime()
            try { return block() } finally { lookup = System.nanoTime() - started }
        }

        inline fun <T> mount(block: () -> T): T {
            val started = System.nanoTime()
            try { return block() } finally { mount += System.nanoTime() - started }
        }

        inline fun <T> owner(block: () -> T): T {
            val started = System.nanoTime()
            try { return block() } finally { owner = System.nanoTime() - started }
        }

        fun report(scope: String, status: Int, write: Long, log: (String) -> Unit) {
            val elapsed = NANOSECONDS.toMillis(System.nanoTime() - accepted)
            if (elapsed < SlowMillis && status != 503 && status != 504) return
            log("MCP request scope=${label(scope)} status=$status total_ms=$elapsed accept_ms=${NANOSECONDS.toMillis(accept)} " +
                "lookup_ms=${NANOSECONDS.toMillis(lookup)} mount_ms=${NANOSECONDS.toMillis(mount)} " +
                "owner_ms=${NANOSECONDS.toMillis(owner)} write_ms=${NANOSECONDS.toMillis(write)}")
        }
    }

    private fun arrival(request: Request) = McpHttpArrival(request.pathParams.getValue("scope"), request.headers, request.queryParams)

    private fun refusal(arrival: McpHttpArrival): Pair<Int, String>? {
        val host = arrival.header("Host")
        if (host == null || !loopback("http://$host")) return 403 to "Invalid Host header"
        val origin = arrival.header("Origin")
        if (origin != null && !loopback(origin)) return 403 to "Origin is not permitted"
        // A session id selects state. Authenticate before live, retained, replay and handoff paths diverge.
        if (!authenticate(arrival)) {
            val status = if (arrival.header("Authorization").isNullOrBlank()) 401 else 403
            return status to AuthHintMessage
        }
        if (arrival.header(SessionHeader) != null) {
            val mounted = scopes(arrival.scope)
            if (mounted != null && mounted.admit(arrival) == null) return 403 to "Session access denied"
        }
        return null
    }

    private fun refused(status: Int, reason: String, id: JsonElement? = null, retry: Boolean = false): McpReply {
        val headers = buildMap {
            if (retry) put("Retry-After", "1")
            if (oauthDiscoveryConfigured && (status == 401 || status == 403) && reason == AuthHintMessage) {
                put("WWW-Authenticate", "Bearer")
            }
        }
        return McpReply(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id ?: JsonNull)
                putJsonObject("error") { put("code", -32000); put("message", ResultGate.text(reason)) }
            },
            headers,
            StatusCode.entries.firstOrNull { it.code == status } ?: StatusCode.INTERNAL_SERVER_ERROR,
        )
    }

    private fun loopback(value: String): Boolean = runCatching {
        val uri = URI(value)
        uri.scheme in setOf("http", "https") && uri.host?.removePrefix("[")?.removeSuffix("]")?.lowercase() in setOf("127.0.0.1", "localhost", "::1")
    }.getOrDefault(false)

    companion object {
        const val SessionHeader = "Mcp-Session-Id"
        const val SessionKey = "reaktor/session"
        const val RetainMillis = 24 * 60 * 60 * 1000L
        const val RequestKey = "reaktor/request-id"
        internal const val AuthHintMessage =
            "The workspace does not admit this caller. Pass 'Authorization: Bearer <token>' (from ~/.reaktor/kernel/mcp-token) or connect via 'reaktor mcp --stdio'."
        private const val RequestMillis = 24_000L
        private const val WarmingBeatMillis = 5_000L
        private const val WaitMillis = 100L
        private const val SlowMillis = 1_000L

        /**
         * Only `initialize` opens a session. A client whose `server/discover` succeeds stops sending a session id,
         * and every later request here needs one. Refusing the probe sends that client back to `initialize`.
         */
        private const val Opening = "initialize"
        private val Handshake = setOf(
            Opening, "server/discover", "ping",
            "tools/list", "resources/list", "resources/templates/list", "prompts/list",
        )
        private val ToolsChanged = buildJsonObject { put("jsonrpc", "2.0"); put("method", "notifications/tools/list_changed") }
        internal const val ReplayMillis = 30 * 60 * 1000L
        private val SessionRecordJson = Json { encodeDefaults = true }
        private val Label = Regex("[a-zA-Z0-9._-]{1,80}")
        private fun label(text: String): String = text.takeIf(Label::matches) ?: "unknown"
        internal const val Capacity = 512
        internal const val MaxRecordBytes = 4 * 1024
    }
}
