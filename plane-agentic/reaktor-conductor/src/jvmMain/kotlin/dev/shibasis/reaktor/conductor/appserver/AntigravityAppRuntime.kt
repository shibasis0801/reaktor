package dev.shibasis.reaktor.conductor.appserver

import dev.shibasis.reaktor.conductor.*
import dev.shibasis.reaktor.conductor.cli.*
import dev.shibasis.reaktor.conductor.placement.DesktopAlternatives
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
import dev.shibasis.reaktor.conductor.worklog.*
import dev.shibasis.reaktor.conductor.telemetry.GeminiTelemetry
import dev.shibasis.reaktor.conductor.telemetry.rollupTelemetry
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.FileSystems
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchService
import java.util.UUID
import java.util.concurrent.TimeUnit

class AntigravityAppRuntime(
    private val app: AntigravityApp = AntigravityApp(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val candidates: List<String> = defaultAntigravityModels,
    private val headless: InteractiveAgentRuntime = AntigravitySessionRuntime(scope = scope, candidates = candidates),
) : InteractiveAgentRuntime, PlacedAgentRuntime {
    override val kind: RuntimeKind = RuntimeKind.Gemini

    override val interactive = Qualification(advertised = true, configured = true, implemented = true,
        qualifiedBy = "AntigravityAppLiveTest")

    override fun run(request: AgentRequest): Flow<AgentEvent> = channelFlow {
        val session = runCatchingCancellable { open(request) }.getOrElse { failure ->
            send(AgentEvent.Finished(request.agent.id, AgentOutcome(
                request.agent.id, "", false, failure = failure.message ?: "Could not start an Antigravity conversation")))
            return@channelFlow
        }
        try {
            session.events.collect { send(it) }
        } finally {
            withContext(NonCancellable) { session.close() }
        }
    }

    override suspend fun open(request: AgentRequest): AgentSession {
        val directory = File(request.workingDirectory)
        require(directory.isDirectory) { "Working directory does not exist: ${directory.absolutePath}" }
        antigravityGuard(request)
        val bytes = antigravityPrompt(request).toByteArray().size
        val demand = PlacementDemand.of(request).copy(promptBytes = bytes)
        val context = PlacementContext.of(request)
        val placement = place(request.agent.executionTarget, demand, context).placed()
        if (placement.surface == PlacementSurface.Managed) {
            val reason = managedFallbackReason(demand, context)
            return Headless(headless.open(request), request.agent.id, reason)
        }
        val resume = request.resume?.takeIf { it.runtime == RuntimeKind.Gemini }?.sessionId
        val hub = if (resume != null) app.hub() ?: error("Open the Antigravity app before continuing this conversation.") else app.connect()
        val project = withContext(Dispatchers.IO) { app.project(hub, directory) }
        val projectFailure = when {
            project == null -> "no Antigravity project holds ${directory.canonicalPath}"
            request.agent.tools.allowWrites && !project.writable ->
                "Antigravity project ${project.folder} is read-only"
            else -> null
        }
        if (projectFailure != null) {
            if (resume == null && request.agent.executionTarget == ExecutionTarget.Auto) {
                return Headless(headless.open(request), request.agent.id, projectFailure)
            }
            if (project == null) {
                error("No Antigravity project holds ${directory.canonicalPath}. Open that folder in Antigravity once, then start the run again.")
            }
            error("Antigravity project ${project.folder} is read-only; enable write access in Antigravity or use Managed execution.")
        }
        val boundProject = requireNotNull(project)
        if (resume != null && withContext(Dispatchers.IO) { app.run(hub, resume) } == null)
            error("This conversation is unavailable in the Antigravity app; CLI-root conversations cannot be continued there.")
        return AntigravityAppSession(app, hub, boundProject, request, directory, resume, antigravityModelOrder(request.agent.model, candidates))
    }

    override fun place(target: ExecutionTarget, demand: PlacementDemand): Placement =
        place(target, demand, PlacementContext.Empty)

    override fun place(target: ExecutionTarget, demand: PlacementDemand, context: PlacementContext): Placement {
        if (demand.structuredOutput) {
            return target.refused("Antigravity cannot enforce a structured output schema.")
        }
        val resume = demand.resume?.takeIf { it.runtime == RuntimeKind.Gemini }
        if (resume != null) return placeResume(target, demand, context, resume)
        val reason = desktopShortfall(demand, context)
        return when {
            target == ExecutionTarget.Managed -> target.on(PlacementSurface.Managed, CliName)
            reason == null -> target.on(PlacementSurface.Desktop, AppName)
            target == ExecutionTarget.Desktop ->
                target.refused("Antigravity desktop is unavailable because $reason.", ManagedAlternatives)
            else -> target.on(PlacementSurface.Managed, CliName)
        }
    }

    private fun placeResume(
        target: ExecutionTarget,
        demand: PlacementDemand,
        context: PlacementContext,
        resume: ProviderSession,
    ): Placement {
        if (context.managedContinuation || app.isCliConversation(resume.sessionId)) {
            return if (target == ExecutionTarget.Desktop) {
                target.refused(
                    "CLI-root Antigravity conversations continue in the Antigravity CLI",
                    ManagedAlternatives,
                )
            } else {
                target.on(PlacementSurface.Managed, CliName)
            }
        }
        val reason = desktopShortfall(demand, context)
        return when {
            target == ExecutionTarget.Managed ->
                target.refused("Antigravity conversations continue in the Antigravity app", DesktopAlternatives)
            reason != null -> target.refused("This conversation cannot continue in Antigravity because $reason.")
            else -> target.on(PlacementSurface.Desktop, AppName)
        }
    }

    private fun managedFallbackReason(demand: PlacementDemand, context: PlacementContext): String {
        val resume = demand.resume?.takeIf { it.runtime == RuntimeKind.Gemini }
        if (resume != null && (context.managedContinuation || app.isCliConversation(resume.sessionId))) {
            return "this conversation started in the Antigravity CLI"
        }
        return desktopShortfall(demand, context) ?: "the task asked for managed execution"
    }

    private fun desktopShortfall(demand: PlacementDemand, context: PlacementContext): String? {
        headlessReason(demand.promptBytes)?.let { return it }
        val directory = context.workingDirectory?.let(::File) ?: return null
        val hub = app.hub() ?: return null
        val projects = runCatching { app.projects(hub) }.getOrNull() ?: return null
        val project = AntigravityApp.choose(projects, directory.canonicalPath)
            ?: return "no Antigravity project holds ${directory.canonicalPath}"
        if (demand.tools.allowWrites && !project.writable) {
            return "Antigravity project ${project.folder} is read-only"
        }
        return null
    }

    private fun headlessReason(promptBytes: Int): String? = when {
        !app.installed -> "the Antigravity app is not installed"
        promptBytes > PromptLimit -> "its prompt is larger than the app's command line takes"
        else -> null
    }

    private companion object {
        val PromptLimit = if (System.getProperty("os.name").orEmpty().startsWith("Mac")) 800_000 else 120_000
        const val AppName = "Antigravity app"
        const val CliName = "Antigravity CLI"
    }
}

suspend fun antigravityContinuationUnavailable(directory: File, session: String, app: AntigravityApp = AntigravityApp()): String? = withContext(Dispatchers.IO) {
    when {
        !app.installed -> "The Antigravity app is not installed."
        else -> {
            val hub = app.hub() ?: return@withContext "Open the Antigravity app before continuing this conversation."
            when {
                app.project(hub, directory) == null -> "Open this folder in the Antigravity app before continuing this conversation."
                app.run(hub, session) == null -> "This conversation is unavailable in the Antigravity app; CLI-root conversations cannot be continued there."
                else -> null
            }
        }
    }
}

internal fun antigravityAppModel(model: String, effort: NativeEffort?): String =
    if (effort == null || model.substringAfterLast('-') in setOf("low", "medium", "high", "xhigh")) model else "$model-${effort.value}"

private class Headless(private val session: AgentSession, private val agent: AgentId, private val reason: String) : AgentSession by session {
    override val events: Flow<AgentEvent> = flow {
        emit(AgentEvent.Activity(agent, AgentActivityItem("antigravity-headless", ActivityKind.Control,
            "Runs headless because $reason", ActivityStatus.Recorded)))
        emitAll(session.events)
    }
}

private class AntigravityAppSession(
    private val app: AntigravityApp,
    private val hub: AntigravityApp.Hub,
    private val project: AntigravityApp.Project,
    private val request: AgentRequest,
    private val directory: File,
    private val resume: String?,
    private val models: List<String>,
) : AgentSession {
    private val agent = request.agent.id
    private val turnId = "${UUID.randomUUID()}-turn-1"
    @Volatile private var turn: String? = null
    @Volatile private var conversation: String? = resume
    @Volatile private var interrupted = false
    @Volatile private var closed = false

    override val activeTurn: String? get() = turn

    override val events: Flow<AgentEvent> = channelFlow {
        turn = turnId
        send(AgentEvent.TurnStarted(agent, turnId))
        if (!request.agent.tools.allowWrites) send(AgentEvent.Activity(agent, AgentActivityItem("antigravity-inspect-only", ActivityKind.Control,
            "Inspect only by its brief; the Antigravity app does not enforce it", ActivityStatus.Recorded)))
        try {
            val outcome = if (resume != null) continueIn(resume) { send(it) } else ladder { send(it) }
            turn = null
            send(AgentEvent.Finished(agent, outcome))
        } finally {
            turn = null
        }
    }

    private suspend fun ladder(emit: suspend (AgentEvent) -> Unit): AgentOutcome {
        var last: AgentOutcome? = null
        for ((index, model) in models.withIndex()) {
            if (interrupted || closed) break
            val next = models.getOrNull(index + 1)
            val variant = antigravityAppModel(model, request.agent.effort)
            val id = withContext(Dispatchers.IO) { app.start(hub, project, directory, variant, request.nativeTitle.take(80), antigravityPrompt(request.withModel(model))) }
            conversation = id
            emit(AgentEvent.Started(agent, ProviderSession(RuntimeKind.Gemini, id)))
            emit(AgentEvent.Activity(agent, AgentActivityItem("antigravity-conversation-$index", ActivityKind.Control,
                "Antigravity conversation in ${project.folder}", ActivityStatus.Recorded, output = id)))
            val wanted = antigravityModelNames[variant]
            val served = withContext(Dispatchers.IO) { runCatching { app.model(hub, id) }.getOrNull() }
            if (wanted != null && served != null && served != wanted) {
                withContext(Dispatchers.IO) { runCatching { app.cancel(hub, id) } }
                last = AgentOutcome(agent, "", false, failure = "Antigravity ran $served instead of $wanted",
                    session = ProviderSession(RuntimeKind.Gemini, id))
                if (next == null) break
                emit(AgentEvent.Activity(agent, AgentActivityItem("antigravity-model-$index", ActivityKind.Control,
                    "Antigravity serves $served instead of $wanted; trying $next", ActivityStatus.Recorded)))
                continue
            }
            val reader = AntigravityTranscriptEvents(agent)
            val outcome = follow(id, 0L, 0, reader, variant, emit)
            if (next != null && !reader.progressed && !interrupted && !closed && outcome.outOfCapacity()) {
                emit(antigravityCapacitySwitch(agent, index, variant, next, outcome))
                last = outcome
                continue
            }
            return outcome
        }
        return last ?: AgentOutcome(agent, "", false, failure = "Interrupted", interrupted = true)
    }

    private suspend fun continueIn(id: String, emit: suspend (AgentEvent) -> Unit): AgentOutcome {
        val from = app.transcript(id).takeIf(File::isFile)?.length() ?: 0L
        val follower = WorkLogs.followGemini(app.transcript(id), directory.canonicalPath, from)
        try {
            val reader = AntigravityTranscriptEvents(agent, withContext(Dispatchers.IO) { follower.read().log })
            val before = withContext(Dispatchers.IO) { app.run(hub, id)?.steps ?: 0 }
            withContext(Dispatchers.IO) { app.send(hub, project, directory, id, antigravityPrompt(request)) }
            emit(AgentEvent.Started(agent, ProviderSession(RuntimeKind.Gemini, id)))
            val model = request.agent.model?.let { antigravityAppModel(it, request.agent.effort) } ?: "the conversation's model"
            return follow(id, from, before, reader, model, emit, follower)
        } finally { follower.close() }
    }

    private suspend fun follow(id: String, from: Long, before: Int, reader: AntigravityTranscriptEvents, model: String,
                               emit: suspend (AgentEvent) -> Unit, follower: WorkLogs.GeminiFollower = WorkLogs.followGemini(app.transcript(id), directory.canonicalPath, from)): AgentOutcome {
        val file = app.transcript(id)
        val tail = TranscriptTail(file, from)
        val deadline = System.currentTimeMillis() + request.agent.budget.timeoutMillis
        var changed = true
        var seenRunning = false
        var lastRunning = false
        AntigravityConversationModels.remember(id, request.agent.model)
        suspend fun readTranscript() {
            val snapshot = withContext(Dispatchers.IO) { follower.read() }
            for (event in snapshot.events) emit(when (event) {
                is AgentEvent.Delta -> event.copy(agent = agent)
                is AgentEvent.Reasoning -> event.copy(agent = agent)
                is AgentEvent.Activity -> event.copy(agent = agent)
                else -> event
            })
            reader.accept(snapshot.log, snapshot.events)
        }
        try {
            while (true) {
                if (changed) readTranscript()
                val run = withContext(Dispatchers.IO) { runCatching { app.run(hub, id) }.getOrNull() }
                if (run != null) lastRunning = run.running
                if (run?.running == true) seenRunning = true
                if (run != null && !run.running && (seenRunning || run.steps > before + 1 ||
                        reader.answered || resume == null && run.ended == NoToolCall)) {
                    val flushDeadline = minOf(deadline, System.currentTimeMillis() + 2_000)
                    while (true) {
                        readTranscript()
                        val remainingFlush = flushDeadline - System.currentTimeMillis()
                        if (closed || interrupted || reader.failure != null || reader.answered ||
                            run.ended != null && run.ended != NoToolCall || remainingFlush <= 0) break
                        tail.await(minOf(250, remainingFlush))
                    }
                    return reader.outcome(run, id, project, model, request.agent.effort, interrupted || closed)
                }
                if (closed) return reader.outcome(run, id, project, model, request.agent.effort, true)
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) {
                    withContext(Dispatchers.IO) { runCatching { app.cancel(hub, id) } }
                    return reader.outcome(run, id, project, model, request.agent.effort, false,
                        limit = "The turn reached its ${request.agent.budget.timeoutMillis} ms budget; Antigravity was asked to stop it")
                }
                val wait = if (lastRunning && reader.progressed && reader.settled) minOf(1_000L, remaining) else remaining
                changed = tail.await(wait)
            }
        } finally { tail.close(); follower.close() }
    }

    override suspend fun steer(text: String, expectedTurn: String?): CommandOutcome {
        if (text.isBlank()) return CommandOutcome.Failed("Steer input must not be blank")
        if (interrupted || closed) return CommandOutcome.Stale(expectedTurn, null)
        val active = turn ?: return CommandOutcome.Stale(expectedTurn, null)
        if (expectedTurn != null && expectedTurn != active) return CommandOutcome.Stale(expectedTurn, active)
        if (text.toByteArray().size > AntigravitySteerPromptLimit) {
            return CommandOutcome.Failed("Steer input is larger than the Antigravity app's command line takes")
        }
        val id = conversation ?: return CommandOutcome.Failed("The Antigravity conversation has not started yet")
        return withContext(Dispatchers.IO) {
            runCatchingCancellable { app.send(hub, project, directory, id, text) }
                .fold({ CommandOutcome.Accepted }, { CommandOutcome.Failed(it.message ?: "Antigravity refused the message") })
        }
    }

    override suspend fun resolve(requestId: String, decision: AgentDecision): CommandOutcome =
        CommandOutcome.Unsupported("Antigravity approvals are handled in the Antigravity app")

    override suspend fun interrupt(): CommandOutcome {
        if (turn == null) return CommandOutcome.Stale(null, null)
        val id = conversation
        if (id == null) {
            interrupted = true
            return CommandOutcome.Accepted
        }
        return withContext(Dispatchers.IO) {
            runCatchingCancellable { app.cancel(hub, id) }.fold(
                onSuccess = {
                    interrupted = true
                    CommandOutcome.Accepted
                },
                onFailure = { CommandOutcome.Failed(it.message ?: "Antigravity refused to stop") },
            )
        }
    }

    override fun close() {
        closed = true
    }
}

