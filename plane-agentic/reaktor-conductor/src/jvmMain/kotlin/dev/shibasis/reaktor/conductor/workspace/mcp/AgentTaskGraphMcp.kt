package dev.shibasis.reaktor.conductor.workspace.mcp

import dev.shibasis.reaktor.conductor.workspace.AgentProfile
import dev.shibasis.reaktor.conductor.workspace.AgentWorkspace
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.BoardRefs
import dev.shibasis.reaktor.conductor.workspace.BoardTask
import dev.shibasis.reaktor.conductor.workspace.ResolvedTaskSeat
import dev.shibasis.reaktor.conductor.workspace.TaskAccess
import dev.shibasis.reaktor.conductor.workspace.TaskDecision
import dev.shibasis.reaktor.conductor.workspace.TaskEditResolution
import dev.shibasis.reaktor.conductor.workspace.TaskGraph
import dev.shibasis.reaktor.conductor.workspace.TaskGraphCheck
import dev.shibasis.reaktor.conductor.workspace.TaskGraphDraft
import dev.shibasis.reaktor.conductor.workspace.TaskGraphOp
import dev.shibasis.reaktor.conductor.workspace.TaskGraphPatch
import dev.shibasis.reaktor.conductor.workspace.TaskGraphSummary
import dev.shibasis.reaktor.conductor.workspace.TaskGraphView
import dev.shibasis.reaktor.conductor.workspace.TaskOutcome
import dev.shibasis.reaktor.conductor.workspace.TaskRecoveryAction
import dev.shibasis.reaktor.conductor.workspace.TaskReport
import dev.shibasis.reaktor.conductor.workspace.TaskSeat
import dev.shibasis.reaktor.conductor.workspace.TaskState
import dev.shibasis.reaktor.conductor.workspace.board.AgentWorkspaceJson
import dev.shibasis.reaktor.conductor.workspace.execution.SystemContext
import dev.shibasis.reaktor.conductor.workspace.execution.TaskContext
import dev.shibasis.reaktor.conductor.workspace.execution.TaskGraphTemplate
import dev.shibasis.reaktor.conductor.workspace.execution.TaskGraphTemplates
import dev.shibasis.reaktor.conductor.workspace.execution.acceptTaskCandidate
import dev.shibasis.reaktor.conductor.workspace.execution.landTaskCandidate
import dev.shibasis.reaktor.conductor.workspace.execution.recoverTask
import dev.shibasis.reaktor.conductor.workspace.execution.resumeTaskAfterLimit
import dev.shibasis.reaktor.conductor.workspace.runtime
import dev.shibasis.reaktor.conductor.workspace.session
import dev.shibasis.reaktor.conductor.workspace.store.AgentRunbook
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphApplied
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphCaller
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphText
import dev.shibasis.reaktor.conductor.workspace.taskgraph.definition
import dev.shibasis.reaktor.conductor.workspace.team.shape
import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.mcp.*
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.*

fun AgentWorkspace.taskGraphCaller(graph: String?, by: BoardActor): TaskGraphCaller {
    val session = by.session ?: return TaskGraphCaller(by)
    val refs = setOfNotNull(session, threadOf(session)?.let { BoardRefs.Hangar + it })
    val record = graph?.let(board::graph)
    val own = record?.let { board.members(it.id).filter { task ->
        task.graph?.let { it.state != TaskState.Pending && it.attemptOf(refs) == it.attempt } == true
    }.map { it.id }.toSet() }.orEmpty()
    return TaskGraphCaller(by, lead = record?.lead != null && record.lead in refs, own = own, refs = refs)
}

