package dev.shibasis.reaktor.conductor.workspace.mcp

import dev.shibasis.reaktor.conductor.cli.GitWorktrees
import dev.shibasis.reaktor.conductor.workspace.AgentRunRecord
import dev.shibasis.reaktor.conductor.workspace.AgentWorkspace
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.BoardRefs
import dev.shibasis.reaktor.conductor.workspace.PlanApproval
import dev.shibasis.reaktor.conductor.workspace.PlanAttached
import dev.shibasis.reaktor.conductor.workspace.PlanBrief
import dev.shibasis.reaktor.conductor.workspace.PlanChange
import dev.shibasis.reaktor.conductor.workspace.PlanCouncilRecord
import dev.shibasis.reaktor.conductor.workspace.PlanLimits
import dev.shibasis.reaktor.conductor.workspace.PlanOp
import dev.shibasis.reaktor.conductor.workspace.PlanPatch
import dev.shibasis.reaktor.conductor.workspace.PlanRead
import dev.shibasis.reaktor.conductor.workspace.PlanRefusal
import dev.shibasis.reaktor.conductor.workspace.PlanRules
import dev.shibasis.reaktor.conductor.workspace.PlanStatus
import dev.shibasis.reaktor.conductor.workspace.PlanSummary
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.actor
import dev.shibasis.reaktor.conductor.workspace.agentPlanChunkTool
import dev.shibasis.reaktor.conductor.workspace.board.AgentWorkspaceJson
import dev.shibasis.reaktor.conductor.workspace.board.InternalWorkGraphApi
import dev.shibasis.reaktor.conductor.workspace.board.WorkspacePlans
import dev.shibasis.reaktor.conductor.workspace.kind
import dev.shibasis.reaktor.conductor.workspace.of
import dev.shibasis.reaktor.conductor.workspace.plan.PlanAnalysis
import dev.shibasis.reaktor.conductor.workspace.plan.PlanCandidate
import dev.shibasis.reaktor.conductor.workspace.plan.PlanClaims
import dev.shibasis.reaktor.conductor.workspace.plan.PlanNext
import dev.shibasis.reaktor.conductor.workspace.plan.PlanReadPage
import dev.shibasis.reaktor.conductor.workspace.plan.PlanReader
import dev.shibasis.reaktor.conductor.workspace.plan.PlanScheduleReport
import dev.shibasis.reaktor.conductor.workspace.plan.PlansApi
import dev.shibasis.reaktor.conductor.workspace.plan.toGraphShape
import dev.shibasis.reaktor.conductor.workspace.review.schema
import dev.shibasis.reaktor.conductor.workspace.same
import dev.shibasis.reaktor.conductor.workspace.service.AgentWorkspaceConnection
import dev.shibasis.reaktor.conductor.workspace.session
import dev.shibasis.reaktor.conductor.workspace.team.shape
import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.mcp.*
import dev.shibasis.reaktor.tooling.operation.jsonSchema
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private fun AgentWorkspace.documentPlan(plan: WorkPlan): WorkPlan {
    val path = plan.documentPath ?: return plan
    if (!PlanRules.validDocumentPath(path)) return plan.copy(documentText = null)
    val text = try {
        val root = Path.of(info().workspaceRoot).toRealPath()
        val plans = root.resolve("plans").toRealPath()
        val file = root.resolve(path).toRealPath()
        if (plans != root.resolve("plans") || !file.startsWith(plans) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ||
            Files.size(file) > 524_288
        ) {
            return plan.copy(documentText = null)
        }
        Files.newByteChannel(file, setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)).use { channel ->
            val buffer = ByteBuffer.allocate(524_289)
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) break
            }
            if (buffer.position() > 524_288) null else Charsets.UTF_8.newDecoder().decode(buffer.flip()).toString()
        }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
    return plan.copy(documentText = text)
}

