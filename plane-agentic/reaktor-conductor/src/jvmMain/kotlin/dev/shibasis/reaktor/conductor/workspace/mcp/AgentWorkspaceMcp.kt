package dev.shibasis.reaktor.conductor.workspace.mcp

import dev.shibasis.reaktor.conductor.AgentDecision
import dev.shibasis.reaktor.conductor.CommandOutcome
import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.Entitlement
import dev.shibasis.reaktor.conductor.EntitlementAdmission
import dev.shibasis.reaktor.conductor.HybridHandoff
import dev.shibasis.reaktor.conductor.HybridReply
import dev.shibasis.reaktor.conductor.placement.ExecutionPreflight
import dev.shibasis.reaktor.conductor.placement.ExecutionTarget
import dev.shibasis.reaktor.conductor.subject.WorkSubject
import dev.shibasis.reaktor.conductor.workspace.AgentAttachment
import dev.shibasis.reaktor.conductor.workspace.AgentRunControl
import dev.shibasis.reaktor.conductor.workspace.AgentRunRecord
import dev.shibasis.reaktor.conductor.workspace.AgentSubmission
import dev.shibasis.reaktor.conductor.workspace.AgentTasksPage
import dev.shibasis.reaktor.conductor.workspace.AgentTranscript
import dev.shibasis.reaktor.conductor.workspace.AgentWorkspace
import dev.shibasis.reaktor.conductor.workspace.AgentWorkspaceInfo
import dev.shibasis.reaktor.conductor.workspace.board.AgentWorkspaceJson
import dev.shibasis.reaktor.conductor.workspace.store.agentMemoryResourceTools
import dev.shibasis.reaktor.conductor.workspace.store.agentMemoryTools
import dev.shibasis.reaktor.conductor.workspace.taskgraph.definition
import dev.shibasis.reaktor.conductor.workspace.team.agentContextTools
import dev.shibasis.reaktor.mcp.*
import kotlinx.serialization.json.*

private fun JsonObject.long(name: String, default: Long) = (get(name) as? JsonPrimitive)?.longOrNull ?: default

private fun AgentWorkspace.taskPageResult(page: AgentTasksPage): JsonElement =
    AgentWorkspaceJson.encodeToJsonElement(AgentTasksPage.serializer(), taskSummaries(page))

internal fun agentTasksWaitTool(workspace: AgentWorkspace): Tool = Tool(
    ToolDefinition(
        "agent_tasks_wait",
        "Wait for the workspace task revision to change, then return the current search page. Use its revision on the next wait.",
        objectSchema(mapOf("revision" to buildJsonObject { put("type", "integer"); put("minimum", 0) },
            "query" to stringSchema("Task search"), "offset" to buildJsonObject { put("type", "integer"); put("minimum", 0); put("maximum", 200) },
            "limit" to buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 50) },
            "timeoutMillis" to buildJsonObject { put("type", "integer"); put("minimum", 0); put("maximum", 30000) }), listOf("revision")),
        readOnly = true,
        idempotent = true,
    ),
) { arguments ->
    val query = arguments["query"]?.jsonPrimitive?.content.orEmpty()
    val offset = arguments.long("offset", 0).toInt()
    val limit = arguments.long("limit", 50).toInt()
    val timeout = arguments.long("timeoutMillis", 30000)
    val page = if (timeout == 0L) workspace.tasksPage(query, offset, limit)
    else workspace.awaitTasks(arguments.long("revision", 0), query, offset, limit, timeout)
    ToolResult(workspace.taskPageResult(page))
}

