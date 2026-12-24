package dev.shibasis.reaktor.conductor.appserver

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.cli.ClaudeEndpoints
import dev.shibasis.reaktor.conductor.cli.claudeArgv
import dev.shibasis.reaktor.conductor.worklog.ClaudeLog
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import java.io.File
import java.io.Writer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Interactive Claude Code control for one turn, with native session continuation on subsequent turns.
 *
 * `--input-format stream-json` keeps stdin live, so a session outlasts a turn. Verified against
 * 2.1.270 by driving it: a user message on stdin starts a turn, the same `stream-json` output the
 * batch adapter already parses comes back, the session stays alive after `result`, and a
 * `control_request` with subtype `interrupt` is answered with a `control_response`.
 *
 * One honest asymmetry with Codex: **Claude publishes no turn id.** Codex gives one and accepts it
 * as a steering precondition. Here the session numbers its own turns so stale steering is still
 * rejected, but the id is Reaktor's, not the provider's, and it is not interchangeable with one.
 */
class ClaudeCodeSessionRuntime(
    private val binary: String = "claude",
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : InteractiveAgentRuntime {
    override val kind: RuntimeKind = RuntimeKind.ClaudeCode

    override val interactive = Qualification(
        advertised = true, configured = true, implemented = true,
        // Qualification of individual controls is recorded by the workspace host.
        qualifiedBy = "ClaudeCodeSessionLiveTest",
    )

    override fun run(request: AgentRequest): Flow<AgentEvent> = channelFlow {
        val session = runCatchingCancellable { open(request) }.getOrElse { failure ->
            send(AgentEvent.Finished(request.agent.id, AgentOutcome(
                request.agent.id, "", false, failure = failure.message ?: "Could not start $binary")))
            return@channelFlow
        }
        try {
            session.events.collect { send(it) }
        } finally {
            withContext(NonCancellable) {
                runCatchingCancellable { session.interrupt() }
                session.close()
            }
        }
    }

    override suspend fun open(request: AgentRequest): AgentSession {
        val directory = File(request.workingDirectory)
        require(directory.isDirectory) { "Working directory does not exist: ${directory.absolutePath}" }

        // The batch argv already resolves model, effort, tools, MCP and resume the same way; only
        // the transport flags differ, so the flag logic stays in one place.
        val argv = claudeArgv(request, binary).drop(3)
        val flags = buildList {
            add(binary); add("-p")
            add("--input-format"); add("stream-json")
            // Anything that would prompt is routed to us rather than auto-denied.
            add("--permission-prompts"); add("host")
            add("--permission-prompt-tool"); add("stdio")
            addAll(argv)
        }

        val process = ProcessBuilder(flags).directory(directory).redirectErrorStream(false)
            .apply { environment().putAll(request.environment + ClaudeEndpoints.of(request.agent.model)) }.start()
        return ClaudeCodeSession(request, process, scope)
    }
}

private class ClaudeCodeSession(
    private val request: AgentRequest,
    private val process: Process,
    private val scope: CoroutineScope,
) : AgentSession {
    private val agent = request.agent.id
    private val stdin: Writer = process.outputStream.writer()
    private val writeLock = Any()
    private val turns = AtomicLong()
    private val controls = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    private val stderr = StringBuilder()
    private val pending = ConcurrentHashMap<String, ClaudeRequest>()
    private val generation = java.util.UUID.randomUUID().toString()
    @Volatile private var interrupted = false
    private var queued = 0

    @Volatile private var turn: String? = null
    override val activeTurn: String? get() = turn

    init {
        scope.launch(Dispatchers.IO) {
            runCatching {
                process.errorStream.bufferedReader().forEachLine {
                    synchronized(stderr) { if (stderr.length < 8000) stderr.append(it).append('\n') }
                }
            }
        }
    }

    override val events: Flow<AgentEvent> = channelFlow {
        val parser = ClaudeLog(request.workingDirectory, cli = true) { null }
        val effort = request.agent.effort?.let { EffortRecord(requested = it, resolved = it) } ?: EffortRecord.none
        val lines = Channel<String>(256)
        // Deliberately NOT a child of this channelFlow. A blocking stream read cannot be
        // cancelled, so a child would keep the flow from ever completing once the turn ends.
        val reader = scope.launch(Dispatchers.IO) {
            runCatching { process.inputStream.bufferedReader().forEachLine { lines.trySendBlocking(it) } }
            lines.close()
        }

        val timeoutMillis = request.agent.budget.timeoutMillis
        val deadline = System.currentTimeMillis() + timeoutMillis
        val timedOut = AtomicBoolean(false)
        val waitingAtTimeout = AtomicBoolean(false)
        val startupFailure = AtomicReference<String?>(null)

        val initialized = CompletableDeferred<JsonObject>()
        val initId = "$generation-initialize"
        controls[initId] = initialized
        write(buildJsonObject {
            put("type", "control_request"); put("request_id", initId)
            putJsonObject("request") { put("subtype", "initialize") }
        })
        val startup = launch {
            try {
                val initBudget = minOf(60_000L, (deadline - System.currentTimeMillis()).coerceAtLeast(1L))
                val response = withTimeoutOrNull(initBudget) { initialized.await() }
                if (response == null) {
                    val exceeded = System.currentTimeMillis() >= deadline
                    timedOut.set(exceeded)
                    startupFailure.set(
                        if (exceeded) {
                            "The turn passed its $timeoutMillis ms budget while initializing Claude Code"
                        } else {
                            "Claude Code did not initialize within $initBudget ms"
                        },
                    )
                    lines.close()
                    return@launch
                }
                if (response["subtype"]?.jsonPrimitive?.contentOrNull != "success") {
                    startupFailure.set(
                        response["error"]?.jsonPrimitive?.contentOrNull ?: "Claude initialization failed",
                    )
                    lines.close()
                    return@launch
                }
                val startedTurn = synchronized(writeLock) {
                    if (interrupted) return@synchronized null
                    "$generation-turn-${turns.incrementAndGet()}".also { id ->
                        turn = id
                        writeUser(request.prompt)
                    }
                }
                startedTurn?.let { send(AgentEvent.TurnStarted(agent, it)) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                startupFailure.set(failure.message ?: "Claude initialization failed")
                lines.close()
            }
        }

        var afterResult = false
        var abandoned: List<String> = emptyList()
        try {
            while (true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) {
                    timedOut.set(true)
                    waitingAtTimeout.set(pending.isNotEmpty())
                    break
                }
                val waitMillis = if (afterResult) minOf(500L, remaining) else remaining
                val next = withTimeoutOrNull(waitMillis) { lines.receiveCatching() }
                if (next == null) {
                    if (afterResult && System.currentTimeMillis() < deadline) break
                    timedOut.set(true)
                    waitingAtTimeout.set(pending.isNotEmpty())
                    break
                }
                val line = next.getOrNull() ?: break
                val message = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull()
                when (message?.get("type")?.jsonPrimitive?.contentOrNull) {
                    // Answers to our own control requests never reach the transcript parser.
                    "control_response" -> {
                        val response = message.objectOrEmpty("response")
                        val id = response["request_id"]?.jsonPrimitive?.contentOrNull
                        if (id != null) controls.remove(id)?.complete(response)
                        continue
                    }
                    // The CLI asking us for a tool decision.
                    "control_request" -> {
                        afterResult = false
                        val ask = claudeRequest(message, generation, turn)
                        if (ask != null) {
                            pending[ask.pending.id] = ask
                            send(AgentEvent.RequestPending(agent, ask.pending))
                        } else write(buildJsonObject {
                            put("type", "control_response")
                            putJsonObject("response") {
                                put("subtype", "error"); put("request_id", message["request_id"] ?: JsonNull)
                                put("error", "Unsupported control request")
                            }
                        })
                        continue
                    }
                }
                if (message?.get("type")?.jsonPrimitive?.contentOrNull == "control_cancel_request") {
                    val id = message["request_id"]?.jsonPrimitive?.contentOrNull
                    pending.values.firstOrNull { it.id == id }?.let {
                        pending.remove(it.pending.id)
                        send(AgentEvent.RequestResolved(agent, it.pending.id, null))
                    }
                    continue
                }
                afterResult = false
                if (message != null) parser.events(message, agent).forEach { send(it) }
                if (message?.get("type")?.jsonPrimitive?.contentOrNull == "result") {
                    val finished = synchronized(writeLock) {
                        queued--
                        (queued <= 0).also { if (it) turn = null }
                    }
                    if (finished) break
                    afterResult = true
                }
            }
        } finally {
            abandoned = synchronized(pending) { pending.keys.toList().also { pending.clear() } }
            synchronized(writeLock) { turn = null; queued = 0 }
            completeClosedControls()
            startup.cancel()
            reader.cancel()
            lines.close()
            if (timedOut.get() || startupFailure.get() != null) {
                stopNativeProcess(process)
            }
        }
        abandoned.forEach { id -> send(AgentEvent.RequestResolved(agent, id, null)) }
        val initError = startupFailure.get()
        val finishedOutcome = parser.finish(agent, effort,
            exitCode = if (process.isAlive) 0 else process.exitValue(),
            stderr = synchronized(stderr) { stderr.toString() },
        ).let { base ->
            when {
                interrupted -> base.copy(ok = false, interrupted = true, failure = "Interrupted")
                initError != null -> base.copy(ok = false, failure = initError)
                timedOut.get() -> base.copy(
                    ok = false,
                    interrupted = false,
                    failure = if (waitingAtTimeout.get()) {
                        "The turn passed its $timeoutMillis ms budget while waiting for a pending Claude Code decision; session was stopped"
                    } else {
                        "The turn passed its $timeoutMillis ms budget; Claude Code session was stopped"
                    },
                )
                else -> base
            }
        }
        send(AgentEvent.Finished(agent, finishedOutcome))
    }

    override suspend fun steer(text: String, expectedTurn: String?): CommandOutcome {
        if (text.isBlank()) return CommandOutcome.Failed("Steer input must not be blank")
        return synchronized(writeLock) {
            if (interrupted) return@synchronized CommandOutcome.Stale(expectedTurn, null)
            val active = turn ?: return@synchronized CommandOutcome.Stale(expectedTurn, null)
            if (expectedTurn != null && expectedTurn != active) return@synchronized CommandOutcome.Stale(expectedTurn, active)
            runCatching { writeUser(text); CommandOutcome.Accepted }
                .getOrElse { CommandOutcome.Failed(it.message ?: "Input could not be sent") }
        }
    }

    override suspend fun resolve(requestId: String, decision: AgentDecision): CommandOutcome = synchronized(pending) {
        val ask = pending[requestId] ?: return@synchronized CommandOutcome.Stale(requestId, null)
        if (ask.pending.turnId != turn) return@synchronized CommandOutcome.Stale(ask.pending.turnId, turn)
        runCatching {
            write(ask.response(decision))
            pending.remove(requestId)
            CommandOutcome.Accepted
        }.getOrElse { CommandOutcome.Failed(it.message ?: "Response could not be sent") }
    }

    override suspend fun interrupt(): CommandOutcome {
        if (turn == null) return CommandOutcome.Stale(null, null)
        val id = "$generation-${java.util.UUID.randomUUID()}-interrupt"
        val waiting = CompletableDeferred<JsonObject>()
        controls[id] = waiting
        return try {
            write(buildJsonObject {
                put("type", "control_request")
                put("request_id", id)
                putJsonObject("request") { put("subtype", "interrupt") }
            })
            withTimeoutOrNull(5000) {
                val response = waiting.await()
                if (response["subtype"]?.jsonPrimitive?.contentOrNull == "success") {
                    synchronized(writeLock) { interrupted = true; queued = 0 }
                    CommandOutcome.Accepted
                }
                else CommandOutcome.Failed(response.toString().take(200))
            } ?: CommandOutcome.Failed("No control_response within 5s")
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            CommandOutcome.Failed(failure.message ?: "Interrupt could not be sent")
        } finally { controls.remove(id) }
    }

    private fun write(message: JsonObject) = synchronized(writeLock) {
        check(process.isAlive) { "Claude session is closed" }
        stdin.write(message.toString()); stdin.write("\n"); stdin.flush()
    }

    private fun writeUser(text: String) = synchronized(writeLock) {
        queued++
        write(buildJsonObject {
        put("type", "user")
        putJsonObject("message") {
            put("role", "user")
            putJsonArray("content") { addJsonObject { put("type", "text"); put("text", text) } }
        }
    })
    }

    private fun completeClosedControls() {
        val closed = buildJsonObject {
            put("subtype", "error")
            put("error", "Claude session closed")
        }
        controls.values.forEach { it.complete(closed) }
        controls.clear()
    }

    override fun close() {
        completeClosedControls()
        stopNativeProcess(process)
        runCatching { stdin.close() }
        pending.clear()
    }
}