@OptIn(InternalWorkGraphApi::class)
internal fun agentPlanTools(workspace: AgentWorkspace): List<McpTool> {
    fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    fun JsonObject.long(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
    fun JsonObject.only(vararg keys: String) = also { args ->
        (args.keys - keys.toSet()).takeIf { it.isNotEmpty() }?.let { error("Unknown arguments: ${it.joinToString()}") }
    }
    fun JsonObject.actor(): BoardActor? = get("by")?.let { AgentWorkspaceJson.decodeFromJsonElement(BoardActor.serializer(), it) }
    fun runForHangarRef(ref: String?): AgentRunRecord? {
        val id = ref?.takeIf { it.startsWith(BoardRefs.Hangar) }?.removePrefix(BoardRefs.Hangar)
            ?.takeIf { it.isNotBlank() && '/' !in it && '\\' !in it && ".." !in it } ?: return null
        return workspace.listActive().firstOrNull { it.id == id } ?: runCatching { workspace.get(id) }.getOrNull()
    }
    fun defaultSessionThread(by: BoardActor?): String? {
        val session = by?.session ?: return null
        val run = runForHangarRef(session)
        val threadId = run?.threadId?.takeIf(String::isNotBlank)
        if (threadId != null) {
            val canonical = BoardRefs.Hangar + threadId
            if (BoardRefs.pattern.matches(canonical)) return canonical
        }
        return session
    }
    fun resolveExistingThreadAlias(thread: String): String {
        if (workspace.plans.plan(thread) != null) return thread
        val run = runForHangarRef(thread) ?: return thread
        val threadId = run.threadId.takeIf { it.isNotBlank() && it != run.id } ?: return thread
        val canonical = BoardRefs.Hangar + threadId
        return if (BoardRefs.pattern.matches(canonical) && workspace.plans.plan(canonical) != null) canonical else thread
    }
    fun JsonObject.thread(by: BoardActor?): String = text("thread") ?: text("continuation")?.let(PlanReadPage::thread) ?: defaultSessionThread(by) ?: error("Name the thread: hangar:, claude:, codex: or agy: with its id")
    fun plan(value: WorkPlan, history: Boolean): JsonElement {
        val document = workspace.documentPlan(value)
        val encoded = AgentWorkspaceJson.encodeToJsonElement(WorkPlan.serializer(), if (history) document else document.copy(changes = emptyList()))
        return if (document.documentPath != null && document.documentText == null) JsonObject(encoded.jsonObject +
            ("documentError" to JsonPrimitive("Could not read ${document.documentPath}; check that it is a readable UTF-8 Markdown file under plans/ and at most 512 KB"))) else encoded
    }
    fun changes(values: List<PlanChange>) = AgentWorkspaceJson.encodeToJsonElement(ListSerializer(PlanChange.serializer()), values)
    val api = PlansApi()
    val by = "by" to PlanReader.serializer().descriptor.jsonSchema()
    fun withActor(schema: JsonObject): JsonObject = JsonObject(schema + mapOf(
        "properties" to JsonObject(schema.getValue("properties").jsonObject + by),
        "required" to JsonArray(((schema["required"] as? JsonArray).orEmpty() + JsonPrimitive("by")).distinct()),
    ))
    return listOf(
        agentPlanChunkTool(workspace, ::plan),
        McpTool("agent_plan_list", "List every thread's plan, newest first: its title, revision, items by status (Todo, Doing, Done, Dropped), seats and last writer.",
            api.list.request.descriptor.jsonSchema(), true, true) { args ->
            args.only("scope")
            val scope = args.text("scope")?.trim()?.lowercase()?.ifEmpty { "related" } ?: "related"
            require(scope in setOf("current", "related", "all")) { "scope must be current, related or all" }
            buildJsonObject {
                put("plans", AgentWorkspaceJson.encodeToJsonElement(ListSerializer(PlanSummary.serializer()), federatedPlanList(workspace, scope)))
            }
        },
        McpTool("agent_plan_read", "Read a thread's plan: the high-level design and running checklist its agent keeps, which people edit in Hangar. " +
            "Items carry a status, the items they wait on (after), the item they belong to (parent), links into Reaktor (refs) and the seat of an attached agent. " +
            "Pass since, the revision you last read, to get news and your scope. " + PlanBrief.News + " Follow continuation until complete is true. " +
            "A metadataFragment carries JSON text at its offset; concatenate it before decoding claims, ready, news and history. With history=true, changes are in plan.changes on the first page, or in metadata.history when too large. An item fragment uses the same protocol for one item.",
            api.read.request.descriptor.jsonSchema(), true, true) { args ->
            args.only("thread", "since", "history", "by", "budgetBytes", "frame", "continuation")
            val reader = args.actor()
            val identity = reader?.let(workspace::planIdentity)
            val cursor = args.text("continuation")?.let(PlanReadPage::selection)
            val since = args.long("since") ?: cursor?.since
            val targetThread = resolveExistingThreadAlias(args.thread(reader))
            val read = if (workspace.plans.plan(targetThread) != null) {
                workspace.plans.read(targetThread, since, reader)
            } else {
                federatedPlanRead(workspace, targetThread, since, reader) ?: workspace.plans.read(targetThread, since, reader)
            }
            val history = cursor?.history ?: (args["history"]?.jsonPrimitive?.booleanOrNull == true)
            val presence = workspace.presence.read(listOf(read.plan))
            val claims = PlanClaims.resolve(read.plan, presence, presence.observedAt)
            val ready = when {
                reader?.kind != BoardActorKind.Agent -> PlanAnalysis.ready(read.plan).take(8)
                identity?.agent == null -> emptyList()
                else -> listOfNotNull(workspace.nextPlan(read.plan.thread, reader).candidate)
            }
            if (since != null && since == read.plan.revision && read.news.isEmpty() && !history &&
                args.text("continuation") == null && args.text("frame") == null
            ) {
                val compactPlan = read.plan.copy(
                    items = emptyList(),
                    changes = emptyList(),
                    seats = emptyList(),
                    order = emptyList(),
                    documentText = null,
                    documentSections = emptyList(),
                    documentAmendments = emptyList(),
                )
                val compactReady = ready.map {
                    PlanReadPage.compactCandidate(AgentWorkspaceJson.encodeToJsonElement(PlanCandidate.serializer(), it))
                }
                return@McpTool buildJsonObject {
                    put("plan", AgentWorkspaceJson.encodeToJsonElement(WorkPlan.serializer(), compactPlan))
                    put("projection", if (reader?.kind == BoardActorKind.Agent) "agent-page" else "unchanged-delta")
                    put("unchanged", true)
                    put("total", read.plan.items.size)
                    put("omittedUnchangedItems", read.plan.items.size)
                    put("claims", buildJsonObject { putJsonObject("claims") {} })
                    put("ready", JsonArray(compactReady))
                    put("news", JsonArray(emptyList()))
                    put("since", since)
                    put("nextSince", read.plan.revision)
                    put("complete", true)
                    if (read.plan.documentPath != null) put("documentAvailable", true)
                }
            }
            val answer = buildJsonObject {
                val document = plan(read.plan, history)
                put("plan", document)
                document.jsonObject["documentError"]?.let { put("documentError", it) }
                put("claims", AgentWorkspaceJson.encodeToJsonElement(PlanClaims.serializer(), if (history) claims else claims.active()))
                put("ready", AgentWorkspaceJson.encodeToJsonElement(ListSerializer(PlanCandidate.serializer()), ready))
                if (since != null) { put("news", changes(read.news)); put("since", since) }
            }
            if (reader?.kind == BoardActorKind.Agent || args["budgetBytes"] != null || args["frame"] != null || args["continuation"] != null)
                PlanReadPage.answer(read.plan, identity ?: BoardActor(BoardActorKind.Person, "Reader"), answer,
                    args.text("frame"), args.text("continuation"), args.long("budgetBytes")?.toInt(), scoped = since != null, since = since, historyRequested = history)
            else JsonObject(answer + ("complete" to JsonPrimitive(true)))
        },
        McpTool("agent_plan_schedule", "Remaining item steps, critical path and slack, schedulable dependency width and unresolved blockers. No duration estimates.",
            withActor(api.schedule.request.descriptor.jsonSchema()), true, true) { args ->
            args.only("thread", "by", "budgetBytes", "frame", "continuation")
            val reader = args.actor() ?: error("by is required")
            val read = workspace.plans.read(args.thread(reader), reader = reader)
            val report = PlanAnalysis.report(read.plan)
            if (reader.kind == BoardActorKind.Agent || args["budgetBytes"] != null || args["frame"] != null || args["continuation"] != null)
                PlanReadPage.answer(read.plan, workspace.planIdentity(reader), frame = args.text("frame"), continuation = args.text("continuation"),
                    budgetBytes = args.long("budgetBytes")?.toInt(), scoped = true) { page ->
                    val ids = page.items.mapTo(HashSet()) { it.id }
                    val selected = report.copy(remaining = report.timings.count { it.item in ids },
                        ready = report.ready.filter { it.item.id in ids }, criticalPath = report.criticalPath.filter { it in ids },
                        timings = report.timings.filter { it.item in ids }, review = report.review.filter { it.item in ids })
                    val encoded = AgentWorkspaceJson.encodeToJsonElement(PlanScheduleReport.serializer(), selected).jsonObject
                    buildJsonObject { put("schedule", JsonObject(encoded + ("ready" to JsonArray(encoded.getValue("ready").jsonArray.map(PlanReadPage::compactCandidate))))) }
                }
            else AgentWorkspaceJson.encodeToJsonElement(PlanScheduleReport.serializer(), report)
        },
        suspendingMcpTool("agent_plan_next", "The next ready item ordered by inherited priority, work unblocked and age. Name thread and item to consider a specific handoff. take=true atomically claims an activity-renewed lease (LocalArtifactWrite mutation; read-only when take is false or omitted).",
            withActor(api.next.request.descriptor.jsonSchema()), readOnly = false, idempotent = false,
            isMutatingCall = { args -> args["take"]?.jsonPrimitive?.booleanOrNull == true && (args["continuation"] as? JsonPrimitive)?.contentOrNull == null }) { args ->
            args.only("thread", "agent", "seat", "by", "take", "item", "budgetBytes", "frame", "continuation")
            val actor = args.actor() ?: error("by is required")
            val requestedThread = (args.text("thread") ?: args.text("continuation")?.let(PlanReadPage::thread))?.let(::resolveExistingThreadAlias)
            val next = workspace.nextPlanAsync(requestedThread, actor, args.text("seat"), args.text("agent"),
                take = args["take"]?.jsonPrimitive?.booleanOrNull == true && args.text("continuation") == null, item = args.text("item"))
            val answer = AgentWorkspaceJson.encodeToJsonElement(PlanNext.serializer(), next).jsonObject
            val thread = requestedThread ?: next.candidate?.thread
            val current = thread?.let(workspace.plans::plan)
            if (current != null && (actor.kind == BoardActorKind.Agent || args["budgetBytes"] != null || args["frame"] != null || args["continuation"] != null))
                PlanReadPage.answer(current, workspace.planIdentity(actor), JsonObject(answer.mapValues { (key, value) -> if (key == "candidate") PlanReadPage.compactCandidate(value) else value }),
                    args.text("frame"), args.text("continuation"), args.long("budgetBytes")?.toInt())
            else answer
        },
        suspendingMcpTool("agent_plan_write", "Draw or change a thread's plan; the first write starts it and names it with title. " +
            "Pass base, the revision you read: an op on an item someone else changed after it is refused for that item only, and news lists their changes. " +
            "An attached agent passes its seat and stays inside its items. refs link Reaktor with file:, symbol:, module:, graph:, op:, flow:, task: or url:. " +
            "Maintain ONE living project overview in documentText (or linked documentPath under plans/) instead of creating ad-hoc summary .md files; " +
            "use headings with {#item-key} anchors, mermaid diagrams, and > [!IMPORTANT] callouts, explain any revision to human-written text in message, and log multi-agent Council/Trio/Duo decisions in recordCouncil. " +
            "The answer lists what applied, what was refused and why, and the new revision.",
            withActor(api.write.request.descriptor.jsonSchema()),
            readOnly = false, idempotent = false) { args ->
            args.only("thread", "title", "goal", "ops", "base", "seat", "message", "documentPath", "documentText", "acceptAmendment", "recordCouncil", "approval", "requestId", "limits", "by")
            val writer = args.actor() ?: error("by is required: who makes this change")
            val patch = PlanPatch(
                ops = AgentWorkspaceJson.decodeFromJsonElement(ListSerializer(PlanOp.serializer()), PlanJson.statuses(args["ops"] ?: JsonArray(emptyList()))),
                title = args.text("title"), goal = args.text("goal"), base = args.long("base"), seat = args.text("seat"), message = args.text("message"),
                documentPath = args.text("documentPath"), requestId = args.text("requestId"),
                documentText = args.text("documentText"), approval = args.text("approval")?.let(PlanApproval::valueOf),
                acceptAmendment = args.text("acceptAmendment"),
                recordCouncil = args["recordCouncil"]?.let { AgentWorkspaceJson.decodeFromJsonElement(PlanCouncilRecord.serializer(), it) },
                limits = args["limits"]?.let { AgentWorkspaceJson.decodeFromJsonElement(PlanLimits.serializer(), it) },
                limitFields = args["limits"]?.jsonObject?.keys,

            )
            val explicitThread = args.text("thread")
            if (explicitThread != null && explicitThread.startsWith(BoardRefs.Hangar) && workspace.plans.plan(explicitThread) == null) {
                val run = runForHangarRef(explicitThread)
                val threadId = run?.threadId?.takeIf { it.isNotBlank() && it != run.id }
                if (threadId != null && BoardRefs.pattern.matches(BoardRefs.Hangar + threadId)) {
                    throw IllegalArgumentException(
                        "Thread '$explicitThread' is a run id, not a conversation thread id. " +
                            "Use '${BoardRefs.Hangar}$threadId' instead (or omit thread to default to your active thread).",
                    )
                }
            }
            val applied = workspace.plans.writeAsync(args.thread(writer), patch, writer)
            buildJsonObject {
                put("thread", applied.plan.thread)
                put("revision", applied.plan.revision)
                put("applied", JsonArray(applied.plan.changes.lastOrNull()?.takeIf { it.revision == applied.plan.revision && it.by.same(writer) }?.summary.orEmpty().map(::JsonPrimitive)))
                put("refused", AgentWorkspaceJson.encodeToJsonElement(ListSerializer(PlanRefusal.serializer()), applied.refused))
                put("news", changes(applied.news))
                put("statuses", AgentWorkspaceJson.encodeToJsonElement(PlanSummary.serializer(), applied.plan.summary()).jsonObject.getValue("statuses"))
            }
        },
        suspendingMcpTool("agent_plan_attach", "Attach a gallery agent, an agent profile with its runtime, model, effort and instructions, to items of a plan. " +
            "Hangar starts a run of that agent whose brief names the plan, its items and its seat; the seat covers those items and everything under them.",
            withActor(api.attach.request.descriptor.jsonSchema()),
            readOnly = false, idempotent = false) { args ->
            args.only("thread", "items", "profile", "note", "by")
            val person = args.actor() ?: error("by is required")
            val items = (args["items"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
            AgentWorkspaceJson.encodeToJsonElement(PlanAttached.serializer(),
                workspace.attachPlan(args.thread(person), items, args.text("profile") ?: error("Choose a profile"), args.text("note").orEmpty(), person))
        },
        McpTool("agent_plan_shape", "Read plans as one reaktor-graph: a graph per plan with a child graph per component, a node per item wired to what it waits on and what it relates to, " +
            "and a node per Reaktor link (file, symbol, module, graph, operation, flow) it touches, naming the atlas call that explores it. Without threads it reads every plan.",
            api.shapeGraph.request.descriptor.jsonSchema(), true, true) { args ->
            args.only("threads", "by", "budgetBytes", "frame", "continuation")
            val reader = args.actor()
            val wanted = (args["threads"] as? JsonArray)?.map { it.jsonPrimitive.content }
            if (reader?.kind == BoardActorKind.Agent || args["budgetBytes"] != null || args["frame"] != null || args["continuation"] != null) {
                require(wanted == null || wanted.size == 1) { "Read one named plan at a time with bounded shape answers" }
                val thread = args.text("continuation")?.let(PlanReadPage::thread) ?: wanted?.singleOrNull() ?: reader?.session ?: error("Name one plan thread")
                val current = workspace.plans.read(thread, reader = reader).plan
                PlanReadPage.answer(current, reader?.let(workspace::planIdentity) ?: BoardActor(BoardActorKind.Person, "Reader"),
                    frame = args.text("frame"), continuation = args.text("continuation"), budgetBytes = args.long("budgetBytes")?.toInt(), scoped = true) { page ->
                    buildJsonObject { put("shape", AgentWorkspaceJson.encodeToJsonElement(GraphShape.serializer(), page.toGraphShape())) }
                }
            } else AgentWorkspaceJson.encodeToJsonElement(GraphShape.serializer(), workspace.plans.shape(wanted))
        },
        McpTool("agent_plan_archive", "Archive completed (Done) and closed (Dropped) leaf items from a thread's plan into plans/archive/ so large multi-wave plans stay compact.",
            withActor(api.archive.request.descriptor.jsonSchema()), readOnly = false, idempotent = true) { args ->
            args.only("thread", "by")
            val writer = args.actor() ?: error("by is required")
            val thread = args.thread(writer)
            val archived = workspace.plans.archive(thread, writer)
            buildJsonObject {
                put("thread", thread)
                put("archived", JsonArray(archived.map(::JsonPrimitive)))
                put("revision", workspace.plans.read(thread, reader = writer).plan.revision)
            }
        },
        McpTool("agent_taskgraph_archive", "Move every task graph that is not running, with its tasks, to the board's archive folder (board/archive). " +
            "Plans replace task graphs in Hangar; moving the files back restores a graph.",
            objectSchema(mapOf(by), listOf("by")), readOnly = false, idempotent = true) { args ->
            args.only("by")
            buildJsonObject { put("archived", JsonArray(workspace.board.archive(args.actor() ?: error("by is required")).map(::JsonPrimitive))) }
        },
    ) + agentIdentityTools(workspace)
}

internal object PlanJson {
    private val names = mapOf(
        "todo" to PlanStatus.Todo, "to do" to PlanStatus.Todo, "pending" to PlanStatus.Todo,
        "doing" to PlanStatus.Doing, "in progress" to PlanStatus.Doing, "in-progress" to PlanStatus.Doing, "in_progress" to PlanStatus.Doing, "started" to PlanStatus.Doing,
        "done" to PlanStatus.Done, "complete" to PlanStatus.Done, "completed" to PlanStatus.Done,
        "dropped" to PlanStatus.Dropped, "won't do" to PlanStatus.Dropped, "wont do" to PlanStatus.Dropped, "will not do" to PlanStatus.Dropped, "skipped" to PlanStatus.Dropped,
        "parked" to PlanStatus.Dropped, "deferred" to PlanStatus.Dropped,
    )

    fun statuses(ops: JsonElement): JsonElement = (ops as? JsonArray)?.let { array ->
        JsonArray(array.map { op ->
            val fields = op as? JsonObject ?: return@map op
            val status = (fields["status"] as? JsonPrimitive)?.contentOrNull ?: return@map op
            val named = names[status.trim().lowercase()] ?: return@map op
            JsonObject(fields + ("status" to JsonPrimitive(named.name)))
        })
    } ?: ops
}

private const val MaxAllScopeStores = 24

private data class SiblingPlanStore(
    val storeDir: Path,
    val branch: String?,
    val rootPath: String?,
)

private fun siblingPlanStores(workspace: AgentWorkspace, includeAll: Boolean): List<SiblingPlanStore> {
    val rootFile = File(workspace.info().workspaceRoot)
    val currentDataDir = runCatching { AgentWorkspaceConnection.defaultDirectory(rootFile).toAbsolutePath().normalize() }.getOrNull()
    val visited = HashSet<Path>()
    currentDataDir?.let { visited.add(it) }
    val stores = mutableListOf<SiblingPlanStore>()
    for (tree in GitWorktrees.federatedRoots(rootFile)) {
        val candidateDir = runCatching { AgentWorkspaceConnection.defaultDirectory(tree.root).toAbsolutePath().normalize() }.getOrNull() ?: continue
        if (!visited.add(candidateDir)) continue
        if (hasPlanStore(candidateDir)) {
            stores += SiblingPlanStore(candidateDir, tree.branch, tree.canonicalPath)
        }
    }
    if (includeAll) {
        val agentsHome = Path.of(System.getProperty("user.home"), ".reaktor", "agents")
        if (Files.isDirectory(agentsHome)) {
            runCatching {
                Files.list(agentsHome).use { stream ->
                    stream.iterator().forEachRemaining { dir ->
                        if (stores.size >= MaxAllScopeStores) return@forEachRemaining
                        val normalized = dir.toAbsolutePath().normalize()
                        if (Files.isDirectory(normalized) && visited.add(normalized) && hasPlanStore(normalized)) {
                            stores += SiblingPlanStore(normalized, branch = null, rootPath = null)
                        }
                    }
                }
            }
        }
    }
    return stores
}

private fun hasPlanStore(agentDir: Path): Boolean =
    Files.isDirectory(agentDir.resolve("workgraph")) || Files.isDirectory(agentDir.resolve("plans"))

@OptIn(InternalWorkGraphApi::class)
internal object FederatedPlanStoreCache {
    private const val MaxCachedStores = 64

    private data class StoreStamp(
        val dbMtime: FileTime?,
        val dbSize: Long,
        val walMtime: FileTime?,
        val walSize: Long,
        val plansDirMtime: FileTime?,
        val plansEntryCount: Int,
        val plansLatestMtime: FileTime?,
    )

    internal data class CachedStore(
        val summaries: List<PlanSummary>,
        val threadIds: Set<String>,
    )

    private data class CacheEntry(
        val stamp: StoreStamp,
        val store: CachedStore,
        val minLeaseExpiry: Long?,
    ) {
        fun valid(currentStamp: StoreStamp, nowMillis: Long): Boolean =
            stamp == currentStamp && (minLeaseExpiry == null || nowMillis < minLeaseExpiry)
    }

    private class DirGate(
        val lock: ReentrantLock = ReentrantLock(),
        var active: Int = 0,
    )

    private val cacheLock = Any()
    private val entries = object : LinkedHashMap<Path, CacheEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Path, CacheEntry>?): Boolean =
            size > MaxCachedStores
    }
    private val dirLocks = ConcurrentHashMap<Path, DirGate>()

    internal fun clear() {
        synchronized(cacheLock) { entries.clear() }
    }

    fun summaries(storeDir: Path): CachedStore {
        val normalized = storeDir.toAbsolutePath().normalize()
        AgentWorkspaceConnection.hosted(normalized)?.let { hosted ->
            runCatching { hosted.plans.list() }.getOrNull()?.let { return toCachedStore(it) }
        }
        val initialStamp = computeStamp(normalized)
        val initialNow = System.currentTimeMillis()
        synchronized(cacheLock) {
            entries[normalized]?.takeIf { it.valid(initialStamp, initialNow) }?.let { return it.store }
        }
        return withDirLock(normalized) {
            AgentWorkspaceConnection.hosted(normalized)?.let { hosted ->
                runCatching { hosted.plans.list() }.getOrNull()?.let { return@withDirLock toCachedStore(it) }
            }
            val currentStamp = computeStamp(normalized)
            val currentNow = System.currentTimeMillis()
            synchronized(cacheLock) {
                entries[normalized]?.takeIf { it.valid(currentStamp, currentNow) }?.let { return@withDirLock it.store }
            }
            val (loaded, minLeaseExpiry) = runCatching {
                WorkspacePlans(normalized.resolve("plans")).use { it.listUntilExpiry() }
            }.getOrNull() ?: return@withDirLock CachedStore(emptyList(), emptySet())
            val settledStamp = computeStamp(normalized)
            val store = toCachedStore(loaded)
            synchronized(cacheLock) {
                entries[normalized] = CacheEntry(settledStamp, store, minLeaseExpiry)
            }
            store
        }
    }

    fun readThread(storeDir: Path, thread: String, since: Long?, reader: BoardActor?): PlanRead? {
        val normalized = storeDir.toAbsolutePath().normalize()
        readHosted(normalized, thread, since, reader)?.onSuccess { return it }
        val initialStamp = computeStamp(normalized)
        val initialNow = System.currentTimeMillis()
        val initialCached = synchronized(cacheLock) {
            entries[normalized]?.takeIf { it.valid(initialStamp, initialNow) }?.store
        }
        if (initialCached != null && thread !in initialCached.threadIds) return null
        return withDirLock(normalized) {
            readHosted(normalized, thread, since, reader)?.onSuccess { return@withDirLock it }
            val currentStamp = computeStamp(normalized)
            val currentNow = System.currentTimeMillis()
            val currentCached = synchronized(cacheLock) {
                entries[normalized]?.takeIf { it.valid(currentStamp, currentNow) }?.store
            }
            if (currentCached != null && thread !in currentCached.threadIds) return@withDirLock null
            val outcome = runCatching {
                WorkspacePlans(normalized.resolve("plans")).use { plans ->
                    val listing = if (currentCached == null) plans.listUntilExpiry() else null
                    val read = if (plans.plan(thread) != null) plans.read(thread, since, reader) else null
                    listing to read
                }
            }.getOrNull() ?: return@withDirLock null
            outcome.first?.let { (loaded, minLeaseExpiry) ->
                val settledStamp = computeStamp(normalized)
                val store = toCachedStore(loaded)
                synchronized(cacheLock) {
                    entries[normalized] = CacheEntry(settledStamp, store, minLeaseExpiry)
                }
            }
            outcome.second
        }
    }

    private fun readHosted(normalized: Path, thread: String, since: Long?, reader: BoardActor?): Result<PlanRead?>? {
        val hosted = AgentWorkspaceConnection.hosted(normalized) ?: return null
        if (runCatching { hosted.plans.plan(thread) == null }.getOrDefault(false)) return Result.success(null)
        return runCatching {
            WorkspacePlans(normalized.resolve("plans"), workGraph = hosted.workGraph).use { plans ->
                if (plans.plan(thread) != null) plans.read(thread, since, reader) else null
            }
        }
    }

    private fun toCachedStore(summaries: List<PlanSummary>): CachedStore =
        CachedStore(summaries, summaries.mapTo(HashSet(summaries.size * 2 + 1)) { it.thread })

    private inline fun <T> withDirLock(dir: Path, block: () -> T): T {
        val gate = requireNotNull(dirLocks.compute(dir) { _, existing ->
            (existing ?: DirGate()).also { it.active++ }
        })
        try {
            return gate.lock.withLock(block)
        } finally {
            dirLocks.computeIfPresent(dir) { _, existing ->
                if (existing === gate && --existing.active == 0) null else existing
            }
        }
    }

    private fun computeStamp(storeDir: Path): StoreStamp {
        val workgraphDir = storeDir.resolve("workgraph")
        val db = fileStamp(workgraphDir.resolve("workspace.db"))
        val wal = fileStamp(workgraphDir.resolve("workspace.db-wal"))
        val plansDir = storeDir.resolve("plans")
        var plansDirMtime: FileTime? = null
        var plansEntryCount = 0
        var plansLatestMtime: FileTime? = null
        try {
            val dirAttrs = Files.readAttributes(plansDir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (dirAttrs.isDirectory) {
                plansDirMtime = dirAttrs.lastModifiedTime()
                Files.newDirectoryStream(plansDir).use { stream ->
                    for (entry in stream) {
                        plansEntryCount++
                        val mtime = runCatching {
                            Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS)
                        }.getOrNull() ?: continue
                        val currentLatest = plansLatestMtime
                        if (currentLatest == null || mtime > currentLatest) {
                            plansLatestMtime = mtime
                        }
                    }
                }
            }
        } catch (_: IOException) {
            // Directory absent or unreadable; stamp stays zeroed for plansDir.
        }
        return StoreStamp(
            dbMtime = db.first,
            dbSize = db.second,
            walMtime = wal.first,
            walSize = wal.second,
            plansDirMtime = plansDirMtime,
            plansEntryCount = plansEntryCount,
            plansLatestMtime = plansLatestMtime,
        )
    }

    private fun fileStamp(path: Path): Pair<FileTime?, Long> = try {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (attrs.isRegularFile) attrs.lastModifiedTime() to attrs.size() else null to -1L
    } catch (_: IOException) {
        null to -1L
    }
}

internal fun federatedPlanList(workspace: AgentWorkspace, scope: String): List<PlanSummary> {
    val rootFile = File(workspace.info().workspaceRoot)
    val rootPath = runCatching { rootFile.canonicalPath }.getOrDefault(rootFile.path)
    val currentBranch = GitWorktrees.worktreeOf(rootFile, rootPath)?.branch
    val local = workspace.plans.list().map { summary ->
        summary.copy(
            worktreeBranch = summary.worktreeBranch ?: currentBranch,
            worktreeRoot = summary.worktreeRoot ?: rootPath,
        )
    }
    if (scope == "current") return local
    val byThread = LinkedHashMap<String, Pair<Boolean, PlanSummary>>()
    local.forEach { byThread[it.thread] = true to it }
    for (store in siblingPlanStores(workspace, includeAll = scope == "all")) {
        val remote = FederatedPlanStoreCache.summaries(store.storeDir).summaries
        for (summary in remote) {
            val tagged = summary.copy(
                worktreeBranch = summary.worktreeBranch ?: store.branch,
                worktreeRoot = summary.worktreeRoot ?: store.rootPath,
            )
            val existing = byThread[tagged.thread]
            if (existing == null || prefersPlan(tagged, isCurrent = false, over = existing.second, overCurrent = existing.first)) {
                byThread[tagged.thread] = false to tagged
            }
        }
    }
    return byThread.values.map { it.second }.sortedByDescending { it.updatedAt }
}

private fun prefersPlan(candidate: PlanSummary, isCurrent: Boolean, over: PlanSummary, overCurrent: Boolean): Boolean = when {
    candidate.revision != over.revision -> candidate.revision > over.revision
    candidate.updatedAt != over.updatedAt -> candidate.updatedAt > over.updatedAt
    else -> isCurrent && !overCurrent
}

internal fun federatedPlanRead(workspace: AgentWorkspace, thread: String, since: Long?, reader: BoardActor?): PlanRead? {
    var best: PlanRead? = null
    for (store in siblingPlanStores(workspace, includeAll = false)) {
        val read = FederatedPlanStoreCache.readThread(store.storeDir, thread, since, reader) ?: continue
        val currentBest = best
        if (currentBest == null ||
            read.plan.revision > currentBest.plan.revision ||
            (read.plan.revision == currentBest.plan.revision && read.plan.updatedAt > currentBest.plan.updatedAt)
        ) {
            best = read
        }
    }
    return best
}