private val AntigravitySteerPromptLimit = if (System.getProperty("os.name").orEmpty().startsWith("Mac")) 800_000 else 120_000

private const val NoToolCall = "EXECUTOR_TERMINATION_REASON_NO_TOOL_CALL"

internal class AntigravityTranscriptEvents(private val agent: AgentId, baseline: WorkLog = WorkLog.Empty) {
    private val parser = AntigravityLog(null)
    private var usage: WorkUsage? = null
    private val answerText = StringBuilder()
    private var answerValue: String? = ""
    val answer: String get() = answerValue ?: answerText.toString().also { answerValue = it }
    private var parsedTurn = baseline.turns.lastOrNull()?.id
    private var parsedSteps = baseline.turns.lastOrNull()?.steps?.size ?: 0
    var failure: String? = null
        private set
    var settled: Boolean = false
        private set
    val answered: Boolean get() = settled && answer.isNotBlank()
    var progressed: Boolean = false
        private set

    fun line(text: String): List<AgentEvent> {
        val row = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return emptyList()
        val events = parser.events(row).map { event -> when (event) {
            is AgentEvent.Delta -> event.copy(agent = agent)
            is AgentEvent.Reasoning -> event.copy(agent = agent)
            is AgentEvent.Activity -> event.copy(agent = agent)
            else -> event
        } }
        accept(parser.log(false), events)
        return events
    }

