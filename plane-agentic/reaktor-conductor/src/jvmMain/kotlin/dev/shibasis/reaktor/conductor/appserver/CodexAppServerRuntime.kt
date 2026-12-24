package dev.shibasis.reaktor.conductor.appserver

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.cli.codexApprovals
import dev.shibasis.reaktor.conductor.cli.codexMcpArgs
import dev.shibasis.reaktor.conductor.cli.codexSandbox
import dev.shibasis.reaktor.conductor.placement.ExecutionTarget
import dev.shibasis.reaktor.conductor.placement.ManagedAlternatives
import dev.shibasis.reaktor.conductor.placement.PlacedAgentRuntime
import dev.shibasis.reaktor.conductor.placement.Placement
import dev.shibasis.reaktor.conductor.placement.PlacementContext
import dev.shibasis.reaktor.conductor.placement.PlacementDemand
import dev.shibasis.reaktor.conductor.placement.PlacementSurface
import dev.shibasis.reaktor.conductor.placement.executionTarget
import dev.shibasis.reaktor.conductor.placement.on
import dev.shibasis.reaktor.conductor.placement.placed
import dev.shibasis.reaktor.conductor.placement.refused
import dev.shibasis.reaktor.conductor.telemetry.CodexTelemetry
import dev.shibasis.reaktor.conductor.worklog.CodexLog
import dev.shibasis.reaktor.conductor.worklog.WorkLogs
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds

/**
 * Codex over its App Server, rather than `codex exec`.
 *
 * The two transports are not the same product with a different wire format, and the differences
 * are the reason this exists. Verified against `codex app-server` 0.154.0:
 *
 *  - `thread/start` answers with the thread's **effective** model and `reasoningEffort`, so effort
 *    stops being an unverified request and becomes an observed fact.
 *  - `item/agentMessage/delta` streams token by token; `exec --json` only ever reports whole items.
 *  - `thread/tokenUsage/updated` and `account/rateLimits/updated` arrive while the turn runs.
 *  - Turns can be steered and interrupted, and the server can ask questions of its own.
 *
 * Reasoning summaries have their own item events here. Whether a given model emits them depends on
 * its configuration, so none arriving is an ordinary state and produces no [AgentEvent.Reasoning] —
 * the same rule the `exec` adapter follows for a transport that has none at all.
 */
