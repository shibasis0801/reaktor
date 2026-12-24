@file:OptIn(InternalWorkGraphApi::class)

package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.board.AgentBenchBinding
import dev.shibasis.reaktor.conductor.workspace.board.AgentRecovery
import dev.shibasis.reaktor.conductor.workspace.board.AgentWorktree
import dev.shibasis.reaktor.conductor.workspace.board.InternalWorkGraphApi
import dev.shibasis.reaktor.conductor.workspace.board.WorkspaceGraphOwner
import dev.shibasis.reaktor.conductor.workspace.taskgraph.BoardLedger
import dev.shibasis.reaktor.conductor.workspace.taskgraph.BoardTaskDocument
import dev.shibasis.reaktor.conductor.workspace.taskgraph.BoardText
import dev.shibasis.reaktor.conductor.workspace.taskgraph.SeatResolver
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskChoices
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskDecomposition
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphApplied
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphCaller
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphCommands
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphEditing
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphLedger
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphOutside
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphRules
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskWorkSummary
import dev.shibasis.reaktor.conductor.workspace.taskgraph.definition
import dev.shibasis.reaktor.conductor.workspace.taskgraph.finishRefusal
import dev.shibasis.reaktor.conductor.workspace.taskgraph.toTaskGraphShape
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.View
import dev.shibasis.reaktor.work.graph.WorkGraph
import dev.shibasis.reaktor.work.graph.WorkspaceGraph
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