internal fun agentTaskGraphTools(workspace: AgentWorkspace): List<McpTool> {
    fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull ?: error("$key is required")
    fun JsonObject.long(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
    fun JsonObject.only(vararg keys: String) = also { args ->
        (args.keys - keys.toSet()).takeIf { it.isNotEmpty() }?.let { error("Unknown arguments: ${it.joinToString()}") }
    }
    fun <T> JsonObject.decode(serializer: KSerializer<T>, key: String): T =
        AgentWorkspaceJson.decodeFromJsonElement(serializer, get(key) ?: error("$key is required"))
    fun JsonObject.by(): BoardActor = decode(BoardActor.serializer(), "by").also {
        require(it.name.isNotBlank() && it.name.length <= 100) { "Name who makes the change" }
        require(it.session.let { session -> session == null || BoardRefs.pattern.matches(session) }) { "Use a valid session ref" }
    }
    fun JsonObject.patch() = TaskGraphPatch(decode(ListSerializer(TaskGraphOp.serializer()), "ops"),
        (get("reason") as? JsonPrimitive)?.contentOrNull.orEmpty(), long("expectedRevision"),
        (get("resolution") as? JsonPrimitive)?.contentOrNull?.let(TaskEditResolution::valueOf))
    fun view(id: String) = AgentWorkspaceJson.encodeToJsonElement(TaskGraphView.serializer(), workspace.board.view(id))
    fun graph(value: TaskGraph) = AgentWorkspaceJson.encodeToJsonElement(TaskGraph.serializer(), value)
    fun applied(value: TaskGraphApplied) = buildJsonObject {
        put("graph", graph(value.graph)); put("summary", JsonArray(value.summary.map(::JsonPrimitive)))
        put("tasks", JsonArray(value.tasks.map { it.id }.map(::JsonPrimitive))); put("removed", JsonArray(value.removed.map(::JsonPrimitive)))
    }
    val graphId = "graph" to stringSchema("Task graph id, such as G3")
    val resolution = "resolution" to enumSchema("For dispatched work: Supersede pauses the graph; Rerun starts replacement attempts within its approved limits. Only a person may choose.", TaskEditResolution.entries.map { it.name })
    val revision = "expectedRevision" to buildJsonObject { put("type", "integer"); put("minimum", 0); put("description", "The graph revision you read; a task changed since then refuses the change") }
    val by = "by" to objectSchema(mapOf(
        "kind" to enumSchema("Who makes the change", BoardActorKind.entries.map { it.name }),
        "name" to stringSchema("The person's name, or the agent's seat"),
        "session" to stringSchema("The calling session: claude:<session>, codex:<session>, agy:<conversation> or hangar:<run or conversation>"),
    ), listOf("kind", "name"))
    val any = buildJsonObject { put("type", "object"); put("additionalProperties", true) }
    val ops = "ops" to buildJsonObject {
        put("type", "array"); put("items", any)
        put("description", "Operations, each with type: add {title, key?, intent?, acceptance?, scope?, kind?, seat?, contract?, check?, dependsOn?, layout?, parent?, alternatives?: {seats: [two or three write seats], check, review: read-only Decision seat with two to six lenses}}, " +
            "update {task, title?, intent?, acceptance?, scope?, kind?, contract?, check?, layout?, excludedContext?: [optional memory:, decision: or atlas: refs; person-only before dispatch]}, split {task, into: [add…]}, remove {task}, " +
            "connect {from, to, condition?, required?}, disconnect {from, to}, seat {task, seat}, note {text, layout?}, retry {task}, envelope {envelope}. " +
            "A key names a task added in the same change so later operations can refer to it.")
    }
    return agentBenchTools(workspace) + listOf(
        McpTool("agent_taskgraph_templates", "List the reusable graph library: built-in patterns, saved graph templates and saved runbooks available for conversion. Task keys name profile slots. Templates carry definitions only; propose a graph and let a person approve its revision.",
            emptyObjectSchema(), true, true) {
            buildJsonObject {
                put("templates", AgentWorkspaceJson.encodeToJsonElement(ListSerializer(TaskGraphTemplate.serializer()), workspace.runbooks.templates()))
                put("runbooks", AgentWorkspaceJson.encodeToJsonElement(ListSerializer(AgentRunbook.serializer()), workspace.runbooks.list()))
            }
        },
        McpTool("agent_taskgraph_template_read", "Read one graph template and its content revision. Bind task seats, scope and check ids in the draft, then use taskgraph.propose. No work starts here.",
            objectSchema(mapOf("id" to stringSchema("Template id")), listOf("id")), true, true) { args ->
            args.only("id")
            AgentWorkspaceJson.encodeToJsonElement(TaskGraphTemplate.serializer(), workspace.runbooks.template(args.text("id")))
        },
        McpTool("agent_taskgraph_template_save", "Save a reusable graph draft with profile-slot task keys. Retain definitions and limits only; no lead session, outcomes, candidates or attempts. Built-in patterns are immutable. Updating requires the content revision read from the library.",
            objectSchema(mapOf("id" to stringSchema("Saved template id"), "draft" to any,
                "expectedRevision" to stringSchema("Existing template content revision"), by), listOf("id", "draft", "by")), false, false) { args ->
            args.only("id", "draft", "expectedRevision", "by")
            args.by()
            AgentWorkspaceJson.encodeToJsonElement(TaskGraphTemplate.serializer(), workspace.runbooks.saveTemplate(args.text("id"),
                args.decode(TaskGraphDraft.serializer(), "draft"), (args["expectedRevision"] as? JsonPrimitive)?.contentOrNull))
        },
        McpTool("agent_taskgraph_template_convert", "Convert a saved runbook at its exact content revision into a saved graph template. Preserve stage instructions, seats and result conditions; refuse pinned candidates and policies that the graph cannot represent. Nothing executes.",
            objectSchema(mapOf("runbook" to stringSchema("Saved runbook id"), "revision" to stringSchema("Runbook content revision"),
                "id" to stringSchema("Destination saved template id"), "expectedRevision" to stringSchema("Existing destination template revision"), by),
                listOf("runbook", "revision", "id", "by")), false, false) { args ->
            args.only("runbook", "revision", "id", "expectedRevision", "by")
            args.by()
            val book = workspace.runbooks.read(args.text("runbook"))
            require(book.revision == args.text("revision")) { "Runbook changed; refresh the library before converting" }
            AgentWorkspaceJson.encodeToJsonElement(TaskGraphTemplate.serializer(), workspace.runbooks.saveTemplate(args.text("id"),
                TaskGraphTemplates.convert(book.definition), (args["expectedRevision"] as? JsonPrimitive)?.contentOrNull))
        },
        McpTool("agent_taskgraph_list", "List the task graphs on this workspace's board with their status, progress, agents and token use.",
            emptyObjectSchema(), true, true) {
            buildJsonObject { put("graphs", AgentWorkspaceJson.encodeToJsonElement(ListSerializer(TaskGraphSummary.serializer()), workspace.board.summaries())) }
        },
        McpTool("agent_taskgraph_read", "Read a task graph: its record, tasks, outcomes, handoffs, decisions, retained messages, ready and blocked tasks, and advisory plan warnings. " +
            "format text returns the compact text an agent reads, at most about 60,000 characters.",
            objectSchema(mapOf(graphId, "format" to enumSchema("json or text", listOf("json", "text"))), listOf("graph")), true, true) { args ->
            args.only("graph", "format")
            val id = args.text("graph")
            if ((args["format"] as? JsonPrimitive)?.contentOrNull == "text") buildJsonObject {
                put("revision", workspace.board.graph(id).revision); put("text", TaskGraphText.render(workspace.board.view(id)))
            } else view(id)
        },
        McpTool("agent_taskgraph_decide", "Record a versioned decision with rationale and graph/task subjects. A person may accept or supersede an accepted decision; agents record claims for their own tasks. History is retained.",
            objectSchema(mapOf(graphId, "statement" to stringSchema("Decision statement"), "rationale" to stringSchema("Evidence and rationale"),
                "subjects" to buildJsonObject { put("type", "array"); put("items", stringSchema("This graph or one of its task ids")) },
                "supersedes" to stringSchema("Retained decision id"), "personAccepted" to buildJsonObject { put("type", "boolean") }, revision, by),
                listOf("graph", "statement", "rationale", "subjects", "expectedRevision", "by")), readOnly = false, idempotent = false) { args ->
            args.only("graph", "statement", "rationale", "subjects", "supersedes", "personAccepted", "expectedRevision", "by")
            val id = args.text("graph")
            val caller = workspace.taskGraphCaller(id, args.by())
            val draft = TaskDecision(id, args.text("statement"), args.text("rationale"),
                args.decode(ListSerializer(String.serializer()), "subjects"),
                supersedes = (args["supersedes"] as? JsonPrimitive)?.contentOrNull,
                personAccepted = (args["personAccepted"] as? JsonPrimitive)?.booleanOrNull ?: false)
            synchronized(workspace.board) {
                require(args.long("expectedRevision") == workspace.board.graph(id).revision) { "The graph changed; read its current revision" }
                val tasks = workspace.board.members(id).map { it.id }.toSet()
                require(draft.subjects.all { it == id || it in tasks }) { "Decision subjects belong to this graph" }
                require(caller.person || caller.lead || draft.subjects.all { it in caller.own }) { "Only the person, lead or task owner records a decision" }
                val previous = draft.supersedes?.let { ref -> workspace.board.view(id).decisions.firstOrNull { it.id == ref } }
                require(caller.person || previous?.personAccepted != true) { "Only a person supersedes an accepted decision" }
                AgentWorkspaceJson.encodeToJsonElement(TaskDecision.serializer(), workspace.board.appendDecision(draft, caller.by))
            }
        },
        suspendingMcpTool("agent_taskgraph_context", "Preview the exact task prompt and optional context for this graph/source snapshot, or the saved dispatch inputs. Candidate evidence, repository instructions and provider policy are added by the native turn.",
            objectSchema(mapOf(graphId, "task" to stringSchema("Task id")), listOf("graph", "task")), true, true) { args ->
            args.only("graph", "task")
            AgentWorkspaceJson.encodeToJsonElement(TaskContext.serializer(), requireNotNull(workspace.graphs) { "Task graph runtime is unavailable" }.context(args.text("graph"), args.text("task")))
        },
        McpTool("agent_taskgraph_seats", "Profiles, agents, models and efforts this workspace can run. Supply seat to resolve its profile and task overrides. A read-only Decision seat may name lenses: [profile ids], two to six profiles from both Codex and Claude Code; its main seat independently verifies the findings. Resolved profiles are pinned at dispatch.",
            objectSchema(mapOf("seat" to any)), true, true) { args ->
            args.only("seat")
            val resolved = args["seat"]?.let { workspace.resolveSeat(AgentWorkspaceJson.decodeFromJsonElement(TaskSeat.serializer(), it)) }
            val info = workspace.info()
            buildJsonObject {
                putJsonArray("agents") {
                    info.providers.forEach { provider ->
                        val capability = info.capability(provider)
                        addJsonObject {
                            put("agent", provider.name)
                            capability?.defaultModel?.let { put("defaultModel", it) }
                            putJsonArray("models") { capability?.models.orEmpty().forEach { add(it.id) } }
                            put("modelChoices", AgentWorkspaceJson.encodeToJsonElement(ListSerializer(dev.shibasis.reaktor.conductor.ModelChoice.serializer()), capability?.models.orEmpty()))
                            putJsonArray("efforts") { capability?.effort?.supported.orEmpty().forEach { add(it.value) } }
                        }
                    }
                }
                put("profiles", AgentWorkspaceJson.encodeToJsonElement(ListSerializer(AgentProfile.serializer()), workspace.profiles.list()))
                resolved?.let { put("resolved", AgentWorkspaceJson.encodeToJsonElement(ResolvedTaskSeat.serializer(), it)) }
                put("access", JsonArray(TaskAccess.entries.map { JsonPrimitive(it.name) }))
                put("lead", "A seat of {\"lead\": true} leaves the task to the session that proposed the graph")
            }
        },
        McpTool("agent_profile_list", "List built-in and saved agent profiles with their revisions, perspectives and default seats.", emptyObjectSchema(), true, true) {
            buildJsonObject { put("profiles", AgentWorkspaceJson.encodeToJsonElement(ListSerializer(AgentProfile.serializer()), workspace.profiles.list())) }
        },
        McpTool("agent_profile_read", "Read one agent profile and its revision. Copy a built-in profile with a new id to customize it.",
            objectSchema(mapOf("id" to stringSchema("Profile id")), listOf("id")), true, true) { args ->
            args.only("id")
            AgentWorkspaceJson.encodeToJsonElement(AgentProfile.serializer(), workspace.profiles.read(args.text("id")))
        },
        McpTool("agent_profile_save", "Save a named agent profile. Updates name expectedRevision; built-ins cannot be edited. The owner records the author. Optional budget: {maxTokens: positive integer, maxCostUsd: positive number (Claude Code only), timeoutMillis: positive integer}. Tasks inherit this budget unless they override it.",
            objectSchema(mapOf("profile" to any, "expectedRevision" to buildJsonObject {
                put("type", "integer"); put("minimum", 0); put("description", "The profile revision you read; required when updating an existing profile")
            }, by), listOf("profile", "by")), readOnly = false, idempotent = false) { args ->
            args.only("profile", "expectedRevision", "by")
            val profile = args.decode(AgentProfile.serializer(), "profile")
            workspace.resolveSeat(TaskSeat(profile.runtime, profile.model, profile.effort, profile.access, budget = profile.budget))
            AgentWorkspaceJson.encodeToJsonElement(AgentProfile.serializer(), workspace.profiles.save(profile, args.by(), args.long("expectedRevision")))
        },
        McpTool("agent_context_list", "List built-in and saved reusable system contexts (roles: instructions, permission, tool policies, budgets, plan scopes and group) independent of model and reasoning level.", emptyObjectSchema(), true, true) {
            buildJsonObject { put("contexts", AgentWorkspaceJson.encodeToJsonElement(ListSerializer(SystemContext.serializer()), workspace.contexts.list())) }
        },
        McpTool("agent_context_read", "Read one system context and its revision.",
            objectSchema(mapOf("id" to stringSchema("Context id")), listOf("id")), true, true) { args ->
            args.only("id")
            AgentWorkspaceJson.encodeToJsonElement(SystemContext.serializer(), workspace.contexts.read(args.text("id")))
        },
        McpTool("agent_context_save", "Save a reusable system context independent of runtime, model and reasoning effort.",
            objectSchema(mapOf("context" to any, "expectedRevision" to buildJsonObject {
                put("type", "integer"); put("minimum", 0); put("description", "The context revision you read; required when updating an existing context")
            }, by), listOf("context", "by")), readOnly = false, idempotent = false) { args ->
            args.only("context", "expectedRevision", "by")
            val context = args.decode(SystemContext.serializer(), "context")
            AgentWorkspaceJson.encodeToJsonElement(SystemContext.serializer(), workspace.contexts.save(context, args.by(), args.long("expectedRevision")))
        },
        McpTool("agent_context_delete", "Delete a saved system context. A saved change to a built-in goes back to the built-in. The file moves to a retired folder, and agents made from it keep their own instructions.",
            objectSchema(mapOf("id" to stringSchema("Context id"), "expectedRevision" to buildJsonObject {
                put("type", "integer"); put("minimum", 1); put("description", "The context revision you read")
            }, by), listOf("id", "expectedRevision", "by")), readOnly = false, idempotent = false) { args ->
            args.only("id", "expectedRevision", "by")
            val id = args.text("id")
            val restored = workspace.contexts.delete(id, args.by(), requireNotNull(args.long("expectedRevision")) { "Name the context revision you read" })
            buildJsonObject {
                put("deleted", id)
                restored?.let { put("restored", AgentWorkspaceJson.encodeToJsonElement(SystemContext.serializer(), it)) }
            }
        },
        McpTool("agent_taskgraph_propose", "Propose a task graph: a title, the goal, its tasks with dependencies and seats, and an envelope. " +
            "It appears in Hangar as Proposed; nothing runs until a person approves it. Tasks name their dependencies by key. A managed seat may set budget: {maxTokens, maxCostUsd, timeoutMillis}; task budgets override profile defaults. Token caps stop on reported usage; USD caps require Claude Code.",
            objectSchema(mapOf(
                "title" to stringSchema("One line, at most 200 characters"),
                "goal" to stringSchema("What the graph is for and what done looks like"),
                "tasks" to buildJsonObject { put("type", "array"); put("items", any); put("description", "Tasks as add operations: {key, title, intent, acceptance, scope, kind, seat, contract, check, dependsOn: [{task: key, condition, required?: true}], alternatives?: {seats: [two or three write seats], check, review: read-only Decision seat with two to six lenses}}. An alternatives key resolves to its selection; only the chosen candidate feeds downstream work.") },
                "envelope" to buildJsonObject { put("type", "object"); put("additionalProperties", true); put("description", "Graph limits and permitted seats; chooseTop defaults false and only a person may enable it to choose the highest-ranked eligible alternative") },
                "lead" to stringSchema("The lead session, such as claude:<session>; defaults to the caller's session"),
                by,
            ), listOf("title", "tasks", "by")), readOnly = false, idempotent = false) { args ->
            args.only("title", "goal", "tasks", "envelope", "lead", "by")
            val draft = AgentWorkspaceJson.decodeFromJsonElement(TaskGraphDraft.serializer(), JsonObject(args.filterKeys { it != "by" }))
            AgentWorkspaceJson.encodeToJsonElement(TaskGraphView.serializer(), workspace.board.propose(draft, args.by()))
        },
        McpTool("agent_taskgraph_check", "Check a change without applying it. Returns outside-envelope reasons and advisory plan warnings for the resulting graph; a refusal or conflict fails. Warnings do not block Start.",
            objectSchema(mapOf(graphId, ops, "reason" to stringSchema("Why"), revision, resolution, by), listOf("graph", "ops", "by")), true, true) { args ->
            args.only("graph", "ops", "reason", "expectedRevision", "resolution", "by")
            val id = args.text("graph")
            val patch = args.patch()
            AgentWorkspaceJson.encodeToJsonElement(TaskGraphCheck.serializer(), workspace.board.check(id, patch, workspace.taskGraphCaller(id, args.by())))
        },
        McpTool("agent_taskgraph_patch", "Change a task graph: add, edit, split or remove tasks, add or remove dependencies, change seats or add notes. " +
            "Name the revision you read and a reason. Dispatched work requires a person to preview affected tasks and choose Supersede or Rerun at that exact revision. Other changes inside the envelope apply at once.",
            objectSchema(mapOf(graphId, ops, "reason" to stringSchema("Why"), revision, resolution,
                "approvedBy" to stringSchema("The person who approved this exact change through the door"), by), listOf("graph", "ops", "by")),
            readOnly = false, idempotent = false, effect = "SourceWrite") { args ->
            args.only("graph", "ops", "reason", "expectedRevision", "resolution", "approvedBy", "by")
            val id = args.text("graph")
            val patch = args.patch()
            applied(workspace.board.patch(id, patch, workspace.taskGraphCaller(id, args.by()), approvedBy = (args["approvedBy"] as? JsonPrimitive)?.contentOrNull))
        },
        McpTool("agent_taskgraph_report", "Report on a task: Running, NeedsInput, Blocked, Review, Succeeded or Failed, with a summary and evidence. " +
            "Reports belong to the current attempt and its linked session; the lead reports on its lead tasks; only a person passes a gate. A candidate selection names selectedTask and the exact candidate; the owner verifies checks and panel evidence.",
            objectSchema(mapOf(graphId, "task" to stringSchema("Task id"), "status" to enumSchema("The task's status", TaskReport.entries.map { it.name }),
                "attempt" to buildJsonObject { put("type", "integer"); put("minimum", 0); put("description", "The attempt observed by the caller; stale reports are refused") },
                "selectedTask" to stringSchema("Eligible writing task chosen by a person"), "candidate" to stringSchema("Exact final candidate id; a selection uses the candidate displayed in choices"),
                "summary" to stringSchema("What happened, at most 8,000 characters"), "verdict" to stringSchema("pass, repair or fail for a Decision task; accepted for a gate"),
                "files" to buildJsonObject { put("type", "array"); put("items", stringSchema("A changed file")) },
                "questions" to buildJsonObject { put("type", "array"); put("items", stringSchema("A question for the person")) },
                "unverified" to buildJsonObject { put("type", "array"); put("maxItems", 10); put("items", stringSchema("Specific work that could not be verified, and why")) }, by),
                listOf("graph", "task", "status", "by")), readOnly = false, idempotent = true) { args ->
            args.only("graph", "task", "status", "attempt", "summary", "verdict", "files", "questions", "unverified", "selectedTask", "candidate", "by")
            val id = args.text("graph")
            val outcome = TaskOutcome(summary = (args["summary"] as? JsonPrimitive)?.contentOrNull.orEmpty(), verdict = (args["verdict"] as? JsonPrimitive)?.contentOrNull,
                files = (args["files"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty(), questions = (args["questions"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty(),
                attempt = (args["attempt"] as? JsonPrimitive)?.intOrNull,
                unverified = (args["unverified"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty(),
                selectedTask = (args["selectedTask"] as? JsonPrimitive)?.contentOrNull, candidateId = (args["candidate"] as? JsonPrimitive)?.contentOrNull)
            val task = workspace.reportTask(id, args.text("task"), TaskReport.valueOf(args.text("status")), outcome, workspace.taskGraphCaller(id, args.by()))
            AgentWorkspaceJson.encodeToJsonElement(BoardTask.serializer(), task)
        },
        McpTool("agent_taskgraph_claim", "The lead takes one of its ready tasks: the task starts and links the lead's session.",
            objectSchema(mapOf(graphId, "task" to stringSchema("Task id"), by), listOf("graph", "task", "by")), readOnly = false, idempotent = true) { args ->
            args.only("graph", "task", "by")
            val id = args.text("graph")
            AgentWorkspaceJson.encodeToJsonElement(BoardTask.serializer(), workspace.claimTask(id, args.text("task"), workspace.taskGraphCaller(id, args.by())))
        },
        McpTool("agent_taskgraph_recover", "A person reconciles an interrupted attempt: Retry reuses its checkout; KeepWork captures a candidate for independent review; Abandon retains a Git snapshot before removing its writing checkout.",
            objectSchema(mapOf(graphId, "task" to stringSchema("Interrupted task id"), revision,
                "attempt" to buildJsonObject { put("type", "integer"); put("minimum", 1) },
                "action" to enumSchema("Recovery action", TaskRecoveryAction.entries.map { it.name }), by),
                listOf("graph", "task", "expectedRevision", "attempt", "action", "by")), readOnly = false, idempotent = false, effect = "SourceWrite") { args ->
            args.only("graph", "task", "expectedRevision", "attempt", "action", "by")
            AgentWorkspaceJson.encodeToJsonElement(TaskGraphView.serializer(), workspace.recoverTask(args.text("graph"),
                args.text("task"), requireNotNull(args.long("expectedRevision")), requireNotNull(args.long("attempt")).toInt(),
                TaskRecoveryAction.valueOf(args.text("action")), args.by()))
        },
        McpTool("agent_taskgraph_limit_resume", "A person chooses one retry at the provider-reported reset, or cancels that choice and keeps waiting. Requires the displayed graph revision and Limited attempt.",
            objectSchema(mapOf(graphId, "task" to stringSchema("Limited task id"), revision,
                "attempt" to buildJsonObject { put("type", "integer"); put("minimum", 1) },
                "atReset" to buildJsonObject { put("type", "boolean") }, by),
                listOf("graph", "task", "expectedRevision", "attempt", "atReset", "by")), readOnly = false, idempotent = false, effect = "SourceWrite") { args ->
            args.only("graph", "task", "expectedRevision", "attempt", "atReset", "by")
            AgentWorkspaceJson.encodeToJsonElement(TaskGraphView.serializer(), workspace.resumeTaskAfterLimit(args.text("graph"),
                args.text("task"), requireNotNull(args.long("expectedRevision")), requireNotNull(args.long("attempt")).toInt(),
                requireNotNull((args["atReset"] as? JsonPrimitive)?.booleanOrNull), args.by()))
        },
        McpTool("agent_taskgraph_accept", "A person accepts a writing task's exact candidate after its review and required checks pass.",
            objectSchema(mapOf(graphId, "task" to stringSchema("Writing task id"), "candidate" to stringSchema("Exact candidate id"), revision, by),
                listOf("graph", "task", "candidate", "expectedRevision", "by")), readOnly = false, idempotent = false) { args ->
            args.only("graph", "task", "candidate", "expectedRevision", "by")
            AgentWorkspaceJson.encodeToJsonElement(TaskGraphView.serializer(), workspace.acceptTaskCandidate(args.text("graph"),
                args.text("task"), args.text("candidate"), requireNotNull(args.long("expectedRevision")), args.by()))
        },
        suspendingMcpTool("agent_taskgraph_land", "A person lands an accepted candidate's hunks in local commits, preserving unrelated work and staging, then removes its owned worktree.",
            objectSchema(mapOf(graphId, "task" to stringSchema("Writing task id"), "candidate" to stringSchema("Exact accepted candidate id"), revision, by),
                listOf("graph", "task", "candidate", "expectedRevision", "by")), readOnly = false, idempotent = true, effect = "SourceWrite") { args ->
            args.only("graph", "task", "candidate", "expectedRevision", "by")
            AgentWorkspaceJson.encodeToJsonElement(TaskGraphView.serializer(), workspace.landTaskCandidate(args.text("graph"),
                args.text("task"), args.text("candidate"), requireNotNull(args.long("expectedRevision")), args.by()))
        },
        McpTool("agent_taskgraph_start", "A person approves the graph at the revision on screen and starts it, or resumes a paused graph.",
            objectSchema(mapOf(graphId, revision, by), listOf("graph", "by")), readOnly = false, idempotent = true, effect = "SourceWrite") { args ->
            args.only("graph", "expectedRevision", "by")
            graph(workspace.board.start(args.text("graph"), args.by(), args.long("expectedRevision"))).also { workspace.graphs?.sync() }
        },
        McpTool("agent_taskgraph_pause", "Pause a running graph: running tasks finish, no new task starts. A person or the lead pauses.",
            objectSchema(mapOf(graphId, "reason" to stringSchema("Why"), by), listOf("graph", "by")), readOnly = false, idempotent = true) { args ->
            args.only("graph", "reason", "by")
            val id = args.text("graph")
            graph(workspace.board.pause(id, workspace.taskGraphCaller(id, args.by()), (args["reason"] as? JsonPrimitive)?.contentOrNull.orEmpty()))
        },
        McpTool("agent_taskgraph_cancel", "A person cancels a graph: its open tasks are cancelled and their runs stopped.",
            objectSchema(mapOf(graphId, by), listOf("graph", "by")), readOnly = false, idempotent = true, effect = "SourceWrite") { args ->
            args.only("graph", "by")
            graph(workspace.board.cancel(args.text("graph"), args.by())).also { workspace.graphs?.sync() }
        },
        McpTool("agent_taskgraph_revert", "A person reverts one recorded change by its revision.",
            objectSchema(mapOf(graphId, "revision" to buildJsonObject { put("type", "integer"); put("minimum", 1) }, by), listOf("graph", "revision", "by")),
            readOnly = false, idempotent = false, effect = "SourceWrite") { args ->
            args.only("graph", "revision", "by")
            applied(workspace.board.revert(args.text("graph"), requireNotNull(args.long("revision")) { "revision is required" }, args.by()))
        },
        McpTool("agent_taskgraph_shape", "The reaktor-graph shape of a task graph: the coordinator, a node per task with its status, agent and attempt, and a wire per dependency.",
            objectSchema(mapOf(graphId), listOf("graph")), true, true) { args ->
            args.only("graph")
            AgentWorkspaceJson.encodeToJsonElement(GraphShape.serializer(), requireNotNull(workspace.graphs) { "This workspace runs no task graphs" }.shape(args.text("graph")))
        },
    )
}