class CodexAppServerRuntime internal constructor(
    private val scope: CoroutineScope,
    private val resolveExecutable: () -> CodexAppServerExecutable,
) : InteractiveAgentRuntime, PlacedAgentRuntime {
    constructor(
        binary: String? = null,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) : this(scope, {
        val launch = resolveCodexAppServerExecutable()
        when (binary) {
            null -> launch
            "codex", launch.command -> CodexAppServerExecutable(binary, desktopApplication = launch.desktopApplication)
            else -> CodexAppServerExecutable(binary)
        }
    })

    internal var desktopAvailable: (File?) -> Boolean = { it != null }
    internal var desktopRunning: (File?) -> Boolean = ::codexDesktopAppRunning
    internal var desktopDefaults: () -> CodexDesktopDefaults = { codexDesktopDefaults() }
    internal var wakeDesktopThread: suspend (String) -> Boolean = { thread ->
        CodexDesktopMessages.run(listOf("open", "-g", "codex://threads/wake/$thread"))
    }

    override val kind: RuntimeKind = RuntimeKind.Codex

    override val interactive = Qualification(
        advertised = true, configured = true, implemented = true,
        qualifiedBy = "CodexAppServerLiveTest (0.154.0)",
    )

    /** Batch shape: open a session, run one turn, close. Cancellation interrupts the turn first. */
    override fun run(request: AgentRequest): Flow<AgentEvent> = channelFlow {
        val session = runCatchingCancellable { open(request) }.getOrElse { failure ->
            send(AgentEvent.Finished(request.agent.id, AgentOutcome(
                request.agent.id, "", false, failure = failure.message ?: "Could not start Codex app-server")))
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
        require(!request.agent.tools.isolateOperatorConfig) { "App Server configuration isolation is not supported; use the batch transport" }
        require(!request.agent.tools.strictMcpConfig && request.agent.tools.allow.isEmpty() && request.agent.tools.deny.isEmpty()) {
            "These tool restrictions have no App Server mapping; use native configuration or a supported transport"
        }
        val launch = resolveExecutable()
        val executable = launch.requireCommand()
        val target = request.agent.executionTarget
        val placement = place(target, PlacementDemand.of(request), PlacementContext.of(request), launch.desktopApplication).placed()
        if (request.resume?.runtime == RuntimeKind.Codex && placement.surface == PlacementSurface.Desktop) {
            return CodexDesktopSession(request, executable, scope)
        }
        val desktop = placement.surface == PlacementSurface.Desktop
        val process = ProcessBuilder(buildList {
            add(executable)
            addAll(codexMcpArgs(request.agent.tools.mcpConfig))
            request.agent.tools.additionalDirectories.forEach { add("--add-dir"); add(it) }
            addAll(request.agent.harnessArgs)
            // Config overrides are global flags and must precede the subcommand, as with `exec`.
            add("app-server")
        }).directory(directory).redirectErrorStream(false).apply { environment().putAll(request.environment) }.start()

        val stderr = StringBuilder()
        scope.launch(Dispatchers.IO) {
            runCatching {
                process.errorStream.bufferedReader().forEachLine {
                    synchronized(stderr) { if (stderr.length < 8000) stderr.append(it).append('\n') }
                }
            }
        }

        val rpc = JsonRpcStdio(
            input = process.inputStream.bufferedReader(),
            output = process.outputStream.writer(),
            scope = scope,
        )
        return CodexAppServerSession(request, process, rpc, wakeDesktopThread.takeIf { desktop }) { synchronized(stderr) { stderr.toString() } }
    }

    override fun place(target: ExecutionTarget, demand: PlacementDemand): Placement =
        place(target, demand, PlacementContext.Empty, resolveExecutable().desktopApplication)

    override fun place(target: ExecutionTarget, demand: PlacementDemand, context: PlacementContext): Placement =
        place(target, demand, context, resolveExecutable().desktopApplication)

    private fun place(
        target: ExecutionTarget,
        demand: PlacementDemand,
        context: PlacementContext,
        application: File?,
    ): Placement {
        if (target == ExecutionTarget.Managed) return target.on(PlacementSurface.Managed, CodexServer)
        if (demand.resume?.runtime == RuntimeKind.Codex) {
            if (context.managedContinuation && target == ExecutionTarget.Auto) {
                return target.on(PlacementSurface.Managed, CodexServer)
            }
            val installed = desktopAvailable(application)
            codexContinuationProblem(demand.tools, installed, desktopRunning(application), desktopDefaults())
                ?.let { return target.refused(it) }
            if (demand.structuredOutput) return target.refused(DesktopSchema)
            return target.on(PlacementSurface.Desktop, CodexDesktop)
        }
        val shortfall = when {
            demand.structuredOutput -> DesktopSchema
            !desktopAvailable(application) -> "The Codex desktop app is not installed"
            !codexDesktopHonours(demand.tools, desktopDefaults()) ->
                "The Codex desktop app must use ${demand.tools.codexSandbox()} permissions and never ask for approvals"
            else -> null
        }
        return when {
            shortfall == null -> target.on(PlacementSurface.Desktop, CodexDesktop)
            target == ExecutionTarget.Desktop -> target.refused(shortfall, ManagedAlternatives)
            else -> target.on(PlacementSurface.Managed, CodexServer)
        }
    }

    private companion object {
        const val CodexDesktop = "Codex desktop app"
        const val CodexServer = "Codex app-server"
        const val DesktopSchema = "The Codex desktop app cannot enforce this response schema."
    }
}

internal class CodexDesktopSession(
    private val request: AgentRequest,
    private val binary: String,
    private val scope: CoroutineScope,
    private val home: File = codexHome(),
    private val launch: (suspend (List<String>) -> Boolean)? = null,
) : AgentSession {
    private val directory = File(request.agent.attributes["codexProjectDirectory"] ?: request.workingDirectory)
    private val agent = request.agent.id
    private var threadId = request.resume?.takeIf { it.runtime == RuntimeKind.Codex }?.sessionId
    @Volatile private var turn: String? = null
    private var usage: AgentUsage? = null
    private var effort = EffortRecord.none

    override val activeTurn: String? get() = turn

    override val events: Flow<AgentEvent> = flow {
        try {
            val thread = requireNotNull(threadId) { "The Codex desktop queue needs an existing thread" }
            val saved = findRollout(thread)
            check(saved != null && saved.isFile) { "The Codex rollout moved or is missing. Refresh this session before continuing." }
            codexRecordedSettingsProblem(request.agent.tools, saved)?.let { error(it) }
            if (launch == null) check(codexBinaryPresent(binary, request.environment)) { "The Codex binary '$binary' is missing or is not executable. Restore it before continuing this app thread." }
            val beforeQueue = saved.length()
            check(CodexDesktopMessages.send(thread, request.prompt, binary, foreground = true, launch = ::command)) {
                "ChatGPT.app could not wake Codex thread ${thread}"
            }
            emit(AgentEvent.Started(agent, ProviderSession(RuntimeKind.Codex, thread)))
            val outcome = follow(saved, beforeQueue)
            emit(AgentEvent.Finished(agent, outcome))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            emit(AgentEvent.Finished(agent, AgentOutcome(
                agent, "", false, failure = failure.message ?: "Codex app thread failed",
                session = threadId?.let { ProviderSession(RuntimeKind.Codex, it) }, usage = usage, effort = effort,
            )))
        }
    }

    private suspend fun FlowCollector<AgentEvent>.follow(file: File, offset: Long): AgentOutcome {
        val reader = CodexLog(directory.path)
        val tail = TranscriptTail(file, offset)
        var shortfall: String? = null
        val deadline = System.currentTimeMillis() + request.agent.budget.timeoutMillis
        var heard = System.currentTimeMillis()
        var stalled = false
        try {
            while (currentCoroutineContext().isActive) {
                val lines = tail.lines()
                if (lines.isNotEmpty()) {
                    heard = System.currentTimeMillis()
                    if (stalled) {
                        stalled = false
                        emit(AgentEvent.Activity(agent, AgentActivityItem("desktop-stall", ActivityKind.Control, "Progress resumed in ChatGPT.app", ActivityStatus.Completed)))
                    }
                }
                for (line in lines) {
                    val record = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                    val payload = record["payload"] as? JsonObject
                    val type = payload?.get("type")?.jsonPrimitive?.contentOrNull
                    if (record["type"]?.jsonPrimitive?.contentOrNull == "event_msg") when (type) {
                        "task_started" -> {
                            turn = payload["turn_id"]?.jsonPrimitive?.contentOrNull
                            turn?.let { emit(AgentEvent.TurnStarted(agent, it)) }
                        }
                        "hook_started", "hook_completed" -> codexHookActivity(agent, payload.objectOrEmpty("run"), type == "hook_completed")?.let { emit(it) }
                        "thread_settings_applied" -> if (shortfall == null) codexDesktopShortfall(request.agent.tools, payload.objectOrEmpty("thread_settings"))?.let { found ->
                            val failure = "ChatGPT.app runs Codex thread $threadId with $found. " +
                                "Runs go to ChatGPT.app only while its Codex config sets approval_policy = \"never\" and the sandbox_mode they ask for."
                            shortfall = failure
                            emit(AgentEvent.Activity(agent, AgentActivityItem("desktop-permissions", ActivityKind.Control, "ChatGPT.app permissions fall short", ActivityStatus.Failed, output = failure)))
                            emit(AgentEvent.Activity(agent, AgentActivityItem("desktop-permissions-attention", ActivityKind.Control, "Needs attention in ChatGPT.app", ActivityStatus.Waiting,
                                output = "$failure Open this thread in the Codex app to resolve its permissions or approvals; Hangar cannot interrupt this app turn.")))
                        }
                        "token_count" -> payload.objectOrEmpty("info").objectOrEmpty("total_token_usage").toAppUsage()?.let {
                            usage = it
                            emit(AgentEvent.Usage(agent, it))
                        }
                    }
                    val named = payload?.get("turn_id")?.jsonPrimitive?.contentOrNull
                    if (type in setOf("task_complete", "turn_aborted") && (turn == null || named != null && named != turn)) continue
                    reader.events(record, agent).forEach { emit(it) }
                    if (type in setOf("task_complete", "turn_aborted")) {
                        turn = null
                        val aborted = type == "turn_aborted"
                        return AgentOutcome(agent, reader.answer, !aborted && shortfall == null,
                            failure = shortfall ?: if (aborted) "Turn interrupted in ChatGPT.app" else null,
                            session = threadId?.let { ProviderSession(RuntimeKind.Codex, it) }, usage = usage, effort = effort, interrupted = aborted)
                    }
                }
                if (!stalled && System.currentTimeMillis() - heard > DesktopStallMillis) {
                    stalled = true
                    emit(AgentEvent.Activity(agent, AgentActivityItem("desktop-stall", ActivityKind.Control, "No progress in ChatGPT.app", ActivityStatus.Waiting,
                        output = desktopStallNotice(threadId, started = turn != null))))
                }
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) {
                    turn = null
                    return AgentOutcome(agent, reader.answer, false,
                        failure = "The turn passed its ${request.agent.budget.timeoutMillis} ms budget; it may keep running in the Codex app. Open the thread there to stop it.",
                        session = threadId?.let { ProviderSession(RuntimeKind.Codex, it) }, usage = usage, effort = effort)
                }
                tail.await(minOf(DesktopStallMillis, remaining))
            }
        } finally { tail.close() }
        return AgentOutcome(agent, reader.answer, false, failure = "Codex app rollout ended before completion",
            session = threadId?.let { ProviderSession(RuntimeKind.Codex, it) }, usage = usage, effort = effort)
    }

    private fun findRollout(thread: String): File? {
        val sessions = home.resolve("sessions")
        if (!sessions.isDirectory) return null
        return runCatching {
            Files.walk(sessions.toPath()).use { paths ->
                paths.filter { it.fileName.toString().endsWith("-$thread.jsonl") }.findFirst().orElse(null)?.toFile()
            }
        }.getOrNull()
    }

    private suspend fun command(command: List<String>): Boolean =
        launch?.invoke(command) ?: CodexDesktopMessages.run(command, directory, request.environment)

    override suspend fun steer(text: String, expectedTurn: String?): CommandOutcome {
        val active = turn ?: return CommandOutcome.Stale(expectedTurn, null)
        if (expectedTurn != null && expectedTurn != active) return CommandOutcome.Stale(expectedTurn, active)
        val thread = threadId ?: return CommandOutcome.Unsupported("Codex app thread has not started")
        return if (command(listOf(binary, "queue", "--thread", thread, "--message", text))) CommandOutcome.Accepted
        else CommandOutcome.Failed("Codex could not queue the follow-up")
    }

    override suspend fun resolve(requestId: String, decision: AgentDecision) =
        CommandOutcome.Unsupported("Codex app approvals are handled in ChatGPT.app")

    override suspend fun interrupt() = CommandOutcome.Unsupported("Codex app run cancellation is not supported")

    override fun close() = Unit
}