    fun accept(log: WorkLog, events: List<AgentEvent>) {
        val turn = log.turns.lastOrNull() ?: return
        if (events.any { it is AgentEvent.Delta || it is AgentEvent.Reasoning || it is AgentEvent.Activity && it.item.kind == ActivityKind.Tool }) progressed = true
        if (parsedTurn != turn.id || parsedSteps > turn.steps.size) {
            parsedTurn = turn.id
            parsedSteps = 0
            answerText.setLength(0)
            answerValue = ""
            failure = null
        }
        for (index in parsedSteps until turn.steps.size) when (val step = turn.steps[index]) {
            is WorkStep.Message -> {
                if (answerText.isNotEmpty()) answerText.append("\n\n")
                answerText.append(step.text)
                answerValue = null
            }
            is WorkStep.Note -> if (step.kind == NoteKind.Error) failure = step.text
            else -> Unit
        }
        parsedSteps = turn.steps.size
        settled = !turn.open
        usage = turn.usage
    }

    fun outcome(run: AntigravityApp.Run?, conversation: String, project: AntigravityApp.Project, model: String,
                effort: NativeEffort?, stopped: Boolean, limit: String? = null): AgentOutcome {
        val ended = run?.ended
        val interrupted = stopped || ended == "EXECUTOR_TERMINATION_REASON_USER_CANCELED"
        val ok = !interrupted && limit == null && failure == null && answer.isNotBlank() &&
            (ended == null || ended == NoToolCall)
        val reason = when {
            ok -> null
            limit != null -> limit
            interrupted -> "Interrupted"
            failure != null -> failure
            answer.isBlank() -> "Antigravity ended the turn without an answer (${ended ?: "no termination reason"})"
            else -> "Antigravity ended the turn with $ended"
        }
        val recordedUsage = usage?.let { AgentUsage(inputTokens = it.input, outputTokens = it.output,
            cachedInputTokens = it.cached, cacheWriteInputTokens = it.cacheWrite, reasoningOutputTokens = it.reasoning, scope = UsageScope.Turn) }
        return AgentOutcome(agent, answer, ok, failure = reason, session = ProviderSession(RuntimeKind.Gemini, conversation),
            usage = recordedUsage,
            effort = EffortRecord(requested = effort, resolved = effort), interrupted = interrupted,
            attributes = mapOf("executorHarness" to "Antigravity app", "entitlement" to "GoogleAgent", "model" to model,
                "conversation" to conversation, "project" to project.id))
    }

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
}