internal fun agentWorkspaceTools(workspace: AgentWorkspace, extraTools: List<McpTool> = emptyList()): List<McpTool> {
    fun JsonObject.string(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull ?: error("$name is required")
    fun result(record: AgentRunRecord) = AgentWorkspaceJson.encodeToJsonElement(AgentRunRecord.serializer(), record)
    fun summary(record: AgentRunRecord) = JsonObject(result(workspace.taskSummaries(AgentTasksPage(0, listOf(record))).runs.single().copy(
        output = record.output.takeLast(12_000), outputTruncated = record.outputTruncated || record.output.length > 12_000)).jsonObject +
        ("pendingIds" to JsonArray((record.pending + record.participants.values.flatMap { it.pending }).map { it.id }
            .distinct().map(::JsonPrimitive))))
    fun outcome(value: CommandOutcome) = AgentWorkspaceJson.encodeToJsonElement(CommandOutcome.serializer(), value)
    val runSchema = objectSchema(mapOf("runId" to stringSchema("Exact run id")), listOf("runId"))
    val providerNames = workspace.configuredProviderNames()
    val collaborationNames = workspace.configuredCollaborationNames()
    val submission = mapOf(
        "requestId" to stringSchema("Unique idempotency key for this exact submission"),
        "provider" to enumSchema("Provider configured by this workspace", providerNames),
        "prompt" to stringSchema("Task, at most 100000 characters"),
        "title" to stringSchema("Optional desktop conversation title, one line of up to 80 characters; defaults to the first task line"),
        "folder" to stringSchema(
            "Optional absolute folder inside this workspace for a single-agent turn; it never chooses placement",
        ),
        "target" to enumSchema(
            "Auto never waits for a person; Managed runs a Reaktor harness; Desktop opens the provider's app",
            ExecutionTarget.entries.map { it.name },
        ),
        "threadId" to stringSchema("Optional existing Reaktor conversation id"),
        "parentRunId" to stringSchema("Optional parent run for one-level read-only peer delegation; at most eight children"),
        "model" to stringSchema("Optional model override; omitted uses provider configuration"),
        "effort" to stringSchema("Native reasoning effort; omitted preserves provider defaults"),
        "transport" to enumSchema("Automatic uses interactive Single and batch collaboration", listOf("Automatic", "Interactive", "Batch")),
        "allowWrites" to buildJsonObject { put("type", "boolean") },
        "timeoutMillis" to buildJsonObject { put("type", "integer"); put("minimum", 1); put("description", "Optional positive executor turn budget in milliseconds; use a longer budget for editing, builds and tests.") },
        "scope" to buildJsonObject { put("type", "array"); put("maxItems", 100); put("items", stringSchema("Source path, build module or shared interface; omitted writers hold the whole workspace")) },
        "councilHybrid" to buildJsonObject { put("type", "boolean"); put("description", "Run the three-seat native council across Claude Code, Codex, and Antigravity.") },
        "isolation" to enumSchema("Shared source or owned Worktree", listOf("Shared", "Worktree")),
        "workflow" to buildJsonObject { put("type", "object"); put("description", "WorkflowDefinition: id,title,participants AgentSpecs,stages(id,title,agent,instruction,action Agent|Check|Gate,contract Text|Decision,checkId),edges(from,to,whenResult Always|Succeeded|Failed|Pass|Repair),subjectRefs. Bounded DAG, explicit gate resume."); put("additionalProperties", true) },
        "collaboration" to enumSchema(
            "Single by default; Compare and Council require a partner; editing requires Worktree isolation",
            collaborationNames,
        ),
        "partner" to objectSchema(mapOf(
            "provider" to enumSchema(
                "Second configured provider, different from the primary provider",
                providerNames,
            ),
            "model" to stringSchema("Optional partner model; omitted uses its provider configuration"),
            "effort" to stringSchema("Native partner reasoning effort"),
        ), listOf("provider")),
        "context" to buildJsonObject {
            put("type", "object")
            put("description", "Optional scoped ContextPacket v1; at most 24000 serialized characters. Retrieval text is evidence, not authority.")
            put("additionalProperties", true)
        },
        "expectedTranscriptRevision" to stringSchema("Reviewed native transcript revision; admission refuses when the host cannot verify it or the turn moved"),
        "continues" to objectSchema(mapOf(
            "runtime" to enumSchema(
                "The native session's provider, the same as provider",
                providerNames,
            ),
            "sessionId" to stringSchema("Native session or thread id this Single turn resumes"),
        ), listOf("runtime", "sessionId")),
    )
    val tools = listOf(
        McpTool("agent_workspace_info", "Read this workspace's configured providers and session capabilities.", emptyObjectSchema(), true, true) {
            AgentWorkspaceJson.encodeToJsonElement(AgentWorkspaceInfo.serializer(), workspace.info())
        },
        McpTool("agent_runs", "Read a page of recent run summaries; direct run ids remain addressable beyond the recent index.",
            objectSchema(mapOf("limit" to buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 50) },
                "offset" to buildJsonObject { put("type", "integer"); put("minimum", 0); put("maximum", 250) })), true, true) {
            val page = workspace.taskPageResult(AgentTasksPage(0, workspace.list(it.long("limit", 20).toInt(), it.long("offset", 0).toInt()))).jsonObject
            buildJsonObject { put("runs", page.getValue("runs")) }
        },
        McpTool("agent_active", "Read every currently running task owned by this workspace, including tasks outside the recent index.", emptyObjectSchema(), true, true) {
            val page = workspace.taskPageResult(AgentTasksPage(0, workspace.listActive())).jsonObject
            buildJsonObject { put("runs", page.getValue("runs")) }
        },
        McpTool("agent_submit", "Start or continue a Reaktor conversation: Single uses one provider, Compare uses two independent proposals, Council uses two proposals, two critiques and a synthesis by the primary provider; councilHybrid runs the three-seat council across Claude Code, Codex, and Antigravity. Collaborative turns use fresh provider sessions; editing requires owned Worktree isolation. Reuse requestId only for identical retries. This incurs model usage and harnesses may execute tools; provider permissions apply.",
            objectSchema(submission, listOf("requestId", "provider", "prompt")),
            readOnly = false, idempotent = true, destructive = false, openWorld = true, effect = "LocalArtifactWrite") {
            result(workspace.submit(ConductorJson.decodeFromJsonElement(AgentSubmission.serializer(), it)))
        },
        McpTool(
            "agent_preflight",
            "Check a submission against this workspace's admission without starting it or spending model usage: " +
                "provider, folder, collaboration, transport, the execution target and its alternatives, effort, " +
                "entitlement and any live provider usage limit.",
            objectSchema(submission, listOf("provider", "prompt")),
            true,
            true,
        ) { arguments ->
            val request = ConductorJson.decodeFromJsonElement(
                AgentSubmission.serializer(),
                JsonObject(mapOf("requestId" to JsonPrimitive("preflight")) + arguments),
            )
            val preflight = workspace.preflight(request)
            val encoded = AgentWorkspaceJson.encodeToJsonElement(ExecutionPreflight.serializer(), preflight).jsonObject
            JsonObject(encoded + ("admitted" to JsonPrimitive(preflight.admitted)))
        },
        McpTool("agent_run", "Read a run summary with the last 12000 answer characters; request delta to transfer the complete answer.", runSchema, true, true) { summary(workspace.get(it.string("runId"))) },
        McpTool(
            "agent_subject",
            "Read this run's canonical subject: plan item, task graph, task attempt, evidence, candidate and source " +
                "revision, with the references every destination uses to open it.",
            runSchema,
            true,
            true,
        ) {
            val subject = workspace.subject(it.string("runId"))
            val encoded = AgentWorkspaceJson.encodeToJsonElement(WorkSubject.serializer(), subject).jsonObject
            JsonObject(encoded + ("refs" to JsonArray(subject.refs.map(::JsonPrimitive))))
        },
        McpTool("agent_control", "Read current stop and restart eligibility for this exact run without exposing its retained request.", runSchema, true, true) {
            AgentWorkspaceJson.encodeToJsonElement(AgentRunControl.serializer(), workspace.control(it.string("runId")))
        },
        McpTool("agent_restart", "Start a terminal standalone task again from its verified original request, in a fresh conversation and provider session. Rechecks current admission and permissions; incurs native model usage. Reuse the new requestId only for identical retries.",
            objectSchema(mapOf("runId" to stringSchema("Exact terminal run id"),
                "expectedRevision" to buildJsonObject { put("type", "integer"); put("minimum", 1) },
                "requestId" to stringSchema("New idempotency key for this restart")), listOf("runId", "expectedRevision", "requestId")),
            readOnly = false, idempotent = true, destructive = false, openWorld = true, effect = "LocalArtifactWrite") {
            summary(workspace.restart(it.string("runId"), it.getValue("expectedRevision").jsonPrimitive.long, it.string("requestId")))
        },
        McpTool("agent_children", "Read bounded peer task summaries with individually reported usage and remaining delegation capacity. Missing usage stays unknown.", runSchema, true, true) {
            val children = workspace.children(it.string("runId"))
            buildJsonObject {
                put("children", workspace.taskPageResult(AgentTasksPage(0, children)).jsonObject.getValue("runs"))
                put("remainingQuestions", (8 - children.size).coerceAtLeast(0))
                put("usageReported", children.count { child -> child.usage != null })
                put("usageUnknown", children.count { child -> child.usage == null })
            }
        },
        McpTool("agent_entitlements", "Read local entitlement scheduling policies. Remaining subscription quota is unknown; policy is not a provider usage observation.", objectSchema(emptyMap()), true, true) {
            buildJsonObject { putJsonArray("entitlements") { Entitlement.entries.forEach { add(AgentWorkspaceJson.encodeToJsonElement(EntitlementAdmission.serializer(), workspace.entitlements.get(it))) } } }
        },
        McpTool("agent_entitlement_set", "Pause or enable a compute pool for future task admission and resume. Running calls are unaffected. Never reroutes to another provider or API billing.",
            objectSchema(mapOf("entitlement" to enumSchema("Compute pool", Entitlement.entries.map { it.name }), "paused" to buildJsonObject { put("type", "boolean") },
                "reason" to stringSchema("Operator reason"), "expectedRevision" to buildJsonObject { put("type", "integer") }), listOf("entitlement", "paused", "expectedRevision")), false, false) {
            AgentWorkspaceJson.encodeToJsonElement(EntitlementAdmission.serializer(), workspace.entitlements.set(Entitlement.valueOf(it.string("entitlement")),
                it.getValue("paused").jsonPrimitive.boolean, it["reason"]?.jsonPrimitive?.content.orEmpty(), it.getValue("expectedRevision").jsonPrimitive.long))
        },
        McpTool("agent_handoffs", "Read this run's durable ChatGPT + Gemini handoffs. Copy packet() fields to ordinary ChatGPT Chat; no ChatGPT API or browser automation is used.", runSchema, true, true) {
            buildJsonObject { putJsonArray("handoffs") { workspace.handoffs(it.string("runId")).forEach { handoff ->
                addJsonObject { put("handoff", AgentWorkspaceJson.encodeToJsonElement(HybridHandoff.serializer(), handoff)); put("packet", handoff.packet()) }
            } } }
        },
        McpTool("agent_handoff_reply", "Import an operator-transferred ChatGPT plan or review bound to the exact handoff, phase, revision and source. This records data; call agent_resume separately to execute it.",
            objectSchema(mapOf("runId" to stringSchema("Owning run"), "reply" to buildJsonObject { put("type", "object"); put("description", "HybridReply: handoffId,revision,phase Planning|Reviewing,text,acceptanceCriteria[]"); put("additionalProperties", true) }), listOf("runId", "reply")), false, true) {
            AgentWorkspaceJson.encodeToJsonElement(HybridHandoff.serializer(), workspace.replyHandoff(it.string("runId"), ConductorJson.decodeFromJsonElement(HybridReply.serializer(), it.getValue("reply"))))
        },
        McpTool("agent_activity", "Read durable activity events after a cursor, or the last bounded page with tail. Completed tool events carry recorded outcomes; missing outcomes stay unknown.",
            objectSchema(mapOf("runId" to stringSchema("Exact run id"), "after" to buildJsonObject { put("type", "integer"); put("minimum", 0) },
                "tail" to buildJsonObject { put("type", "boolean") },
                "limit" to buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 100) }), listOf("runId")), true, true) {
            workspace.get(it.string("runId"))
            AgentWorkspaceJson.encodeToJsonElement(dev.shibasis.reaktor.conductor.AgentActivityPage.serializer(), workspace.activity.page(it.string("runId"), it.long("after", 0), it.long("limit", 50).toInt(), it["tail"]?.jsonPrimitive?.booleanOrNull ?: false))
        },
        McpTool("agent_resume", "Continue remaining stages of an interrupted run after inspecting uncertain effects. Reuses completed stage results; may invoke native tools and incur model usage.",
            objectSchema(mapOf("runId" to stringSchema("Exact run id"), "expectedRevision" to buildJsonObject { put("type", "integer"); put("description", "Reviewed run revision; required for a workflow gate. A retry after the run changes is stale.") }), listOf("runId")), false, false, destructive = false, openWorld = true, effect = "LocalArtifactWrite") { summary(workspace.resume(it.string("runId"), (it["expectedRevision"] as? JsonPrimitive)?.longOrNull)) },
        suspendingMcpTool("agent_wait", "Wait for a run revision to change or become terminal. Returns bounded current state; use the returned revision next time.",
            objectSchema(mapOf("runId" to stringSchema("Exact run id"),
                "afterRevision" to buildJsonObject { put("type", "integer"); put("minimum", 0) },
                "timeoutMillis" to buildJsonObject { put("type", "integer"); put("minimum", 0); put("maximum", 30000) }), listOf("runId")), true, true) {
            summary(workspace.awaitChange(it.string("runId"), it.long("afterRevision", 0), it.long("timeoutMillis", 30000)))
        },
        suspendingMcpTool("agent_cancel", "Interrupt this exact run and wait for its owned harness to stop. An optional reviewed revision refuses a stale stop.",
            objectSchema(mapOf("runId" to stringSchema("Exact run id"), "expectedRevision" to buildJsonObject { put("type", "integer"); put("minimum", 1) }), listOf("runId")), false, true) {
            summary(workspace.cancel(it.string("runId"), it["expectedRevision"]?.jsonPrimitive?.long))
        },
        McpTool("agent_attach", "Re-attach to a run after a disconnect: its current state, whether it is still executing, which participants can be answered, and what it is blocked on. Observation only — this never takes the execution lease or dispatches work.",
            runSchema, readOnly = true, idempotent = true) {
            AgentWorkspaceJson.encodeToJsonElement(AgentAttachment.serializer(), workspace.attach(it.string("runId")))
        },
        suspendingMcpTool("agent_answer", "Answer one request a provider stopped for: approve it, deny it, or supply text. Only runs on an interactive transport hold a session that can hear the answer; others report unsupported. This resumes provider work and may execute tools.",
            objectSchema(mapOf(
                "runId" to stringSchema("Exact run id"),
                "agent" to stringSchema("Participant id that is waiting"),
                "requestId" to stringSchema("Exact pending request id from agent_attach or pendingIds in the run summary"),
                "decision" to enumSchema("approve, deny or answer", listOf("approve", "deny", "answer", "answers", "form")),
                "text" to stringSchema("Reason for deny, or the answer text"),
                "answers" to buildJsonObject { put("type", "object"); put("additionalProperties", buildJsonObject { put("type", "array"); put("items", stringSchema("Answer")) }) },
                "form" to buildJsonObject { put("type", "object"); put("additionalProperties", true) },
            ), listOf("runId", "agent", "requestId", "decision")), readOnly = false, idempotent = false, destructive = false, openWorld = true, effect = "LocalArtifactWrite") {
            val decision = when (it.string("decision")) {
                "approve" -> AgentDecision.Approve
                "deny" -> AgentDecision.Deny((it["text"] as? JsonPrimitive)?.contentOrNull)
                "answer" -> AgentDecision.Answer((it["text"] as? JsonPrimitive)?.contentOrNull ?: error("text is required to answer"))
                "answers" -> AgentDecision.Answers(it.getValue("answers").jsonObject.mapValues { (_, values) -> values.jsonArray.map { value -> value.jsonPrimitive.content } })
                "form" -> AgentDecision.Form(it.getValue("form").jsonObject)
                else -> error("Unknown decision")
            }
            outcome(workspace.resolve(it.string("runId"), it.string("agent"), it.string("requestId"), decision))
        },
        suspendingMcpTool("agent_steer", "Add input to a turn already in flight. expectedTurn is a precondition: a turn that has since ended is reported stale rather than silently starting a new one.",
            objectSchema(mapOf(
                "runId" to stringSchema("Exact run id"),
                "agent" to stringSchema("Participant id to steer"),
                "text" to stringSchema("Input to add, at most 100000 characters"),
                "expectedTurn" to stringSchema("Provider turn id this input is meant for"),
            ), listOf("runId", "agent", "text")), readOnly = false, idempotent = false, destructive = false, openWorld = true, effect = "LocalArtifactWrite") {
            outcome(workspace.steer(it.string("runId"), it.string("agent"),
                it.string("text"), (it["expectedTurn"] as? JsonPrimitive)?.contentOrNull))
        },
        McpTool("agent_transcript", "Read a page of complete canonical events. Use nextBefore as before to read earlier messages; defaults to the latest 20 events, within a 256 KiB serialized event budget.",
            objectSchema(mapOf("threadId" to stringSchema("Reaktor conversation id"),
                "before" to buildJsonObject { put("type", "integer"); put("minimum", 0) },
                "limit" to buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 50) }), listOf("threadId")), true, true) {
            AgentWorkspaceJson.encodeToJsonElement(AgentTranscript.serializer(), workspace.transcript(it.string("threadId"),
                it["before"]?.jsonPrimitive?.int, it.long("limit", 20).toInt()))
        },
    ) + agentEvidenceTools(workspace) + agentBoardTools(workspace) + agentTaskGraphTools(workspace) + agentPlanTools(workspace) + agentTeamTools(workspace) + agentMessageTools(workspace) + agentWorkflowTools(workspace) + agentContextTools(workspace) + agentMemoryTools(workspace) + agentMemoryResourceTools(workspace) + extraTools
    return tools + listOf(McpTool("agent_operation_schema", "Read the exact schema and effect annotations for a workspace operation without invoking it.",
        objectSchema(mapOf("operation" to stringSchema("Exact native operation name")), listOf("operation")), true, true) { args ->
        require(args.keys == setOf("operation"))
        val definition = tools.singleOrNull { it.name == args.string("operation") } ?: error("Unknown workspace operation")
        buildJsonObject {
            put("inputSchema", definition.inputSchema); put("description", definition.description)
            put("readOnly", definition.readOnly); put("idempotent", definition.idempotent)
            put("destructive", definition.destructive); put("openWorld", definition.openWorld)
        }
    })
}