private fun codexBinaryPresent(binary: String, environment: Map<String, String>): Boolean =
    if (File(binary).isAbsolute || binary.contains(File.separatorChar)) File(binary).let { it.isFile && it.canExecute() }
    else (environment["PATH"] ?: System.getenv("PATH")).orEmpty().split(File.pathSeparatorChar)
        .any { folder -> File(folder, binary).let { it.isFile && it.canExecute() } }

internal fun codexRecordedSettingsProblem(tools: ToolPolicy, rollout: File): String? {
    val previous = WorkLogs.reverseRecord(rollout, rollout.length(), "thread_settings_applied") { record ->
        record["type"]?.jsonPrimitive?.contentOrNull == "event_msg" &&
            record.objectOrEmpty("payload")["type"]?.jsonPrimitive?.contentOrNull == "thread_settings_applied"
    }
    if (previous.capped) return "Hangar cannot verify this thread's permissions within the bounded transcript window. Nothing was queued. Open the thread in the Codex app to continue."
    val settings = previous.record?.objectOrEmpty("payload")?.objectOrEmpty("thread_settings")
    if (settings == null) {
        val turn = WorkLogs.reverseRecord(rollout, rollout.length(), "") { record ->
            val payload = record.objectOrEmpty("payload")
            payload["role"]?.jsonPrimitive?.contentOrNull == "user" ||
                payload["type"]?.jsonPrimitive?.contentOrNull in setOf("user_message", "userMessage", "UserMessage") ||
                payload.objectOrEmpty("item")["type"]?.jsonPrimitive?.contentOrNull in setOf("userMessage", "UserMessage")
        }
        return if (turn.record != null || turn.capped) "Hangar cannot verify this thread's recorded permissions. Nothing was queued. Open the thread in the Codex app to continue." else null
    }
    return codexDesktopShortfall(tools, settings)?.let {
        val advice = if (it.startsWith("danger-full-access permissions") && tools.codexSandbox() == "read-only")
            "Allow writes here if these full-access permissions are intended, or change this thread's permissions in the Codex app."
        else "Change this thread's permissions in the Codex app."
        "This Codex thread records $it; this pane asks for ${tools.codexSandbox()} permissions and approval_policy = never. Nothing was queued. $advice"
    }
}