internal class TranscriptTail(private val file: File, private var offset: Long) : AutoCloseable {
    private var partial = ByteArray(0)
    private var watched: java.nio.file.Path? = null
    private var watcher: WatchService? = null
    @Volatile private var closed = false

    init { register() }

    private fun register() {
        if (closed) return
        val directory = generateSequence(file.parentFile) { it.parentFile }.firstOrNull(File::isDirectory)?.toPath() ?: return
        if (directory == watched) return
        watcher?.close()
        watcher = FileSystems.getDefault().newWatchService().also {
            directory.register(it, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_DELETE)
        }
        watched = directory
    }

    fun lines(): List<String> {
        register()
        if (!file.isFile) return emptyList()
        val length = file.length()
        if (length < offset) { offset = 0; partial = ByteArray(0) }
        if (length == offset) return emptyList()
        val fresh = RandomAccessFile(file, "r").use { handle ->
            handle.seek(offset)
            ByteArray((length - offset).toInt()).also(handle::readFully)
        }
        offset = length
        val bytes = partial + fresh
        val end = bytes.lastIndexOf('\n'.code.toByte())
        if (end < 0) {
            partial = bytes
            return emptyList()
        }
        partial = bytes.copyOfRange(end + 1, bytes.size)
        return bytes.copyOfRange(0, end).decodeToString().split('\n').filter(String::isNotBlank)
    }

    suspend fun await(millis: Long): Boolean {
        register()
        val active = watcher ?: return false
        val until = System.nanoTime() + millis * 1_000_000
        return try {
            runInterruptible(Dispatchers.IO) {
                while (!closed) {
                    val remaining = until - System.nanoTime()
                    if (remaining <= 0) return@runInterruptible false
                    val key = active.poll(remaining, TimeUnit.NANOSECONDS) ?: return@runInterruptible false
                    val relevant = key.pollEvents().any { event ->
                        event.kind() == StandardWatchEventKinds.OVERFLOW || (event.context() as? java.nio.file.Path)?.let { path ->
                            val changed = watched?.resolve(path)?.toAbsolutePath()?.normalize()
                            changed != null && file.toPath().toAbsolutePath().normalize().startsWith(changed)
                        } == true
                    }
                    if (!key.reset()) return@runInterruptible true
                    if (relevant) return@runInterruptible true
                }
                false
            }
        } catch (_: java.nio.file.ClosedWatchServiceException) { false }
    }

    override fun close() {
        closed = true
        watcher?.close()
    }
}
