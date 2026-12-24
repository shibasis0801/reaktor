package dev.shibasis.reaktor.conductor.appserver

import dev.shibasis.reaktor.conductor.NativeEffort
import dev.shibasis.reaktor.conductor.cli.CodexThreads
import dev.shibasis.reaktor.conductor.cli.HarnessSessions
import dev.shibasis.reaktor.conductor.cli.NativeAddress
import dev.shibasis.reaktor.conductor.cli.SessionApp
import dev.shibasis.reaktor.conductor.worklog.WorkLogs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class CodexEffortDelivery(
    val turnId: String? = null,
    val observed: NativeEffort? = null,
    val detail: String? = null,
) {
    val wakeFailed: Boolean get() = detail?.contains("could not be woken") == true
}

class CodexEffortMessages internal constructor(
    private val home: File,
    private val scope: CoroutineScope,
    private val launchServer: (File) -> Process,
    private val wake: suspend (String) -> Boolean,
    private val evidenceMillis: Long = 5_000,
    private val onEffortObserved: (suspend (thread: String, turnId: String, observed: NativeEffort) -> Unit)? = null,
) {
    constructor(
        home: File,
        scope: CoroutineScope,
        onEffortObserved: (suspend (thread: String, turnId: String, observed: NativeEffort) -> Unit)? = null,
    ) : this(
        home, scope,
        { folder ->
            ProcessBuilder(resolveCodexAppServerExecutable().requireCommand(), "app-server").directory(folder)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        },
        { thread -> CodexDesktopMessages.run(listOf("open", "-g", "codex://threads/wake/$thread")) },
        onEffortObserved = onEffortObserved,
    )

    private val threads = CodexThreads(home)

    suspend fun send(thread: String, text: String, effort: NativeEffort): CodexEffortDelivery = withContext(Dispatchers.IO) {
        NativeAddress(SessionApp.Codex, thread)
        val saved = threads.thread(thread)
        val rollout = saved?.file ?: HarnessSessions.nativeCodexFile(home, thread, System.currentTimeMillis())
        val fallback = if (saved?.folder == null) rollout?.let { HarnessSessions.nativeCodexFallback(it, emptySet(), System.currentTimeMillis()) } else null
        val folder = (saved?.folder ?: fallback?.takeIf { it.address == "codex:$thread" }?.folder)
            ?.let(::File)?.takeIf { it.isAbsolute && it.isDirectory }
        if (rollout == null || folder == null) {
            return@withContext CodexEffortDelivery(detail = "Codex thread or its saved working folder is unavailable")
        }
        val file = rollout.canonicalFile
        if (!active.add(file)) return@withContext CodexEffortDelivery(detail = Busy)
        val receipt = CompletableDeferred<CodexEffortDelivery>()
        val job = scope.launch(Dispatchers.IO) {
            try {
                deliver(thread, text, effort, file, folder, receipt)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: EffortRequestFailure) {
                receipt.complete(CodexEffortDelivery(detail = failure.message))
            } catch (_: Exception) {
                receipt.complete(CodexEffortDelivery(detail = "Codex app-server did not confirm the turn"))
            }
        }
        job.invokeOnCompletion {
            active.remove(file)
            receipt.complete(CodexEffortDelivery(detail = "Codex app-server closed before confirming delivery"))
        }
        receipt.await()
    }

    private suspend fun deliver(
        thread: String,
        text: String,
        effort: NativeEffort,
        file: File,
        folder: File,
        receipt: CompletableDeferred<CodexEffortDelivery>,
    ) = coroutineScope {
        if (busy(file)) {
            receipt.complete(CodexEffortDelivery(detail = Busy))
            return@coroutineScope
        }
        val process = launchServer(folder)
        val rpc = JsonRpcStdio(process.inputStream.bufferedReader(), process.outputStream.writer(), this)
        val turn = CompletableDeferred<String>()
        val terminal = launch {
            rpc.inbound.firstOrNull { inbound ->
                when (inbound) {
                    is JsonRpcInbound.ServerRequest -> {
                        rpc.reject(inbound.id, inbound.method)
                        false
                    }
                    is JsonRpcInbound.Notification -> inbound.method == "turn/completed" &&
                        inbound.params.string("threadId") == thread && inbound.params.objectOrEmpty("turn").string("id") == turn.await()
                }
            }
        }
        try {
            val savedModel = WorkLogs.reverseRecord(file, file.length(), "\"turn_context\"") {
                it.string("type") == "turn_context" && it.objectOrEmpty("payload").string("model")?.isNotBlank() == true
            }.record?.objectOrEmpty("payload")?.string("model")
            appServerStep("initialize") { rpc.initializeCodex(experimental = true) }
            val resumed = appServerStep("thread/resume") {
                try {
                    rpc.request("thread/resume", buildJsonObject {
                        put("threadId", thread)
                        savedModel?.let { put("model", it) }
                        put("excludeTurns", true)
                        putJsonObject("config") { put("model_reasoning_effort", effort.value) }
                    }, timeoutMillis = 180_000)
                } catch (rejected: JsonRpcException) {
                    if (rejected.code != -32600) throw rejected
                    rpc.request("thread/resume", buildJsonObject {
                        put("threadId", thread)
                        putJsonObject("config") { put("model_reasoning_effort", effort.value) }
                    }, timeoutMillis = 180_000)
                }
            }
            if (resumed.objectOrEmpty("thread").string("id") != thread) {
                throw EffortRequestFailure("thread/resume did not confirm the requested Codex thread")
            }
            if (busy(file)) {
                receipt.complete(CodexEffortDelivery(detail = Busy))
                return@coroutineScope
            }
            val model = savedModel ?: resumed.string("model")
            TranscriptTail(file, file.length()).use { tail ->
                val started = appServerStep("turn/start") {
                    rpc.request("turn/start", buildJsonObject {
                        put("threadId", thread)
                        model?.let { put("model", it) }
                        put("effort", effort.value)
                        putJsonArray("input") { addJsonObject { put("type", "text"); put("text", text) } }
                    })
                }
                val id = started.objectOrEmpty("turn").string("id")
                    ?: throw EffortRequestFailure("turn/start did not return a Codex turn id")
                turn.complete(id)
                val wakeApp = async {
                    try { wake(thread) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { false }
                }
                val observed = withTimeoutOrNull(evidenceMillis) { readCodexTurnEffort(tail, id) }
                val detail = when (observed) {
                    effort -> null
                    null -> "Codex started the turn; its persisted effort could not be confirmed"
                    else -> "Codex started the turn with a different recorded effort"
                }
                val wakeSucceeded = wakeApp.await()
                val notices = listOfNotNull(detail, "The Codex app could not be woken".takeUnless { wakeSucceeded })
                receipt.complete(CodexEffortDelivery(id, observed, notices.joinToString(". ").takeIf(String::isNotEmpty)))
                // If effort was not yet written within the synchronous window, keep watching this exact turn
                // with bounded backoff while the server stays alive until turn/completed — never resending.
                if (observed == null && onEffortObserved != null) {
                    val lateWatch = launch {
                        val late = withTimeoutOrNull(LateReconcileWindowMillis) {
                            readCodexTurnEffort(tail, id, pollMillis = 500L)
                        }
                        if (late != null) {
                            runCatching { onEffortObserved.invoke(thread, id, late) }
                        }
                    }
                    try {
                        terminal.join()
                        if (lateWatch.isActive) {
                            withTimeoutOrNull(1_000L) { lateWatch.join() }
                        }
                    } finally {
                        lateWatch.cancel()
                    }
                    return@coroutineScope
                }
            }
            terminal.join()
        } finally {
            terminal.cancel()
            try { stopNativeProcess(process) } finally { rpc.close() }
        }
    }

    private suspend fun <T> appServerStep(method: String, call: suspend () -> T): T = try {
        call()
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw EffortRequestFailure("$method timed out waiting for Codex app-server")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: JsonRpcException) {
        throw EffortRequestFailure("$method failed (Codex app-server error ${failure.code})")
    } catch (_: Exception) {
        throw EffortRequestFailure("Codex app-server closed during $method")
    }

    private fun busy(file: File): Boolean {
        val last = WorkLogs.reverseRecord(file, file.length(), "\"event_msg\"") {
            it.string("type") == "event_msg" && it.objectOrEmpty("payload").string("type") in TurnEvents
        }
        return last.capped || last.record?.objectOrEmpty("payload")?.string("type") in Running
    }

    private companion object {
        val active = ConcurrentHashMap.newKeySet<File>()
        val Running = setOf("task_started", "turn_started")
        val TurnEvents = Running + setOf("task_complete", "turn_completed", "turn_aborted")
        const val Busy = "The Codex thread is busy; retry with effort once it is idle"
        const val LateReconcileWindowMillis = 120_000L
    }
}

private class EffortRequestFailure(detail: String) : Exception(detail)

/** Read-only lookup of the persisted Codex turn_context effort for one exact [turnId] (never starts a turn). */
fun findCodexTurnEffort(
    home: File,
    thread: String,
    turnId: String,
    now: Long = System.currentTimeMillis(),
): NativeEffort? {
    val file = CodexThreads(home).thread(thread)?.file
        ?: HarnessSessions.nativeCodexFile(home, thread, now)
        ?: return null
    if (!file.isFile) return null
    val found = WorkLogs.reverseRecord(file, file.length(), "\"turn_context\"") { record ->
        record.string("type") == "turn_context" && record.objectOrEmpty("payload").string("turn_id") == turnId
    }.record ?: return null
    return extractTurnContextEffort(found.objectOrEmpty("payload"))
}

private fun extractTurnContextEffort(context: JsonObject): NativeEffort? {
    val recorded = context.string("effort")
    val mode = context.objectOrEmpty("collaboration_mode").objectOrEmpty("settings").string("reasoning_effort")
    if (recorded != null && mode != null && recorded != mode) return null
    val effort = (recorded ?: mode)?.takeIf { it.isNotBlank() && it.length <= 32 }
    return effort?.let(::NativeEffort)
}

internal suspend fun readCodexTurnEffort(tail: TranscriptTail, turn: String): NativeEffort? =
    readCodexTurnEffort(tail, turn, pollMillis = 100L)

internal suspend fun readCodexTurnEffort(tail: TranscriptTail, turn: String, pollMillis: Long): NativeEffort? {
    while (true) {
        for (line in tail.lines()) {
            if ("\"turn_context\"" !in line) continue
            val record = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: continue
            val context = record.objectOrEmpty("payload")
            if (record.string("type") != "turn_context" || context.string("turn_id") != turn) continue
            return extractTurnContextEffort(context)
        }
        delay(pollMillis)
    }
}


private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