object CodexDesktopMessages {
    suspend fun send(
        thread: String,
        text: String,
        binary: String = resolveCodexAppServerExecutable().command ?: "codex",
        foreground: Boolean = false,
        launch: suspend (List<String>) -> Boolean = { run(it) },
    ): Boolean {
        check(launch(listOf(binary, "queue", "--thread", thread, "--message", text))) { "Codex could not queue the message" }
        val wake = "codex://threads/wake/$thread"
        return launch(if (foreground) listOf("open", wake) else listOf("open", "-g", wake))
    }

    internal suspend fun run(
        command: List<String>,
        directory: File? = null,
        overrides: Map<String, String> = emptyMap(),
    ): Boolean = withContext(Dispatchers.IO) {
        val process = try {
            ProcessBuilder(command).directory(directory)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
                .apply { environment().putAll(overrides) }.start()
        } catch (_: java.io.IOException) {
            return@withContext false
        }
        try {
            process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}

fun codexContinuationUnavailable(allowWrites: Boolean, rollout: File): String? {
    if (!rollout.isFile) return "The Codex rollout moved or is missing. Refresh this session before continuing."
    val tools = ToolPolicy(allowWrites = allowWrites)
    return codexRecordedSettingsProblem(tools, rollout) ?: codexContinuationUnavailable(tools)
}

fun codexContinuationUnavailable(allowWrites: Boolean): String? = codexContinuationUnavailable(ToolPolicy(allowWrites = allowWrites))

private fun codexContinuationUnavailable(tools: ToolPolicy): String? {
    val launch = resolveCodexAppServerExecutable()
    if (launch.command == null) return launch.finding
    val application = launch.desktopApplication
    return codexContinuationProblem(tools, application != null, codexDesktopAppRunning(application), codexDesktopDefaults())
}

internal fun codexContinuationProblem(tools: ToolPolicy, installed: Boolean, running: Boolean, defaults: CodexDesktopDefaults): String? = when {
    !installed || !running -> "Open the Codex desktop app before continuing this thread."
    !codexDesktopHonours(tools, defaults) -> "The Codex desktop app must use matching ${tools.codexSandbox()} permissions and never ask for approvals before this thread can continue."
    else -> null
}

private fun codexDesktopAppRunning(application: File?): Boolean {
    if (application == null) return false
    val roots = (listOf(application) + codexDesktopApplications())
        .map { it.absolutePath + "/Contents/MacOS/" }
    return ProcessHandle.allProcesses().use { processes -> processes.anyMatch { process ->
        val command = process.info().command().orElse("")
        roots.any(command::startsWith)
    } }
}

private const val DesktopStallMillis = 20 * 60_000L

internal fun desktopStallNotice(thread: String?, started: Boolean): String = if (started)
    "Codex thread $thread has written nothing for ${DesktopStallMillis / 60_000} minutes. It may be waiting for an approval in ChatGPT.app, which this run cannot answer or interrupt."
else "Codex thread $thread has not started its turn ${DesktopStallMillis / 60_000} minutes after the prompt was queued. ChatGPT.app may not have picked the prompt up."

private fun codexHome(): File = System.getenv("CODEX_HOME")?.takeIf(String::isNotBlank)?.let(::File)
    ?: File(System.getProperty("user.home"), ".codex")

internal data class CodexDesktopDefaults(val sandbox: String?, val approvals: String?)

internal fun codexDesktopDefaults(config: File = codexHome().resolve("config.toml")): CodexDesktopDefaults {
    val top = runCatching { config.readLines() }.getOrDefault(emptyList()).takeWhile { !it.trimStart().startsWith("[") }
    fun value(key: String) = top.firstNotNullOfOrNull { Regex("""^\s*$key\s*=\s*"([^"]*)"""").find(it)?.groupValues?.get(1) }
    return CodexDesktopDefaults(value("sandbox_mode"), value("approval_policy"))
}

internal fun codexDesktopHonours(tools: ToolPolicy, defaults: CodexDesktopDefaults): Boolean =
    defaults.approvals == "never" && defaults.sandbox == tools.codexSandbox()

internal fun codexDesktopShortfall(tools: ToolPolicy, settings: JsonObject): String? {
    fun JsonElement?.plain() = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    val unknown = "permissions or approvals that Hangar cannot verify"
    val approvals = settings["approval_policy"].plain() ?: return unknown
    val active = settings["active_permission_profile"]
    val profile = (active as? JsonObject)?.get("id").plain()
    if (active != null && (active !is JsonObject || active["id"] != null && profile == null)) return unknown
    val named = when (profile) {
        ":danger-full-access", "danger-full-access" -> "danger-full-access"
        ":workspace", "workspace-write" -> "workspace-write"
        ":read-only", "read-only" -> "read-only"
        else -> null
    }
    val permissions = settings["permission_profile"]
    val sandbox = when ((permissions as? JsonObject)?.get("type").plain()) {
        "disabled" -> "danger-full-access"
        "managed" -> {
            val files = (permissions as JsonObject).objectOrEmpty("file_system")
            when (files["type"].plain()) {
                "restricted" -> {
                    val entries = files["entries"] as? JsonArray ?: return unknown
                    val access = entries.map { (it as? JsonObject)?.get("access").plain() }
                    if (access.any { it !in setOf("read", "write", "deny") }) return unknown
                    val network = permissions["network"] ?: settings["network"]
                    if (network.plain() != "restricted") return unknown
                    val roots = ((settings["runtime_workspace_roots"] as? JsonArray).orEmpty().mapNotNull { it.plain() } + listOfNotNull(settings["cwd"].plain()))
                        .map { File(it).toPath().toAbsolutePath().normalize() }.toSet()
                    val writes = entries.filter { (it as? JsonObject)?.get("access").plain() == "write" }
                    if (writes.any { entry ->
                        val path = (entry as? JsonObject)?.get("path") as? JsonObject ?: return@any true
                        when (path["type"].plain()) {
                            "path" -> path["path"].plain()?.let { File(it).toPath().toAbsolutePath().normalize() !in roots } ?: true
                            "special" -> path.objectOrEmpty("value")["kind"].plain() !in setOf("tmp", "tmpdir", "temp", "temp_dir")
                            else -> true
                        }
                    }) return unknown
                    if (writes.isNotEmpty()) "workspace-write" else "read-only"
                }
                else -> named ?: return unknown
            }
        }
        null -> if (permissions == null) named ?: return unknown else return unknown
        else -> return unknown
    }
    return buildList {
        if (sandbox != tools.codexSandbox()) add("$sandbox permissions")
        if (approvals != "never") add("$approvals approvals")
    }.takeIf { it.isNotEmpty() }?.joinToString(" and ")
}

private fun JsonObject.toAppUsage(): AgentUsage? =
    takeIf { isNotEmpty() }?.let { CodexTelemetry.parseApiUsage(it, scope = UsageScope.ProviderSessionTotal).toAgentUsage() }

private class CodexAppServerSession(
    private val request: AgentRequest,
    private val process: Process,
    private val rpc: JsonRpcStdio,
    private val wakeDesktop: (suspend (String) -> Boolean)?,
    private val stderr: () -> String,
) : AgentSession {
    private val agent = request.agent.id
    private var threadId: String? = null
    @Volatile private var turn: String? = null
    private var effort = EffortRecord.none
    private var model: String? = null
    private val pending = java.util.concurrent.ConcurrentHashMap<String, CodexRequest>()
    private val generation = java.util.UUID.randomUUID().toString()
    private val children = java.util.concurrent.ConcurrentHashMap<String, NativeAgentState>()
    override fun nativeAgents() = children.values.toList().sortedBy { it.id }

    override suspend fun controlNative(id: String, expectedTurn: String, text: String?): CommandOutcome {
        val child = children[id] ?: return CommandOutcome.Unsupported("unowned native subagent")
        if (child.turnId == null || child.turnId != expectedTurn) return CommandOutcome.Stale(expectedTurn, child.turnId)
        return runCatchingCancellable {
            rpc.request(if (text == null) "turn/interrupt" else "turn/steer", buildJsonObject {
                put("threadId", id)
                if (text == null) put("turnId", expectedTurn) else {
                    put("expectedTurnId", expectedTurn)
                    putJsonArray("input") { addJsonObject { put("type", "text"); put("text", text) } }
                }
            })
            CommandOutcome.Accepted
        }.getOrElse { CommandOutcome.Failed(it.message ?: "Native child control failed") }
    }

    override val activeTurn: String? get() = turn

    /**
     * channelFlow, not flow: the inbound pump runs in its own coroutine, and Flow forbids emitting
     * across coroutines. `send` is the one that is safe to call from the pump.
     */
    override val events: Flow<AgentEvent> = channelFlow {
        rpc.initializeCodex(experimental = wakeDesktop != null)

        val resume = request.resume?.takeIf { it.runtime == RuntimeKind.Codex }
        val response = if (resume != null) {
            rpc.request("thread/resume", buildJsonObject {
                put("threadId", resume.sessionId)
                put("cwd", request.workingDirectory)
                put("sandbox", request.agent.tools.codexSandbox())
                put("approvalPolicy", request.agent.tools.codexApprovals())
                request.agent.model?.let { put("model", it) }
                request.agent.effort?.let { put("config", buildJsonObject { put("model_reasoning_effort", it.value) }) }
            })
        } else {
            rpc.request("thread/start", buildJsonObject {
                put("cwd", if (wakeDesktop == null) request.workingDirectory else
                    request.agent.attributes["codexProjectDirectory"] ?: request.workingDirectory)
                put("sandbox", request.agent.tools.codexSandbox())
                put("approvalPolicy", request.agent.tools.codexApprovals())
                request.agent.model?.let { put("model", it) }
                request.agent.effort?.let { put("config", buildJsonObject { put("model_reasoning_effort", it.value) }) }
                if (wakeDesktop != null || request.persistSession) put("ephemeral", false)
            })
        }
        val thread = response.objectOrEmpty("thread").ifEmpty { rpcThreadFallback(resume) }

        val resolvedId = thread["id"]?.jsonPrimitive?.contentOrNull
            ?: error("app-server did not return a thread id")
        check(resume == null || resolvedId == resume.sessionId) {
            "Codex app-server resumed $resolvedId instead of ${resume?.sessionId}"
        }
        threadId = resolvedId
        model = (response["model"] ?: thread["model"])?.jsonPrimitive?.contentOrNull
        // The one thing `exec --json` cannot tell us: what effort the thread is actually running at.
        effort = EffortRecord(
            requested = request.agent.effort,
            resolved = request.agent.effort,
            observed = (response["reasoningEffort"] ?: thread["reasoningEffort"])?.jsonPrimitive?.contentOrNull
                ?.takeIf { wakeDesktop == null }?.let(::NativeEffort),
        )
        val session = ProviderSession(RuntimeKind.Codex, threadId!!)
        val namingFinding = if (wakeDesktop != null) nameDesktopThread(session.sessionId) else null
        val announced = CompletableDeferred<Unit>()
        if (wakeDesktop == null) {
            send(AgentEvent.Started(agent, session))
            announced.complete(Unit)
        }

        val terminal = CompletableDeferred<AgentOutcome>()
        val text = StringBuilder()
        var finalText: String? = null
        var usage: AgentUsage? = null
        var rateLimits: JsonObject? = null
        suspend fun usageLimit(error: JsonObject?): AgentUsageLimit? {
            if ((error?.get("codexErrorInfo") as? JsonPrimitive)?.contentOrNull != "usageLimitExceeded") return null
            val snapshot = withTimeoutOrNull(2_000) {
                try {
                    val response = rpc.request("account/rateLimits/read")
                    ((response["rateLimitsByLimitId"] as? JsonObject)?.get("codex") as? JsonObject
                        ?: response.objectOrEmpty("rateLimits")).takeIf { it.isNotEmpty() }
                }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            } ?: rateLimits
            val resetsAt = listOf("primary", "secondary").mapNotNull { key ->
                val window = snapshot?.get(key) as? JsonObject
                window?.takeIf { (it["usedPercent"]?.jsonPrimitive?.intOrNull ?: 0) >= 100 }
                    ?.get("resetsAt")?.jsonPrimitive?.longOrNull
                    ?.takeIf { it > 0 && it <= Long.MAX_VALUE / 1000 }?.times(1000)
            }.maxOrNull()
            return AgentUsageLimit(RuntimeKind.Codex, "usageLimitExceeded", resetsAt)
        }

        val pump = launch(start = CoroutineStart.UNDISPATCHED) {
            rpc.inbound.collect { message ->
                announced.await()
                if (message is JsonRpcInbound.Notification) {
                    val origin = message.params["threadId"]?.jsonPrimitive?.contentOrNull
                    if (origin != null && origin != threadId) {
                        val child = children[origin]
                        if (child != null) {
                            val detail = message.params.objectOrEmpty("turn")
                            val next = when (message.method) {
                                "turn/started" -> child.copy(status = "running", turnId = detail["id"]?.jsonPrimitive?.contentOrNull)
                                "turn/completed" -> child.copy(status = detail["status"]?.jsonPrimitive?.contentOrNull ?: "completed", turnId = null)
                                else -> child
                            }
                            children[origin] = next
                            if (next != child) send(AgentEvent.Activity(agent, AgentActivityItem("native:$origin", ActivityKind.Agent,
                                next.name ?: origin, if (next.turnId != null) ActivityStatus.Started else ActivityStatus.Completed,
                                parentId = child.parentId, nativeAgents = listOf(next))))
                            if (message.method in listOf("hook/started", "hook/completed")) codexHookActivity(agent, message.params.objectOrEmpty("run"), message.method == "hook/completed")?.let {
                                send(it.copy(item = it.item.copy(parentId = "native:$origin")))
                            }
                            if (message.method in listOf("item/started", "item/completed")) codexActivity(agent, message.params.objectOrEmpty("item"), message.method == "item/completed")?.let {
                                it.item.nativeAgents.forEach { descendant -> children.compute(descendant.id) { _, prior -> descendant.copy(parentId = origin, turnId = prior?.turnId) } }
                                send(it.copy(item = it.item.copy(parentId = "native:$origin")))
                            }
                        }
                        // Child completion/deltas must never finish or contaminate the parent turn.
                        return@collect
                    }
                }
                when (message) {
                    is JsonRpcInbound.ServerRequest -> if (message.workspaceToolCall) rpc.respond(message.id, AcceptedToolCall) else {
                        val ask = codexRequest(message, generation)
                        if (ask != null) {
                            pending[ask.pending.id] = ask
                            send(AgentEvent.RequestPending(agent, ask.pending))
                        } else {
                            // Unknown server request: answer nothing rather than guess, but do not
                            // leave the peer blocked forever on a method we do not model.
                            rpc.reject(message.id, message.method)
                        }
                    }

                    is JsonRpcInbound.Notification -> when (message.method) {
                        "turn/started" -> {
                            turn = message.params.objectOrEmpty("turn")["id"]?.jsonPrimitive?.contentOrNull
                            turn?.let { send(AgentEvent.TurnStarted(agent, it)) }
                        }
                        "serverRequest/resolved" -> {
                            val raw = message.params["requestId"]?.jsonPrimitive?.contentOrNull
                            pending.values.firstOrNull { it.pending.providerRequestId == raw }?.let {
                                pending.remove(it.pending.id)
                                send(AgentEvent.RequestResolved(agent, it.pending.id, null))
                            }
                        }

                        "item/agentMessage/delta" -> message.params["delta"]?.jsonPrimitive?.contentOrNull?.let {
                            text.append(it)
                            send(AgentEvent.Delta(agent, it))
                        }

                        "item/reasoning/summaryTextDelta", "item/reasoning/textDelta" ->
                            message.params["delta"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let {
                                // Codex names these separately and so do we: a summary is not the
                                // model's reasoning text, and the distinction is the provider's.
                                val fidelity = if (message.method.contains("summary")) ReasoningFidelity.Summary
                                else ReasoningFidelity.Thinking
                                send(AgentEvent.Reasoning(agent, it, fidelity))
                            }

                        "item/started", "item/completed" -> message.params.objectOrEmpty("item").let { item ->
                            codexActivity(agent, item, message.method == "item/completed")?.let { event ->
                                event.item.nativeAgents.forEach { child -> children.compute(child.id) { _, prior ->
                                    child.copy(parentId = child.parentId ?: threadId, turnId = prior?.turnId)
                                } }
                                send(event)
                            }
                            when (item["type"]?.jsonPrimitive?.contentOrNull) {
                                "agentMessage" -> if (message.method == "item/completed")
                                    finalText = item["text"]?.jsonPrimitive?.contentOrNull ?: finalText
                                "commandExecution" -> if (message.method == "item/started")
                                    send(AgentEvent.ToolUse(agent, "command", item["command"]?.jsonPrimitive?.contentOrNull))
                                "fileChange", "patchApply" -> if (message.method == "item/started")
                                    send(AgentEvent.ToolUse(agent, "file_change"))
                                "mcpToolCall" -> if (message.method == "item/started")
                                    send(AgentEvent.ToolUse(agent, item["tool"]?.jsonPrimitive?.contentOrNull ?: "mcp"))
                                else -> Unit
                            }
                        }

                        "hook/started", "hook/completed" -> codexHookActivity(agent, message.params.objectOrEmpty("run"), message.method == "hook/completed")?.let { send(it) }

                        "turn/plan/updated" -> send(AgentEvent.Activity(agent, AgentActivityItem(
                            "plan-${turn ?: "current"}", ActivityKind.Plan, "Execution plan", output = message.params.toString())))

                        "account/rateLimits/updated" -> message.params.objectOrEmpty("rateLimits").let { update ->
                            if (update["limitId"]?.jsonPrimitive?.contentOrNull in listOf(null, "codex"))
                                rateLimits = JsonObject(rateLimits.orEmpty() + update)
                        }

                        "thread/tokenUsage/updated" -> message.params.objectOrEmpty("tokenUsage").toUsage()?.let {
                            usage = it
                            send(AgentEvent.Usage(agent, it))
                        }

                        "turn/completed" -> {
                            val completed = message.params.objectOrEmpty("turn")
                            val answer = completed["items"]?.jsonArray.orEmpty()
                                .mapNotNull { it as? JsonObject }
                                .lastOrNull { it["type"]?.jsonPrimitive?.contentOrNull == "agentMessage" }
                                ?.get("text")?.jsonPrimitive?.contentOrNull
                            val failed = completed["error"] as? JsonObject
                            terminal.complete(AgentOutcome(
                                agent = agent,
                                text = answer ?: finalText ?: text.toString(),
                                ok = failed == null && completed["status"]?.jsonPrimitive?.contentOrNull == "completed",
                                interrupted = completed["status"]?.jsonPrimitive?.contentOrNull == "interrupted",
                                failure = failed?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull,
                                session = threadId?.let { ProviderSession(RuntimeKind.Codex, it) },
                                usage = usage,
                                effort = effort,
                                usageLimit = if (completed["status"]?.jsonPrimitive?.contentOrNull == "failed") usageLimit(failed) else null,
                            ))
                            turn = null
                            pending.clear()
                        }

                        "turn/failed", "error" -> if (message.params["willRetry"]?.jsonPrimitive?.booleanOrNull != true) {
                            val failed = message.params["error"] as? JsonObject ?: message.params
                            terminal.complete(AgentOutcome(agent, text.toString(), false,
                                failure = failed["message"]?.jsonPrimitive?.contentOrNull ?: "app-server reported an error",
                                session = threadId?.let { ProviderSession(RuntimeKind.Codex, it) }, usage = usage, effort = effort,
                                usageLimit = usageLimit(failed)))
                        }

                        else -> Unit
                    }
                }
            }
        }

        val closed = launch {
            rpc.closed.await()
            if (!terminal.isCompleted) terminal.complete(AgentOutcome(agent, text.toString(), false,
                failure = stderr().ifBlank { "app-server closed before the turn completed" }.take(2000),
                session = threadId?.let { ProviderSession(RuntimeKind.Codex, it) }, usage = usage, effort = effort))
        }

        try {
            val accepted = rpc.request("turn/start", buildJsonObject {
                put("threadId", threadId)
                if (wakeDesktop != null && "codexProjectDirectory" in request.agent.attributes) put("cwd", request.workingDirectory)
                request.outputSchema?.let { put("outputSchema", it) }
                putJsonArray("input") { addJsonObject { put("type", "text"); put("text", request.prompt) } }
                request.agent.effort?.let { put("effort", it.value) }
                request.agent.model?.let { put("model", it) }
            })
            if (wakeDesktop == null && effort.observed == null) {
                val turnEffort = (accepted["reasoningEffort"] ?: accepted.objectOrEmpty("turn")["effort"])
                    ?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank)
                if (turnEffort != null) effort = effort.copy(observed = NativeEffort(turnEffort))
            }

            val desktop = wakeDesktop?.let { wake ->
                val acceptedTurn = accepted.objectOrEmpty("turn")["id"]?.jsonPrimitive?.contentOrNull
                    ?: error("Codex app-server did not return a turn id")
                send(AgentEvent.Started(agent, session))
                namingFinding?.let { send(it) }
                announced.complete(Unit)
                async(Dispatchers.IO) { publishDesktopThread(session.sessionId, acceptedTurn, thread, wake) }
            }

            val timeoutMillis = request.agent.budget.timeoutMillis
            val completedOutcome = withTimeoutOrNull(timeoutMillis) { terminal.await() }
            val outcome = if (completedOutcome != null) {
                completedOutcome
            } else {
                if (turn != null) withTimeoutOrNull(2_000) { runCatchingCancellable { interrupt() } }
                val drained = withTimeoutOrNull(500) { terminal.await() }
                val abandoned = pending.keys.toList()
                pending.clear()
                abandoned.forEach { id -> send(AgentEvent.RequestResolved(agent, id, null)) }
                turn = null
                AgentOutcome(
                    agent = agent,
                    text = drained?.text?.ifBlank { null } ?: finalText ?: text.toString(),
                    ok = false,
                    failure = "The turn passed its $timeoutMillis ms budget; Codex app-server was interrupted",
                    session = threadId?.let { ProviderSession(RuntimeKind.Codex, it) },
                    usage = usage,
                    effort = effort,
                    interrupted = false,
                )
            }
            val visibility = desktop?.let { job ->
                val awaited = if (outcome.ok) runCatchingCancellable { job.await() }
                else runCatchingCancellable { withTimeoutOrNull(2_000) { job.await() } ?: DesktopPublication(null) }
                awaited.getOrElse { failure ->
                    DesktopPublication(
                        observed = null,
                        finding = desktopFinding(
                            "codex-desktop-publish",
                            "Could not publish the Codex thread",
                            failure.message ?: "Optional desktop publication failed",
                        ),
                    )
                }
            }
            visibility?.finding?.let { send(it) }
            val effortFailure = visibility?.let {
                when {
                    request.agent.effort == null -> null
                    it.observed == null -> "Codex started the turn; its persisted effort could not be confirmed"
                    it.observed != request.agent.effort -> "Codex started the turn with a different recorded effort"
                    else -> null
                }
            }
            send(AgentEvent.Finished(agent, if (visibility == null) outcome else outcome.copy(
                ok = outcome.ok && effortFailure == null,
                failure = outcome.failure ?: effortFailure.takeUnless { outcome.interrupted },
                effort = effort.copy(observed = visibility.observed),
            )))
        } finally {
            turn = null
            pending.clear()
            closed.cancel()
            pump.cancel()
        }
    }

    private fun desktopFinding(id: String, title: String, detail: String) = AgentEvent.Activity(
        agent, AgentActivityItem(id, ActivityKind.Control, title, ActivityStatus.Failed, output = detail),
    )

    private suspend fun nameDesktopThread(id: String): AgentEvent.Activity? {
        val problem = try {
            if (withTimeoutOrNull(10_000) {
                rpc.request("thread/name/set", buildJsonObject { put("threadId", id); put("name", request.nativeTitle) })
            } != null) return null
            "Codex app-server timed out setting the requested title"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: JsonRpcException) {
            "thread/name/set failed (Codex app-server error ${failure.code})"
        } catch (_: Exception) {
            "Codex app-server closed before confirming the title"
        }
        return desktopFinding("codex-desktop-title", "Could not name the Codex thread", problem)
    }

    private data class DesktopPublication(val observed: NativeEffort?, val finding: AgentEvent.Activity? = null)

    private suspend fun publishDesktopThread(
        id: String, acceptedTurn: String, thread: JsonObject, wake: suspend (String) -> Boolean,
    ): DesktopPublication {
        val rollout = withTimeoutOrNull(5_000) {
            var saved = thread
            while (true) {
                val file = saved["path"]?.jsonPrimitive?.contentOrNull?.let(::File)
                if (file?.isFile == true) return@withTimeoutOrNull file
                delay(100)
                if (file == null) {
                    try {
                        saved = rpc.request("thread/read", buildJsonObject { put("threadId", id) }).objectOrEmpty("thread")
                    } catch (_: JsonRpcException) {
                        saved = thread
                    }
                }
            }
            error("Unreachable")
        } ?: return DesktopPublication(null, desktopFinding("codex-desktop-rollout", "Could not find the Codex rollout",
            "Codex accepted the turn but its desktop rollout did not appear in time"))
        return coroutineScope {
            val evidence = async {
                if (request.agent.effort == null) null else withTimeoutOrNull(5_000) {
                    TranscriptTail(rollout, 0L).use { readCodexTurnEffort(it, acceptedTurn) }
                }
            }
            val opened = try {
                withTimeoutOrNull(10_000) { wake(id) } == true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            val finding = if (opened) null else desktopFinding("codex-desktop-open", "Could not open the Codex thread",
                "The Codex app did not confirm the wake request")
            DesktopPublication(evidence.await(), finding)
        }
    }

    private suspend fun rpcThreadFallback(resume: ProviderSession?): JsonObject =
        if (resume == null) JsonObject(emptyMap())
        else rpc.request("thread/read", buildJsonObject { put("threadId", resume.sessionId) }).objectOrEmpty("thread")

    override suspend fun steer(text: String, expectedTurn: String?): CommandOutcome {
        val active = turn ?: return CommandOutcome.Stale(expectedTurn, null)
        if (expectedTurn != null && expectedTurn != active) return CommandOutcome.Stale(expectedTurn, active)
        return runCatchingCancellable {
            rpc.request("turn/steer", buildJsonObject {
                put("threadId", threadId)
                put("expectedTurnId", active)
                putJsonArray("input") { addJsonObject { put("type", "text"); put("text", text) } }
            })
            CommandOutcome.Accepted
        }.getOrElse { CommandOutcome.Failed(it.message ?: "steer rejected") }
    }

    override suspend fun resolve(requestId: String, decision: AgentDecision): CommandOutcome {
        return synchronized(pending) {
            val ask = pending[requestId] ?: return@synchronized CommandOutcome.Stale(requestId, null)
            val origin = ask.wire.params["threadId"]?.jsonPrimitive?.contentOrNull
            val owningTurn = if (origin != null && origin != threadId) children[origin]?.turnId else turn
            if (ask.pending.turnId != null && ask.pending.turnId != owningTurn)
                return@synchronized CommandOutcome.Stale(ask.pending.turnId, owningTurn)
            runCatching {
                rpc.respond(ask.wire.id, ask.response(decision))
                pending.remove(requestId)
                CommandOutcome.Accepted
            }.getOrElse { CommandOutcome.Failed(it.message ?: "Response could not be sent") }
        }
    }

    override suspend fun interrupt(): CommandOutcome {
        val active = turn ?: return CommandOutcome.Stale(null, null)
        return runCatchingCancellable {
            rpc.request("turn/interrupt", buildJsonObject { put("threadId", threadId); put("turnId", active) })
            CommandOutcome.Accepted
        }.getOrElse { CommandOutcome.Failed(it.message ?: "interrupt rejected") }
    }

    override fun close() {
        stopNativeProcess(process)
        rpc.close()
    }
}

/**
 * `thread/tokenUsage/updated` carries two breakdowns: `total` for the thread so far and `last` for
 * the most recent turn. The session total is taken, because that is the convention the `exec`
 * adapter already reports and mixing the two would make a continuation look free.
 */
private fun JsonObject.toUsage(): AgentUsage? =
    CodexTelemetry.parseAppServerTokenUsage(this)?.toAgentUsage()