class WorkspaceTasks(
    directory: Path,
    private val clock: () -> Long = System::currentTimeMillis,
    private val resolveSeat: SeatResolver,
    private val scopeModules: (List<String>) -> List<String> = { emptyList() },
    private val summarize: (BoardTask) -> TaskWorkSummary? = { null },
    workGraph: WorkspaceGraph? = null,
) : AutoCloseable {
    private val owner = when {
        workGraph != null -> null
        directory.fileName.toString() == "board" -> WorkspaceGraphOwner.openWorkspace(directory.toAbsolutePath().parent, clock)
        else -> WorkspaceGraphOwner.open(directory.resolve("workgraph"), directory.resolve("plans"), clock, board = directory)
    }
    private val work = workGraph ?: checkNotNull(owner).graph

    private class Projection(at: Snapshot) {
        val ledger = TaskGraphLedger.board(at).second
        val rows: Map<String, BoardTaskDocument> = TaskGraphLedger.tasks(at).map { it.third }.filterNot { it.archived }.associateBy { it.metadata.id }
        val tasks = rows.mapValues { it.value.project(at) }
        val graphs = TaskGraphLedger.graphs(at).map { it.third }.filterNot { it.archived }.associateBy { it.graph.id }
    }

    private var published = work.snapshot()
    private var projection = Projection(published)
    private fun current(): Projection {
        val at = work.snapshot()
        if (at !== published) {
            projection = Projection(at)
            published = at
        }
        return projection
    }

    private val ledger: BoardLedger get() = current().ledger
    private val tasks: Map<String, BoardTask> get() = current().tasks
    private val graphs: Map<String, TaskGraph> get() = current().graphs.mapValues { it.value.graph }
    private val _changes = MutableStateFlow(ledger.revision)
    val changes: StateFlow<Long> get() = _changes.asStateFlow()
    val revision: Long get() = _changes.value

    override fun close() {
        owner?.close()
    }

    @Synchronized fun tasks(): List<BoardTask> = tasks.values.sortedByDescending { it.number }

    @Synchronized fun get(id: String): BoardTask = tasks[id] ?: error("$id is not on the board")

    @Synchronized fun create(draft: BoardDraft, by: BoardActor): BoardTask {
        require(draft.stage != BoardStage.Done) { "A new task cannot start in Done" }
        val now = clock()
        val task = BoardTask(
            id = "T${ledger.next}",
            title = BoardText.title(draft.title),
            intent = BoardText.bounded(draft.intent, "intent", 20_000),
            acceptance = BoardText.lines(draft.acceptance, "acceptance", 30, 500),
            scope = BoardText.lines(draft.scope, "scope", 100, 500),
            stage = draft.stage,
            work = draft.work.refs(),
            links = draft.links.checked(),
            parent = draft.parent?.let { get(it).id },
            createdBy = by.checked(),
            createdAt = now,
            updatedAt = now,
            stageChangedAt = now,
            history = listOf(BoardEvent(now, by, "Created in ${draft.stage.column.label}")),
        )
        return save(task, ledger.next + 1)
    }

    @Synchronized fun update(id: String, patch: BoardPatch, by: BoardActor, expected: Long? = null): BoardTask {
        val task = current(id, expected)
        require(!(patch.unblock && patch.blocker != null)) { "Set a blocker or clear it, not both" }
        val now = clock()
        val blocker = when {
            patch.unblock -> null
            else -> patch.blocker?.checked(id) ?: task.blocker
        }
        val next = task.copy(
            title = patch.title?.let(BoardText::title) ?: task.title,
            intent = patch.intent?.let { BoardText.bounded(it, "intent", 20_000) } ?: task.intent,
            acceptance = patch.acceptance?.let { BoardText.lines(it, "acceptance", 30, 500) } ?: task.acceptance,
            scope = patch.scope?.let { BoardText.lines(it, "scope", 100, 500) } ?: task.scope,
            links = patch.links?.checked() ?: task.links,
            blocker = blocker,
            blockedAt = if (blocker == task.blocker) task.blockedAt else blocker?.let { now },
        )
        val edited = listOfNotNull(
            "title".takeIf { next.title != task.title },
            "intent".takeIf { next.intent != task.intent },
            "acceptance".takeIf { next.acceptance != task.acceptance },
            "scope".takeIf { next.scope != task.scope },
            "links".takeIf { next.links != task.links },
        )
        val changes = listOfNotNull(
            edited.takeIf { it.isNotEmpty() }?.let { "Edited ${it.joinToString(", ")}" },
            when {
                blocker == task.blocker -> null
                blocker == null -> "Unblocked"
                else -> "Blocked: ${next.blockedBy(tasks).orEmpty()}"
            },
        )
        return if (changes.isEmpty()) task else save(next.changed(now, by.checked(), changes.joinToString("; ")))
    }

    @Synchronized fun move(id: String, stage: BoardStage, by: BoardActor, expected: Long? = null): BoardTask {
        val task = current(id, expected)
        if (by.checked().kind != BoardActorKind.Person) {
            require(stage != BoardStage.Done) { "Only a person moves a task to Done. Move ${task.id} to Review and a person lands it." }
            require(task.stage != BoardStage.Done) { "${task.id} is done; only a person reopens it." }
        }
        val now = clock()
        val change = if (stage == task.stage) "Kept in ${stage.column.label}" else "Moved to ${stage.column.label}"
        return save(task.copy(stage = stage, stageChangedAt = now).changed(now, by, change))
    }

    @Synchronized fun link(id: String, ref: String, linked: Boolean, by: BoardActor, attempt: Int? = null): BoardTask {
        val task = get(id)
        val work = if (linked) (task.work + listOf(ref).refs()).distinct() else task.work - ref
        require(work.size <= 50) { "A task links at most 50 runs and sessions" }
        if (attempt != null) {
            val plan = requireNotNull(task.graph) { "$id is not in a task graph" }
            require(linked && plan.state == TaskState.Running && attempt == plan.attempt) { "$id current attempt ${plan.attempt}, linking attempt $attempt" }
            return advance(plan.id, id) { value, current ->
                value.copy(work = work, graph = current.copy(run = ref, workAttempts = current.workAttempts + (ref to attempt)))
                    .changed(clock(), by.checked(), "Linked $ref to attempt $attempt")
            }
        }
        if (work == task.work) return task
        return save(task.copy(work = work).changed(clock(), by.checked(), if (linked) "Linked $ref" else "Unlinked $ref"))
    }

    @Synchronized fun graphs(): List<TaskGraph> = graphs.values.sortedByDescending { it.number }

    @Synchronized fun graph(id: String): TaskGraph = graphs[id] ?: error("$id is not a task graph on this board")

    @Synchronized fun members(id: String): List<BoardTask> = tasks.values.filter { it.graph?.id == id }.sortedBy { it.number }

    @Synchronized fun archive(by: BoardActor): List<String> {
        val retired = graphs.values.filter { it.status != TaskGraphStatus.Running }.sortedBy { it.number }
        if (retired.isEmpty()) return emptyList()
        val ids = retired.mapTo(linkedSetOf()) { it.id }
        persist { TaskGraphCommands(it, clock()).write(null, emptyList(), emptyList(), ledger.copy(revision = ledger.revision + 1), archived = ids) }
        return retired.map { it.id }
    }

    @Synchronized fun ready(id: String): List<BoardTask> {
        val members = members(id).associateBy { it.id }
        val dependents = TaskGraphRules.dependents(members)
        return members.values.filter { readiness(it, members) == TaskGraphRules.Readiness.Ready }.sortedWith(
            compareByDescending<BoardTask> { TaskGraphRules.reach(it.id, dependents) }
                .thenBy { it.graph?.readySince ?: it.createdAt }.thenBy { it.number })
    }

    @Synchronized fun readiness(task: BoardTask, members: Map<String, BoardTask>): TaskGraphRules.Readiness {
        val projection = current()
        val refs = members.keys.mapNotNull { id -> projection.rows[id]?.obligation?.let { id to it } }.toMap()
        return TaskGraphLedger.readiness(task, members, refs, View(published, clock()), stored = true)
    }

    @InternalWorkGraphApi @Synchronized fun budgetRefusal(task: BoardTask, resolved: ResolvedTaskSeat?): String? {
        val requested = (resolved?.seat ?: task.graph?.seat)?.budget?.maxTokens ?: return null
        val projection = current()
        val entry = projection.rows[task.id]?.obligation ?: return null
        val graph = projection.graphs.getValue(requireNotNull(task.graph).id)
        return TaskGraphLedger.tokenRefusal(published, graph, entry.commitment, requested, clock())
    }

    @InternalWorkGraphApi @Synchronized fun shape(id: String) = work.snapshot().toTaskGraphShape(id)

    @Synchronized fun view(id: String): TaskGraphView {
        val members = members(id).associateBy { it.id }
        val records = coordination(id)
        val summaries = members.values.mapNotNull { task -> summarize(task)?.let { task.id to it } }.toMap()
        val handoffs = records.handoffs.associateBy { it.task }.mapValues { (task, handoff) ->
            summaries[task]?.takeIf { handoff.recordedSummary && it.attempt == handoff.attempt && it.candidate == handoff.candidate }?.let { summary ->
                handoff.copy(done = summary.text(), checkReceipts = summary.checks.map { it.id }.take(50),
                    openIssues = (members[task]?.graph?.outcome?.unverified.orEmpty().map { "Unverified: $it" } +
                        members[task]?.graph?.outcome?.questions.orEmpty() + summary.findings.map { it.title }).take(30).map { it.take(1000) })
            } ?: handoff
        }
        return TaskGraphView(graph(id), members.values.toList(),
            if (graph(id).status == TaskGraphStatus.Running) ready(id).map { it.id } else emptyList(),
            members.values.mapNotNull { task ->
                (readiness(task, members) as? TaskGraphRules.Readiness.Blocked)?.let { task.id to it.reasons }
            }.toMap(), records.messages, handoffs, records.decisions, warnings(members), summaries,
            members.values.filter { !it.graph?.choices.isNullOrEmpty() }.associate { it.id to TaskChoices.rank(it, members, summaries) }, records.messageEvents)
    }

    @Synchronized fun coordination(id: String): TaskCoordination =
        current().graphs[id]?.coordination ?: error("$id is not a task graph on this board")

    @Synchronized fun appendMessage(draft: AgentMessage, by: BoardActor, ownedSessions: Set<String> = emptySet()): AgentMessage {
        val records = coordination(draft.graph)
        coordinationTask(draft.graph, draft.task, draft.attempt)
        require((draft.recipient.task == null) != (draft.recipient.session == null)) { "Name one recipient: a task or an owned session" }
        draft.recipient.task?.let { coordinationTask(draft.graph, it, null) }
        draft.recipient.session?.let { require(BoardRefs.pattern.matches(it) && it in ownedSessions) { "$it is not an owned session" } }
        require(draft.body.isNotBlank() && draft.body.encodeToByteArray().size <= TaskCoordination.MessageBytes) { "A message body is 1 to ${TaskCoordination.MessageBytes} UTF-8 bytes" }
        val id = "${draft.graph}-M${records.next}"
        val reply = draft.replyTo?.let { reply -> records.messages.firstOrNull { it.id == reply } ?: error("Unknown retained message $reply") }
        val thread = draft.thread ?: reply?.thread ?: id
        require(thread == id || records.messages.any { it.thread == thread }) { "Unknown retained thread $thread" }
        require(reply == null || reply.thread == thread) { "A reply stays in its message's thread" }
        val value = draft.copy(id = id, thread = thread, author = by.checked(), at = clock(),
            artifacts = coordinationRefs(draft.artifacts, "artifacts", 100))
        recordSize(ConductorJson.encodeToString(AgentMessage.serializer(), value))
        val retained = (records.messages + value).takeLast(TaskCoordination.Retained)
        val ids = retained.map { it.id }.toSet()
        saveCoordination(draft.graph, records.copy(next = records.next + 1, messages = retained,
            messageEvents = records.messageEvents.filter { it.message in ids }), by, "Message $id · ${draft.kind.name}")
        return value
    }

    @InternalWorkGraphApi @Synchronized fun sendMessage(draft: AgentMessage, caller: TaskGraphCaller, ownedSessions: Set<String> = emptySet()): AgentMessage {
        val by = caller.by.checked()
        require(by.kind == BoardActorKind.Person || by.kind == BoardActorKind.Agent) { "A message needs a person or agent author" }
        val request = requireNotNull(draft.requestId) { "A message needs a client id" }
        require(request.matches(Regex("[A-Za-z0-9._:-]{1,200}"))) { "A client id is 1 to 200 letters, digits, dots, underscores, colons or hyphens" }
        val revision = requireNotNull(draft.requestRevision) { "expectedRevision is required" }
        require(revision >= 0) { "expectedRevision must be nonnegative" }
        val records = coordination(draft.graph)
        val normalized = draft.copy(artifacts = coordinationRefs(draft.artifacts, "artifacts", 100))
        records.messages.firstOrNull { it.author == by && it.requestId == request }?.let { previous ->
            require(previous == normalized.copy(id = previous.id, thread = normalized.thread ?: previous.thread,
                author = previous.author, at = previous.at)) { "This client id already names a different message" }
            return previous
        }
        require(graph(draft.graph).revision == revision) { "Graph revision changed; read it again before sending" }
        require(by.kind == BoardActorKind.Person || caller.lead || caller.own.isNotEmpty()) { "Only the graph lead or a current task owner sends messages" }
        require(by.kind == BoardActorKind.Person || caller.lead || draft.task != null) { "A task owner names its current task and attempt" }
        draft.task?.let { task ->
            val plan = requireNotNull(get(task).graph)
            require(plan.id == draft.graph && draft.attempt == plan.attempt) { "A message names the exact current task attempt" }
            require(by.kind == BoardActorKind.Person || task in caller.own) { "You do not own $task" }
        }
        draft.replyTo?.let { message(draft.graph, it, caller) }
        draft.thread?.let { thread ->
            require(records.messages.any { it.thread == thread && visibleMessage(it, caller) }) { "This thread is not available to the caller" }
        }
        return appendMessage(normalized, by, ownedSessions)
    }

    @InternalWorkGraphApi @Synchronized fun messageRecords(id: String, caller: TaskGraphCaller): TaskCoordination {
        val records = coordination(id)
        val messages = records.messages.filter { visibleMessage(it, caller) }
        val ids = messages.map { it.id }.toSet()
        return records.copy(messages = messages, handoffs = emptyList(), decisions = emptyList(),
            messageEvents = records.messageEvents.filter { it.message in ids })
    }

    @InternalWorkGraphApi @Synchronized fun message(graph: String, id: String, caller: TaskGraphCaller): AgentMessage =
        coordination(graph).messages.firstOrNull { it.id == id && visibleMessage(it, caller) }
            ?: error("No retained message is available to this caller")

    @InternalWorkGraphApi @Synchronized fun acknowledgeMessage(graph: String, id: String, caller: TaskGraphCaller): AgentMessageEvent {
        val value = message(graph, id, caller)
        require(caller.by.kind == BoardActorKind.Person || receivesMessage(value, caller)) { "Only the recipient acknowledges a message" }
        val records = coordination(graph)
        records.messageEvents.firstOrNull { it.message == id && it.state == AgentMessageState.Acknowledged }?.let { return it }
        val by = caller.by.checked()
        val event = AgentMessageEvent("$graph-E${records.next}", id, AgentMessageState.Acknowledged, by, clock())
        saveCoordination(graph, records.copy(next = records.next + 1, messageEvents = records.messageEvents + event), by, "Acknowledged $id")
        return event
    }

    @InternalWorkGraphApi @Synchronized fun recordMessageDelivery(target: AgentMessageTarget, state: AgentMessageState, run: String, turn: String? = null): AgentMessageEvent {
        require(state in setOf(AgentMessageState.Queued, AgentMessageState.Delivered))
        val records = coordination(target.graph)
        require(records.messages.any { it.id == target.message }) { "Message is no longer retained" }
        records.messageEvents.firstOrNull { it.message == target.message && it.state == state }?.let { previous ->
            require(previous.runId == run) { "Message already belongs to another delivery" }
            return previous
        }
        if (state == AgentMessageState.Delivered) require(records.messageEvents.any {
            it.message == target.message && it.state == AgentMessageState.Queued && it.runId == run
        }) { "Delivery requires its recorded queue admission" }
        val by = BoardActor(BoardActorKind.Agent, "workspace")
        val event = AgentMessageEvent("${target.graph}-E${records.next}", target.message, state, by, clock(), run, turn)
        saveCoordination(target.graph, records.copy(next = records.next + 1, messageEvents = records.messageEvents + event),
            by, "${state.name} ${target.message}")
        return event
    }

    private fun receivesMessage(value: AgentMessage, caller: TaskGraphCaller) =
        value.recipient.task?.let { it in caller.own } == true || value.recipient.session?.let { it in caller.refs } == true

    private fun visibleMessage(value: AgentMessage, caller: TaskGraphCaller) =
        caller.by.kind == BoardActorKind.Person || caller.lead || value.author == caller.by || receivesMessage(value, caller)

    @Synchronized fun appendHandoff(draft: TaskHandoff, by: BoardActor): TaskHandoff {
        val records = coordination(draft.graph)
        coordinationTask(draft.graph, draft.task, draft.attempt)
        require(draft.attempt > 0) { "A handoff names a started attempt" }
        val value = draft.copy(id = "${draft.graph}-H${records.next}", author = by.checked(), at = clock(),
            goal = BoardText.bounded(draft.goal, "goal", 4_000),
            done = BoardText.bounded(draft.done, "done", 8_000),
            candidate = draft.candidate?.let { BoardText.bounded(it, "candidate", 500).also { value -> require(value.isNotEmpty()) } },
            decisions = coordinationRefs(draft.decisions, "decisions", 50),
            openIssues = coordinationRefs(draft.openIssues, "open issues", 30, 1_000),
            changedPaths = coordinationRefs(draft.changedPaths, "changed paths", 100),
            checkReceipts = coordinationRefs(draft.checkReceipts, "check receipts", 50),
            reviewReceipts = coordinationRefs(draft.reviewReceipts, "review receipts", 50),
            nextAction = BoardText.bounded(draft.nextAction, "next action", 2_000),
            sessionLogs = coordinationRefs(draft.sessionLogs, "session logs", 50).also { logs ->
                require(logs.all(BoardRefs.pattern::matches)) { "Session logs name session refs" }
            })
        require(value.goal.isNotEmpty() && value.done.isNotEmpty()) { "A handoff names its goal and what was done" }
        require(value.decisions.all { id -> records.decisions.any { it.id == id } }) { "A handoff names retained decisions from its graph" }
        recordSize(ConductorJson.encodeToString(TaskHandoff.serializer(), value))
        saveCoordination(draft.graph, records.copy(next = records.next + 1,
            handoffs = (records.handoffs + value).takeLast(TaskCoordination.Retained)), by, "Handoff ${value.id} · ${value.task} attempt ${value.attempt}")
        return value
    }

    @Synchronized fun appendDecision(draft: TaskDecision, by: BoardActor): TaskDecision {
        val records = coordination(draft.graph)
        by.checked()
        require(!draft.personAccepted || by.kind == BoardActorKind.Person) { "Only a person accepts a decision" }
        draft.supersedes?.let { id -> require(records.decisions.any { it.id == id }) { "Unknown retained decision $id" } }
        val value = draft.copy(id = "${draft.graph}-D${records.next}", author = by, at = clock(),
            statement = BoardText.bounded(draft.statement, "statement", 2_000),
            rationale = BoardText.bounded(draft.rationale, "rationale", 8_000),
            subjects = coordinationRefs(draft.subjects, "subjects", 50))
        require(value.statement.isNotEmpty() && value.rationale.isNotEmpty() && value.subjects.isNotEmpty()) { "A decision names its statement, rationale and subjects" }
        recordSize(ConductorJson.encodeToString(TaskDecision.serializer(), value))
        saveCoordination(draft.graph, records.copy(next = records.next + 1,
            decisions = (records.decisions + value).takeLast(TaskCoordination.Retained)), by, "Decision ${value.id}")
        return value
    }

    private fun coordinationTask(graph: String, task: String?, attempt: Int?) {
        require(task != null || attempt == null) { "An attempt names its task" }
        task?.let {
            val plan = requireNotNull(get(it).graph?.takeIf { it.id == graph }) { "$it is not in $graph" }
            require(attempt == null || attempt in 0..plan.attempt) { "$it has attempts 0 to ${plan.attempt}, not $attempt" }
        }
    }

    private fun coordinationRefs(values: List<String>, name: String, count: Int, length: Int = 500): List<String> {
        require(values.size <= count) { "$name has at most $count items" }
        return BoardText.lines(values, name, count, length)
    }

    private fun recordSize(json: String) {
        require(json.encodeToByteArray().size <= TaskCoordination.RecordBytes) { "A coordination record is at most ${TaskCoordination.RecordBytes} UTF-8 bytes" }
    }

    private fun saveCoordination(id: String, value: TaskCoordination, by: BoardActor, change: String) {
        settleGraph(graph(id), by, clock(), change, value)
    }

    @Synchronized fun summaries(): List<TaskGraphSummary> = graphs().map { graph ->
        val members = members(graph.id).filter { it.graph?.kind != TaskKind.Note }
        fun count(vararg states: TaskState) = members.count { it.graph?.state in states }
        TaskGraphSummary(graph.id, graph.title, graph.status, graph.revision, members.size,
            count(TaskState.Succeeded, TaskState.Skipped, TaskState.Cancelled), count(TaskState.Running), count(TaskState.Waiting, TaskState.Limited), count(TaskState.Failed),
            members.mapNotNull { task -> task.graph?.let { it.resolvedSeat?.seat?.agent ?: it.seat?.let { seat -> runCatching { resolveSeat(seat).seat.agent }.getOrNull() } } }.distinct(), graph.tokensUsed, graph.envelope.tokens, graph.lead, graph.changedSinceApproval, graph.updatedAt,
            graph.reason, graph.createdBy.name)
    }

    fun propose(draft: TaskGraphDraft, by: BoardActor): TaskGraphView = propose(draft, by, null, emptyMap())

    @InternalWorkGraphApi @Synchronized fun propose(draft: TaskGraphDraft, by: BoardActor, benchmark: AgentBenchBinding?, baseCommits: Map<String, String>): TaskGraphView {
        require(draft.tasks.size in 1..TaskGraphRules.MaxTasks) { "A graph has 1 to ${TaskGraphRules.MaxTasks} tasks" }
        by.checked()
        val now = clock()
        val resolved = draft.tasks.associateWith { task ->
            (listOfNotNull(task.seat) + task.alternatives?.seats.orEmpty() + listOfNotNull(task.alternatives?.review)).map(resolveSeat)
        }
        val seats = resolved.values.flatten().flatMap { listOf(it.seat) + it.lenses.map { lens -> lens.seat } }.filterNot { it.lead }
        val expanded = draft.tasks.sumOf { task -> task.alternatives?.let { 3 * it.seats.size + 1 } ?: 1 }
        require(expanded <= TaskGraphRules.MaxTasks) { "Expanded alternatives exceed the graph task limit" }
        val envelope = draft.envelope.copy(
            agents = draft.envelope.agents.ifEmpty { seats.mapNotNull { it.agent }.distinct() },
            writes = draft.envelope.writes.ifEmpty { draft.tasks.filter { task -> resolved[task].orEmpty().any { it.seat.access == TaskAccess.Write } }.flatMap { it.scope }.distinct() },
            maxTasks = maxOf(draft.envelope.maxTasks, expanded),
        )
        val shell = TaskGraph(
            id = "G${ledger.graphs}",
            title = BoardText.title(draft.title),
            goal = BoardText.bounded(draft.goal, "goal", 20_000),
            status = if (by.kind == BoardActorKind.Person) TaskGraphStatus.Draft else TaskGraphStatus.Proposed,
            lead = (draft.lead ?: by.session)?.also { require(BoardRefs.pattern.matches(it)) { "$it is not a session: use claude:<session>, codex:<session>, agy:<conversation> or hangar:<conversation>" } },
            envelope = envelope,
            benchmark = benchmark,
            baseCommits = baseCommits,
            revision = 0,
            createdBy = by,
            createdAt = now,
            updatedAt = now,
        )
        var next = ledger.next
        val editing = TaskGraphEditing(shell, emptyList(), TaskGraphCaller(by, lead = true), now, { resolveSeat(it).seat }) { "T${next++}" }
        val applied = try {
            editing.apply(TaskGraphPatch(draft.tasks, "Proposed ${shell.title}", expectedRevision = 0))
        } catch (outside: TaskGraphOutside) {
            throw IllegalArgumentException("The proposal's tasks fall outside its own envelope: ${outside.reasons.joinToString("; ")}")
        }
        val graph = if (benchmark == null) applied.graph else applied.graph.copy(benchmark = benchmark.copy(
            definition = TaskGraphView(applied.graph, applied.tasks).definition()))
        commit(graph, applied.tasks, emptyList(), next, ledger.graphs + 1, decompositions = editing.decompositions)
        return view(shell.id)
    }

    @Synchronized fun patch(id: String, patch: TaskGraphPatch, caller: TaskGraphCaller, approvedBy: String? = null): TaskGraphApplied {
        val graph = graph(id)
        var next = ledger.next
        val editing = TaskGraphEditing(graph, members(id), caller, clock(), { resolveSeat(it).seat }) { "T${next++}" }
        val applied = editing.apply(patch, approvedBy)
        commit(applied.graph, applied.tasks, applied.removed, next, decompositions = editing.decompositions)
        return applied
    }

    private fun warnings(members: Map<String, BoardTask>): List<TaskGraphWarning> = TaskGraphRules.warnings(members,
        members.mapValues { (_, task) -> scopeModules(task.scope) })

    @Synchronized fun check(id: String, patch: TaskGraphPatch, caller: TaskGraphCaller): TaskGraphCheck {
        val before = members(id).associateBy { it.id }
        fun preview(approvedBy: String? = null): TaskGraphApplied {
            var next = ledger.next
            return TaskGraphEditing(graph(id), before.values.toList(), caller, clock(), { resolveSeat(it).seat }) { "T${next++}" }.apply(patch, approvedBy, preview = true)
        }
        var outside = emptyList<String>()
        val applied = try { preview() } catch (error: TaskGraphOutside) {
            outside = error.reasons
            preview("Preview only")
        }
        val projected = before.toMutableMap()
        applied.removed.forEach(projected::remove)
        applied.tasks.forEach { projected[it.id] = it }
        return TaskGraphCheck(outside, warnings(projected), TaskGraphRules.affected(patch.ops, before).map { it.id })
    }

    @Synchronized fun outside(id: String, patch: TaskGraphPatch, caller: TaskGraphCaller): List<String> = check(id, patch, caller).outside

    @Synchronized fun revert(id: String, revision: Long, by: BoardActor): TaskGraphApplied {
        require(by.kind == BoardActorKind.Person) { "Only a person reverts a change" }
        val change = graph(id).changes.firstOrNull { it.revision == revision } ?: error("$id has no change at revision $revision")
        require(change.undo.isNotEmpty()) { "Revision $revision cannot be reverted" }
        return patch(id, TaskGraphPatch(change.undo, "Revert revision $revision: ${change.reason}"), TaskGraphCaller(by))
    }

    @Synchronized fun start(id: String, by: BoardActor, expected: Long? = null): TaskGraph {
        require(by.kind == BoardActorKind.Person) { "Only a person approves and starts a graph" }
        val graph = graph(id)
        require(expected == null || graph.revision == expected) { "$id changed since revision $expected; look at it again before approving" }
        require(graph.status in setOf(TaskGraphStatus.Draft, TaskGraphStatus.Proposed, TaskGraphStatus.Paused)) { "$id is ${graph.status.name.lowercase()}" }
        require(members(id).any { it.graph?.kind != TaskKind.Note }) { "$id has no tasks to run" }
        val now = clock()
        return settleGraph(graph.copy(status = TaskGraphStatus.Running, approvedRevision = graph.revision + 1, reason = null), by, now,
            if (graph.status == TaskGraphStatus.Paused) "Resumed" else "Approved and started")
    }

    @Synchronized fun pause(id: String, caller: TaskGraphCaller, reason: String): TaskGraph {
        require(caller.person || caller.lead) { "Only a person or the lead pauses a graph" }
        val graph = graph(id)
        require(graph.status == TaskGraphStatus.Running) { "$id is not running" }
        return settleGraph(graph.copy(status = TaskGraphStatus.Paused, reason = BoardText.bounded(reason, "reason", 500).ifEmpty { "Paused by ${caller.by.name}" }), caller.by, clock(), "Paused")
    }

    @Synchronized fun cancel(id: String, by: BoardActor): TaskGraph {
        require(by.kind == BoardActorKind.Person) { "Only a person cancels a graph" }
        val graph = graph(id)
        require(graph.status !in setOf(TaskGraphStatus.Finished, TaskGraphStatus.Failed, TaskGraphStatus.Cancelled)) { "$id is already ${graph.status.name.lowercase()}" }
        val now = clock()
        val open = members(id).filter { it.graph?.state in TaskGraphRules.Open }.map { task ->
            task.copy(graph = task.graph?.copy(state = TaskState.Cancelled, note = "The graph was cancelled"), updatedAt = now)
        }
        val next = graph.copy(status = TaskGraphStatus.Cancelled, revision = graph.revision + 1, updatedAt = now, reason = "Cancelled by ${by.name}",
            changes = (graph.changes + TaskGraphChange(graph.revision + 1, now, by, "Cancelled", listOf("Cancelled $id"))).takeLast(200))
        commit(next, open, emptyList(), ledger.next)
        return next
    }

    @Synchronized fun advance(id: String, task: String, change: (BoardTask, TaskPlan) -> BoardTask): BoardTask {
        val current = get(task)
        val plan = requireNotNull(current.graph?.takeIf { it.id == id }) { "$task is not in $id" }
        val next = change(current, plan).copy(updatedAt = clock())
        if (next == current) return current
        val graph = graph(id)
        val tokens = (next.graph?.outcome?.tokens ?: 0) - (plan.outcome?.tokens ?: 0)
        commit(graph.copy(revision = graph.revision + 1, updatedAt = clock(), tokensUsed = graph.tokensUsed + tokens.coerceAtLeast(0)), listOf(next), emptyList(), ledger.next)
        return get(task)
    }

    @InternalWorkGraphApi @Synchronized fun resolveIntegration(task: String, attempt: Int, tree: AgentWorktree,
        paths: List<String>, reason: String, by: BoardActor, review: String? = null): BoardTask {
        val current = get(task)
        val plan = requireNotNull(current.graph)
        val graph = graph(plan.id)
        require(by.kind == BoardActorKind.Schedule && plan.kind == TaskKind.Merge &&
            plan.attempt == attempt && plan.worktreeId == tree.id &&
            plan.state in setOf(TaskState.Running, TaskState.Succeeded)) { "The integration attempt changed" }
        require(graph.status == TaskGraphStatus.Running && tree.inputs.isNotEmpty()) { "Resolution requires a running graph and retained inputs" }
        require(paths.size <= 200 && paths.all { it.length <= 4000 })
        val original = members(plan.id)
        val inputs = tree.inputs.keys.map(::get).sortedBy { it.number }
        val scope = current.scope.ifEmpty { inputs.flatMap { it.scope }.distinct() }
        val seat = (listOfNotNull(plan.seat) + inputs.mapNotNull { it.graph?.resolvedSeat?.seat ?: it.graph?.seat })
            .firstOrNull { request ->
                runCatching { resolveSeat(request).seat }.getOrNull()?.let { effective ->
                    effective.access == TaskAccess.Write && !effective.lead &&
                        TaskGraphRules.outside(effective, scope, graph.envelope).isEmpty()
                } == true
            }
        var next = ledger.next
        val applied = TaskGraphEditing(graph, original,
            TaskGraphCaller(by, lead = true), clock(), { resolveSeat(it).seat }) { "T${next++}" }.apply(TaskGraphPatch(
            ops = listOf(TaskGraphOp.Add("Resolve $task: ${current.title}".take(200), key = "resolution",
                intent = ("Resolve the integration in the assigned owned checkout. Preserve every input's intended change. " +
                    "Remove conflict markers and leave the combined result for independent review and checks.\n" +
                    "Reason: $reason\nConflicting paths:\n${paths.joinToString("\n").take(8000)}\n" +
                    "Exact inputs:\n${tree.inputs.entries.joinToString("\n") { "${it.key}: ${it.value}" }}").take(20000),
                acceptance = listOf("All named integration conflicts are resolved", "Every input's intended change is retained",
                    "The combined candidate is independently reviewed and checked"),
                scope = scope, seat = seat, dependsOn = inputs.map { TaskDependency(it.id) }, parent = task)) +
                plan.dependsOn.map { TaskGraphOp.Disconnect(it.task, task) } +
                TaskGraphOp.Connect("resolution", task),
            reason = "Resolve integration $task within its approved envelope", expectedRevision = graph.revision,
            resolution = TaskEditResolution.Rerun), preview = true)
        val resolution = applied.tasks.single { value -> original.none { it.id == value.id } }
            .let { value -> value.copy(graph = requireNotNull(value.graph).copy(repairOf = review ?: task, worktreeId = tree.id)) }
        commit(applied.graph, applied.tasks.map { if (it.id == resolution.id) resolution else it }, applied.removed, next)
        return resolution
    }

    @InternalWorkGraphApi @Synchronized fun freezeBase(id: String, commits: Map<String, String>): Map<String, String> {
        val current = graph(id)
        if (current.baseCommits.isNotEmpty()) {
            require(current.baseCommits == commits) { "The graph baseline is already frozen" }
            return current.baseCommits
        }
        require(commits.size in 1..16 && commits.all { (source, commit) -> source.length in 1..4096 && commit.matches(Regex("[a-f0-9]{40,64}")) })
        commit(current.copy(baseCommits = commits, revision = current.revision + 1, updatedAt = clock()), emptyList(), emptyList(), ledger.next)
        return commits
    }

    @InternalWorkGraphApi @Synchronized fun sourceInputs(task: String): List<BoardTask> {
        val plan = requireNotNull(get(task).graph)
        val members = members(plan.id).associateBy { it.id }
        val pending = ArrayDeque(plan.dependsOn.filter { it.required }.map { it.task })
        val seen = mutableSetOf<String>()
        val inputs = mutableListOf<BoardTask>()
        while (pending.isNotEmpty()) {
            val next = members.getValue(pending.removeFirst())
            if (!seen.add(next.id)) continue
            val source = requireNotNull(next.graph)
            if (source.choices.isNotEmpty()) {
                val selected = requireNotNull(source.outcome?.selectedTask) { "Choose the candidate for ${next.id} first" }
                val chosen = requireNotNull(members[selected]?.graph)
                require(source.state == TaskState.Succeeded && selected in source.choices && chosen.state == TaskState.Succeeded &&
                    chosen.outcome?.candidateId == source.outcome?.inputCandidates?.get(selected)) { "The selected candidate changed; refresh the selection" }
                pending.addLast(selected)
            } else if (source.state == TaskState.Succeeded && source.worktreeId != null && source.outcome?.candidateId != null) inputs += next
            else pending.addAll(source.dependsOn.filter { it.required }.map { it.task })
        }
        return inputs.sortedBy { it.id.removePrefix("T").toIntOrNull() ?: Int.MAX_VALUE }
    }

    @Synchronized fun hold(id: String, status: TaskGraphStatus, reason: String, by: BoardActor): TaskGraph {
        val graph = graph(id)
        if (graph.status == status && graph.reason == reason) return graph
        val now = clock()
        val revision = graph.revision + 1
        val next = graph.copy(status = status, reason = reason, revision = revision, updatedAt = now,
            changes = (graph.changes + TaskGraphChange(revision, now, by, reason, listOf("${status.name} $id"))).takeLast(200))
        commit(next, emptyList(), emptyList(), ledger.next)
        return next
    }

    @Synchronized fun report(id: String, task: String, report: TaskReport, outcome: TaskOutcome, caller: TaskGraphCaller): BoardTask {
        val current = get(task)
        val plan = requireNotNull(current.graph?.takeIf { it.id == id }) { "$task is not in $id" }
        require(plan.choices.isEmpty() || report !in setOf(TaskReport.Succeeded, TaskReport.Review)) { "A selection verifies the exact candidate through the workspace" }
        require(outcome.selectedTask == null) { "Only a verified selection records selectedTask" }
        require(plan.recovery != AgentRecovery.NeedsReview) { "Reconcile the interrupted attempt in Hangar before reporting a result" }
        require(plan.state != TaskState.Limited) { "A Limited attempt waits for a person to retry it" }
        val callerAttempt = plan.attemptOf(caller.refs)
        val refusal = "An agent reports only on its own task's current attempt; $task current attempt ${plan.attempt}, caller attempt ${callerAttempt ?: "unlinked"}${outcome.attempt?.let { ", reported attempt $it" }.orEmpty()}"
        if (plan.kind == TaskKind.Gate) require(caller.person) { "Only a person passes a gate" }
        check(caller.person || plan.state != TaskState.Pending &&
            (callerAttempt == plan.attempt || caller.lead && plan.seat?.lead == true)) { refusal }
        check(outcome.attempt == null || outcome.attempt == plan.attempt) { refusal }
        require(plan.state !in setOf(TaskState.Cancelled, TaskState.Skipped)) { "$task is ${plan.state.name.lowercase()}" }
        val previous = plan.outcome?.takeIf { it.attempt == plan.attempt }
        val bounded = outcome.bounded().let { it.copy(candidateId = it.candidateId ?: previous?.candidateId,
            unverified = it.unverified.ifEmpty { previous?.unverified.orEmpty() }) }
        val now = clock()
        val state = when (report) {
            TaskReport.Running -> TaskState.Running
            TaskReport.NeedsInput, TaskReport.Blocked -> TaskState.Waiting
            TaskReport.Review, TaskReport.Succeeded -> TaskState.Succeeded
            TaskReport.Failed -> TaskState.Failed
        }
        if (plan.kind == TaskKind.Gate) require(state != TaskState.Succeeded || bounded.verdict in setOf(null, "accepted")) { "A gate is accepted or failed" }
        val verdict = if (plan.kind == TaskKind.Gate && state == TaskState.Succeeded) "accepted" else bounded.verdict
        if (plan.contract == dev.shibasis.reaktor.conductor.WorkflowContract.Decision && state == TaskState.Succeeded)
            require(verdict in setOf("pass", "repair", "fail")) { "$task has the Decision contract; report verdict pass, repair or fail" }
        val finalState = if (verdict == "fail") TaskState.Failed else state
        if (finalState == TaskState.Succeeded && (plan.kind == TaskKind.Merge || (plan.resolvedSeat?.seat ?: plan.seat)?.access == TaskAccess.Write)) {
            val finished = bounded.copy(attempt = plan.attempt)
            val refusal = finished.finishRefusal(summarize(current.copy(graph = plan.copy(outcome = finished))))
            require(refusal == null) { refusal.orEmpty() }
        }
        val merged = (plan.outcome ?: TaskOutcome()).let { old ->
            bounded.copy(summary = bounded.summary.ifEmpty { old.summary }, verdict = verdict ?: old.verdict, files = bounded.files.ifEmpty { old.files },
                checks = bounded.checks.ifEmpty { old.checks }, log = bounded.log ?: old.log, tokens = bounded.tokens ?: old.tokens, at = now, attempt = plan.attempt)
        }
        val stage = if (finalState == TaskState.Succeeded && plan.kind == TaskKind.Agent && current.stage != BoardStage.Done) BoardStage.Review else current.stage
        return advance(id, task) { value, _ ->
            value.copy(graph = plan.copy(state = finalState, outcome = merged, note = if (report == TaskReport.Blocked) bounded.summary.take(300) else plan.note),
                stage = stage, stageChangedAt = if (stage != current.stage) now else current.stageChangedAt,
                revision = value.revision + 1, history = (value.history + BoardEvent(now, caller.by, "Reported ${report.name}")).takeLast(50))
        }
    }

    @Synchronized fun claim(id: String, task: String, caller: TaskGraphCaller): BoardTask {
        require(caller.lead) { "Only the graph's lead session claims its tasks" }
        val session = requireNotNull(caller.by.session?.takeIf(BoardRefs.pattern::matches)) { "The lead claims with its session" }
        val members = members(id).associateBy { it.id }
        val current = members[task] ?: error("$task is not in $id")
        val plan = requireNotNull(current.graph)
        require(plan.seat?.lead == true) { "$task is not the lead's task" }
        require(graph(id).status == TaskGraphStatus.Running) { "$id is not running" }
        require(readiness(current, members) == TaskGraphRules.Readiness.Ready) { "$task is not ready: ${current.blockedBy(members) ?: "it is ${plan.state.name.lowercase()}"}" }
        val now = clock()
        return advance(id, task) { value, _ ->
            value.copy(work = (value.work + session).distinct(), graph = plan.copy(state = TaskState.Running, attempt = plan.attempt + 1, run = session,
                outcome = null, workAttempts = plan.workAttempts + (session to plan.attempt + 1), resolvedSeat = resolveSeat(requireNotNull(plan.seat))),
                revision = value.revision + 1, history = (value.history + BoardEvent(now, caller.by, "Claimed by the lead")).takeLast(50))
        }
    }

    private fun settleGraph(next: TaskGraph, by: BoardActor, now: Long, change: String,
        coordination: TaskCoordination? = null): TaskGraph {
        val revision = next.revision + 1
        val saved = next.copy(revision = revision, updatedAt = now,
            changes = (next.changes + TaskGraphChange(revision, now, by, change, listOf("$change ${next.id}"))).takeLast(200))
        commit(saved, emptyList(), emptyList(), ledger.next, coordination = coordination)
        return saved
    }

    private fun commit(graph: TaskGraph, changed: List<BoardTask>, removed: List<String>, next: Int,
        graphsNext: Int = ledger.graphs, coordination: TaskCoordination? = null, decompositions: List<TaskDecomposition> = emptyList()) {
        val nextLedger = BoardLedger(ledger.revision + 1, maxOf(next, ledger.next), graphsNext)
        persist { TaskGraphCommands(it, clock()).write(graph, changed, removed, nextLedger, coordination, decompositions = decompositions) }
    }

    private fun persist(write: (WorkGraph) -> Unit) {
        val base = ledger.revision
        runBlocking {
            work.editInTransaction { graph ->
                require(TaskGraphLedger.board(snapshot).second.revision == base) { "The task board changed; read it again" }
                write(graph)
            }
        }
        _changes.value = ledger.revision
    }

    private fun TaskOutcome.bounded() = copy(
        summary = summary.trim().take(TaskGraphRules.OutcomeChars),
        verdict = verdict?.trim()?.lowercase()?.takeIf(String::isNotEmpty)?.also { require(it.length <= 40) { "A verdict is one word" } },
        files = files.take(200).map { it.take(500) },
        checks = checks.take(50).map { it.copy(text = it.text.take(2_000)) },
        questions = questions.take(10).map { it.take(1_000) },
        unverified = BoardText.lines(unverified, "unverified work", 10, 1_000),
        log = log?.takeIf { BoardRefs.pattern.matches(it) },
    )

    private fun current(id: String, expected: Long?): BoardTask = get(id).also { task ->
        require(expected == null || task.revision == expected) { "${task.id} changed since revision $expected; read it again" }
    }

    private fun save(task: BoardTask, next: Int = ledger.next): BoardTask {
        val graph = task.graph?.let { graph(it.id) }
        val nextLedger = ledger.copy(revision = ledger.revision + 1, next = next)
        persist { TaskGraphCommands(it, clock()).write(graph, listOf(task), emptyList(), nextLedger) }
        return get(task.id)
    }

    private fun BoardTask.changed(now: Long, by: BoardActor, change: String) =
        copy(updatedAt = now, revision = revision + 1, history = (history + BoardEvent(now, by, change)).takeLast(50))

    private fun BoardBlocker.checked(id: String): BoardBlocker = when (this) {
        is BoardBlocker.Task -> {
            require(task != id) { "A task cannot wait on itself" }
            var next: String? = task
            val seen = mutableSetOf(id)
            while (next != null) {
                require(seen.add(next)) { "$id and $task would wait on each other" }
                next = (get(next).blocker as? BoardBlocker.Task)?.task
            }
            this
        }
        is BoardBlocker.Owner -> BoardBlocker.Owner(BoardText.bounded(owner, "owner", 100).also { require(it.isNotEmpty()) { "Name who unblocks it" } },
            BoardText.bounded(action, "action", 300).also { require(it.isNotEmpty()) { "Name the action that unblocks it" } })
    }

    private fun BoardActor.checked() = also {
        require(name.isNotBlank() && name.length <= 100) { "Name who makes the change" }
        session?.let { require(BoardRefs.pattern.matches(it)) { "$it is not a session ref" } }
    }

    private fun BoardLinks.checked() = also {
        listOfNotNull(mission, issue, pullRequest).forEach { require(it.isNotBlank() && it.length <= 500) { "Links are 1 to 500 characters" } }
    }

    private fun List<String>.refs(): List<String> = distinct().also { refs ->
        require(refs.size <= 50) { "A task links at most 50 runs and sessions" }
        refs.forEach { require(BoardRefs.pattern.matches(it)) { "$it is not a run or session: use hangar:<thread>, claude:<session>, codex:<session> or agy:<conversation>" } }
    }

}
