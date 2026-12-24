package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.plan.PlanCommands
import dev.shibasis.reaktor.conductor.workspace.plan.PlanCompletionReview
import dev.shibasis.reaktor.conductor.workspace.plan.PlanIdentity
import dev.shibasis.reaktor.conductor.workspace.plan.PlanLease
import dev.shibasis.reaktor.conductor.workspace.plan.PlanPeople
import dev.shibasis.reaktor.conductor.workspace.plan.PlanSchedule
import dev.shibasis.reaktor.conductor.workspace.taskgraph.BoardText
import dev.shibasis.reaktor.work.graph.Playbook
import dev.shibasis.reaktor.work.graph.planStep
import dev.shibasis.reaktor.work.graph.planTemplate
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanStatus")
enum class PlanStatus(val label: String) { Todo("To do"), Doing("In progress"), Done("Done"), Dropped("Won't do") }

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanPriority")
enum class PlanPriority { Low, Normal, High, Urgent }

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanApproval")
enum class PlanApproval { Draft, Pending, Approved, ChangesRequested }

@Serializable(with = PlanKindSerializer::class)
enum class PlanKind(val label: String, val words: Set<String>) {
    Component("Component", setOf("area", "module", "service", "screen", "system", "subsystem", "layer", "part")),
    Task("Task", setOf("step", "todo", "work", "change")),
    Check("Check", setOf("test", "tests", "flow", "verify", "verification", "proof")),
    Decision("Decision", setOf("question", "choice", "decide", "open question"));

    companion object {
        fun of(word: String): PlanKind = word.trim().lowercase().let { said -> entries.firstOrNull { it.name.lowercase() == said || said in it.words } ?: Task }
    }
}

object PlanKindSerializer : KSerializer<PlanKind> {
    override val descriptor = PrimitiveSerialDescriptor("dev.shibasis.reaktor.conductor.workspace.PlanKind", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: PlanKind) = encoder.encodeString(value.name)
    override fun deserialize(decoder: Decoder): PlanKind = PlanKind.of(decoder.decodeString())
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanRelation")
data class PlanRelation(val to: String, val label: String)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanPoint")
data class PlanPoint(val x: Double, val y: Double)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanPreview")
data class PlanPreview(val url: String, val title: String = "")

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanCompletionReport")
data class PlanCompletionReport(val summary: String, val files: List<String> = emptyList())

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanCompletion")
data class PlanCompletion(val summary: String, val files: List<String>, val by: BoardActor, val at: Long)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanItem")
data class PlanItem(
    val id: String,
    val title: String,
    val detail: String = "",
    val status: PlanStatus = PlanStatus.Todo,
    val parent: String? = null,
    val after: List<String> = emptyList(),
    val refs: List<String> = emptyList(),
    val seat: String? = null,
    val at: PlanPoint? = null,
    val revision: Long = 0,
    val by: BoardActor? = null,
    val changedAt: Long = 0,
    val kind: PlanKind = PlanKind.Task,
    val relations: List<PlanRelation> = emptyList(),
    val priority: PlanPriority = PlanPriority.Normal,
    val reason: String = "",
    val replacement: String? = null,
    val createdAt: Long = 0,
    val lease: PlanLease? = null,
    val previews: List<PlanPreview> = emptyList(),
    val completion: PlanCompletion? = null,
    val workLogs: List<PlanWorkLog> = emptyList(),
    val effort: Double? = null,
    val startDate: String? = null,
    val dueDate: String? = null,
)

/** An authoritative task claim interval; the end is exclusive. Contains no transcript content. */
@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanWorkLog")
data class PlanWorkLog(val session: String, val startedAt: Long, val endedAt: Long)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanSeat")
data class PlanSeat(
    val id: String,
    val profile: String,
    val items: List<String>,
    val by: BoardActor,
    val at: Long,
    val run: String? = null,
    val session: String? = null,
    val agent: String? = null,
    val retired: PlanSeatRetirement? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanSeatRetirement")
data class PlanSeatRetirement(val by: BoardActor, val at: Long, val reason: String)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanChange")
data class PlanChange(val revision: Long, val at: Long, val by: BoardActor, val summary: List<String>, val requestId: String? = null)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanLimits")
data class PlanLimits(val doingPerHolder: Int = 5, val readBytes: Int = 65_536, val maxReadBytes: Int = 262_144)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.WorkPlan")
data class WorkPlan(
    val thread: String,
    val title: String,
    val goal: String = "",
    val items: List<PlanItem> = emptyList(),
    val seats: List<PlanSeat> = emptyList(),
    val revision: Long = 0,
    val next: Int = 1,
    val createdBy: BoardActor,
    val createdAt: Long,
    val updatedAt: Long,
    val changes: List<PlanChange> = emptyList(),
    val documentPath: String? = null,
    val limits: PlanLimits = PlanLimits(),
    val order: List<String> = emptyList(),
    val documentText: String? = null,
    val approval: PlanApproval = PlanApproval.Draft,
    val approvalRevision: Long? = null,
    val approvalChangedRevision: Long? = null,
    val documentSections: List<PlanSectionAuthor> = emptyList(),
    val documentAmendments: List<PlanHumanAmendment> = emptyList(),
    val councilRecords: List<PlanCouncilRecord> = emptyList(),
) {
    private val tree by lazy { PlanTree(items) }

    /** Plan projection and execution share the same named steps, hierarchy and prerequisites. */
    fun template(): Playbook = planTemplate(title, items.map { planStep(it.id, it.kind, it.parent, it.after) })

    fun item(id: String): PlanItem? = tree.items[id]

    fun seat(id: String): PlanSeat? = seats.firstOrNull { it.id == id && it.retired == null }

    fun under(id: String): Set<String> {
        val found = linkedSetOf<String>()
        val queue = ArrayDeque(listOf(id))
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            if (found.add(next)) tree.children[next].orEmpty().forEach { queue.addLast(it.id) }
        }
        return found
    }

    fun parts(id: String): List<PlanItem> = tree.children[id].orEmpty()

    fun leaves(): List<PlanItem> = items.filter { it.id !in tree.parents }

    fun ready(): List<PlanItem> = PlanSchedule.ready(this).map { it.item }

    fun components(): List<PlanItem> = items.filter { it.kind == PlanKind.Component || it.id in tree.parents }

    fun state(id: String): PlanStatus {
        val item = item(id) ?: return PlanStatus.Todo
        val parents = tree.parents
        if (item.status == PlanStatus.Dropped || id !in parents) return item.status
        val open = under(id).minus(id).mapNotNull(::item).filter { it.id !in parents && it.status != PlanStatus.Dropped }
        return when {
            item.status == PlanStatus.Done || open.isNotEmpty() && open.all { it.status == PlanStatus.Done } -> PlanStatus.Done
            open.isEmpty() -> PlanStatus.Dropped
            open.any { it.status != PlanStatus.Todo } || item.status == PlanStatus.Doing -> PlanStatus.Doing
            else -> PlanStatus.Todo
        }
    }

    fun news(since: Long, reader: BoardActor?): List<PlanChange> = changes.filter { it.revision > since && !it.by.same(reader) }

    fun summary(): PlanSummary = leaves().let { work ->
        PlanSummary(thread, title, revision, items.size,
            PlanStatus.entries.associateWith { status -> work.count { it.status == status } }.filterValues { it > 0 },
            seats.count { it.retired == null }, updatedAt, changes.lastOrNull()?.by, components().size)
    }
}

private class PlanTree(all: List<PlanItem>) {
    val items: Map<String, PlanItem> = HashMap<String, PlanItem>().also { byId -> all.forEach { item -> byId.getOrPut(item.id) { item } } }
    val children: Map<String?, List<PlanItem>> = all.groupBy { it.parent }
    val parents: Set<String> = all.mapNotNullTo(HashSet()) { it.parent }
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanSummary")
data class PlanSummary(
    val thread: String,
    val title: String,
    val revision: Long,
    val items: Int,
    val statuses: Map<PlanStatus, Int>,
    val seats: Int,
    val updatedAt: Long,
    val by: BoardActor? = null,
    val components: Int = 0,
    val worktreeBranch: String? = null,
    val worktreeRoot: String? = null,
) {
    fun count(status: PlanStatus) = statuses[status] ?: 0
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanOp")
sealed interface PlanOp {
    @Serializable @SerialName("add")
    data class Add(
        val title: String,
        val key: String? = null,
        val detail: String = "",
        val status: PlanStatus = PlanStatus.Todo,
        val parent: String? = null,
        val after: List<String> = emptyList(),
        val refs: List<String> = emptyList(),
        val at: PlanPoint? = null,
        val kind: PlanKind = PlanKind.Task,
        val priority: PlanPriority = PlanPriority.Normal,
        val reason: String = "",
        val replacement: String? = null,
        val previews: List<PlanPreview> = emptyList(),
        val effort: Double? = null,
        val startDate: String? = null,
        val dueDate: String? = null,
    ) : PlanOp

    @Serializable @SerialName("update")
    data class Update(
        val item: String,
        val title: String? = null,
        val detail: String? = null,
        val parent: String? = null,
        val root: Boolean = false,
        val refs: List<String>? = null,
        val at: PlanPoint? = null,
        val kind: PlanKind? = null,
        val priority: PlanPriority? = null,
        val reason: String? = null,
        val replacement: String? = null,
        val previews: List<PlanPreview>? = null,
        val effort: Double? = null,
        val startDate: String? = null,
        val dueDate: String? = null,
        val clearEffort: Boolean = false,
        val clearStartDate: Boolean = false,
        val clearDueDate: Boolean = false,
        val orderBefore: String? = null,
        val orderLast: Boolean = false,
    ) : PlanOp

    @Serializable @SerialName("status")
    data class Status(
        val item: String,
        val status: PlanStatus,
        val reason: String? = null,
        val replacement: String? = null,
        val result: PlanCompletionReport? = null,
    ) : PlanOp

    @Serializable @SerialName("connect")
    data class Connect(val from: String, val to: String) : PlanOp

    @Serializable @SerialName("disconnect")
    data class Disconnect(val from: String, val to: String) : PlanOp

    @Serializable @SerialName("relate")
    data class Relate(val from: String, val to: String, val label: String) : PlanOp

    @Serializable @SerialName("unrelate")
    data class Unrelate(val from: String, val to: String) : PlanOp

    @Serializable @SerialName("retire-seat")
    data class RetireSeat(val seat: String, val reason: String) : PlanOp

    @Serializable @SerialName("remove")
    data class Remove(val item: String) : PlanOp
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanPatch")
data class PlanPatch(
    val ops: List<PlanOp> = emptyList(),
    val title: String? = null,
    val goal: String? = null,
    val base: Long? = null,
    val seat: String? = null,
    val message: String? = null,
    val documentPath: String? = null,
    val requestId: String? = null,
    val limits: PlanLimits? = null,
    val limitFields: Set<String>? = null,
    val documentText: String? = null,
    val approval: PlanApproval? = null,
    val acceptAmendment: String? = null,
    val recordCouncil: PlanCouncilRecord? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanRefusal")
data class PlanRefusal(val op: Int, val item: String? = null, val reason: String)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanApplied")
data class PlanApplied(
    val plan: WorkPlan,
    val refused: List<PlanRefusal> = emptyList(),
    val news: List<PlanChange> = emptyList(),
    @OptIn(ExperimentalSerializationApi::class) @EncodeDefault(EncodeDefault.Mode.NEVER)
    val completionReview: PlanCompletionReview? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanRead")
data class PlanRead(val plan: WorkPlan, val news: List<PlanChange> = emptyList())

object PlanBrief {
    const val Ops = "ops such as {type: \"add\", key: \"store\", kind: \"Component\", title: \"Plan store\", refs: [\"module:reaktor-conductor\", \"symbol:WorkspacePlans\"]}, " +
        "{type: \"add\", key: \"relations\", title, detail, parent: \"store\", after: [\"model\"], refs: [\"file:path\", \"graph:Name\", \"op:plan.write\", \"flow:F-AGENT-58\"]}, " +
        "{type: \"relate\", from: \"api\", to: \"store\", label: \"writes\"}, {type: \"status\", item, status: \"Doing\" | \"Done\" | \"Dropped\"}, " +
        "{type: \"update\", item, title, detail, previews: [{url, title}], kind, parent, refs, priority: \"Low\" | \"Normal\" | \"High\" | \"Urgent\"} and {type: \"connect\", from, to}, where to waits on from. " +
        "detail is the shared Markdown note (up to 64000 characters): keep the most important human message here. Results uses previews: a list of up to 20 HTTP/HTTPS image URLs (screenshots, diagrams, PNG, JPEG, WebP or SVG), with optional titles. Point to image content, never a website or HTML page. Empty previews clears them; omit it to keep them. The task sidebar shows only decoded images in a scrolling gallery; non-image content is skipped. Task Logs uses the authenticated run association or owner-recorded claim windows; do not copy full transcripts into the note."

    const val Design = "Draw a detailed high-level design, not a to-do list: a Component item for each area the change touches, named after its module, graph, service or screen; " +
        "under each one (parent) the tasks that change it, a Check item for each test or flow that proves it and a Decision item for each choice the owner has to make; " +
        "relate components by what passes between them (calls, reads, writes, renders, serves); use after for what has to finish first; " +
        "and give every item refs to the files, symbols, modules, graphs, operations and flows it touches, found with atlas_query rather than guessed. " +
        "A real change has 3 to 8 components and 15 to 60 items."

    const val News = "When newsGap is true, some changes are no longer retained; read the changedItems frames to recover their current state. When newsTruncated is true, read again with since=newsSince before advancing to the plan revision. Follow continuation and reassemble metadataFragment first."

    const val Upkeep = "Keep it current while you work: take eligible work with plan.next (take=true, with thread and item for a named handoff) before editing, and mark it Done or Dropped when it ends, since a component's status follows its parts; " +
        "Keep detail current with the most important human outcome. When marking Done, include result {summary, files} if useful to explain work performed outside change.apply. " +
        "Add the parts, checks and decisions you discover, and move refs when the work moves. An item another agent has Doing is theirs until they let it go; " +
        "pass message with a write to tell the others on the plan something, and it reaches them at their next step. Choose the highest-priority ready item first: Urgent, High, Normal, then Low. Preserve planned history: close superseded items as Dropped with a nonblank reason and optional replacement item id; do not remove them."

    const val Document = "Every DAG MUST have ONE living, forward-looking interactive plan document on the thread using documentText (or linked documentPath under plans/) instead of scattering summary .md files in chat windows. " +
        "Capture the plan, vision, and intent at the start and continuously update it as work progresses — never just a changelog of completed work. " +
        "Format cleanly like an interactive paper with ## headings, optional {#item-key} anchors matching DAG items, ```mermaid diagrams, verified results/outcomes, ==highlights==, and > [!IMPORTANT] callouts. " +
        "Both humans and collaborating agents co-edit this plan: whenever you revise a human-written section to improve or correct it, pass a concise explanation in message so the change is recorded at the end of the plan. " +
        "When agents run a Council, Trio, or Duo deliberation to decide on a solution, record the ruling via recordCouncil so multi-agent decisions appear at the end of the plan. " +
        "For file-backed plans under plans/, you may also declare reaktor_graph frontmatter (ports and requires relations) to preview and apply DAG imports."

    fun thread(thread: String): String =
        "Reaktor keeps a plan for this thread: the high-level design the owner watches and edits in Hangar as a DAG, a Kanban and a reaktor-graph joined to the code atlas, " +
            "and your running checklist. Draw it before your first change with the reaktor kernel tool: {operation: \"plan.write\", arguments: " +
            "{thread: \"$thread\", title: \"the request in a few words\", ops: [...]}} with $Ops. $Design $Upkeep Pass base, the plan revision you last read. " +
            "$Document " +
            "Place tasks on the existing system HLD with graph: references to canonical node or scope IDs, or op: references to declared operations. " +
            "Between steps read {operation: \"plan.read\", arguments: {thread: \"$thread\", since: <that revision>}}: news lists what the owner or other agents changed; follow it. $News"

    fun seat(plan: WorkPlan, seat: PlanSeat, agent: String, note: String): String = buildString {
        appendLine("You are $agent, attached to part of the plan “${plan.title}” (thread ${plan.thread}) as seat ${seat.id}.")
        if (plan.goal.isNotBlank()) appendLine("Goal: ${plan.goal}")
        plan.documentPath?.let { appendLine("Plan document: $it. Heading anchors match DAG item keys.") }
        appendLine("Plan revision: ${plan.revision}. Your items, with everything under them:")
        val covered = seat.items.flatMapTo(HashSet()) { plan.under(it) }
        plan.items.filter { it.id in covered }.forEach { item ->
            appendLine("- ${item.id} “${item.title}” (${item.kind}, ${plan.state(item.id)}, ${item.priority})")
            if (item.detail.isNotBlank()) { appendLine("Note (shared Markdown context):"); appendLine(item.detail) }
            item.previews.forEach { preview -> appendLine("Results media: ${preview.title.takeIf(String::isNotBlank)?.let { "$it — " }.orEmpty()}${preview.url}") }
            item.parent?.let { appendLine("Parent: $it") }
            if (item.after.isNotEmpty()) appendLine("Waits on: " + item.after.joinToString { id -> "$id (${plan.item(id)?.let { plan.state(it.id) } ?: "Unknown"})" })
            if (item.refs.isNotEmpty()) appendLine("Refs: " + item.refs.joinToString())
        }
        val ready = plan.ready().filter { it.id in covered }
        if (ready.isNotEmpty()) appendLine("Ready, highest priority first: " + ready.joinToString { "${it.id} (${it.priority})" })
        if (note.isNotBlank()) appendLine(note.trim())
        append("Work through your items in dependency order. The items above are your starting brief; do not fetch the whole plan to begin. ")
        append("For news use the reaktor kernel tool {operation: \"plan.read\", arguments: {thread: \"${plan.thread}\", since: ${plan.revision}}} and inspect news. $News ")
        append("Change it with {operation: \"plan.write\", arguments: {thread: \"${plan.thread}\", seat: \"${seat.id}\", base: <revision you read>, ops: [...]}} using $Ops. ")
        append("Break your items into the components, tasks, checks and decisions you find, relate them, and give each refs found with atlas_query. $Upkeep ")
        append("People and other agents own the rest of the plan; only after reading all news, update since to the revision each read returns. Stay inside your items. ")
        append(
            "For Hangar UI work, run ./gradlew :reaktorDesktop:hangarFlows " +
                "-Dhangar.flows=<ids> -x :exportBuildModel -x :reaktorDesktop:test. ",
        )
        append("Receipts are under build/hangar-shards in the desktop Gradle project. A filtered :reaktorDesktop:test run does not run Hangar flows.")
    }
}

fun BoardActor.same(other: BoardActor?): Boolean = other != null && kind == other.kind && when {
    principal != null -> principal == other.principal
    other.principal != null -> name == other.name
    agent != null && other.agent != null -> agent == other.agent
    session != null || other.session != null -> session == other.session
    else -> name == other.name
}

val PlanItem.holder: BoardActor? get() = if (status == PlanStatus.Doing) lease?.by ?: by else null

fun PlanSeat.heldBy(actor: BoardActor): Boolean = when {
    retired != null -> false
    agent != null && actor.agent != null -> agent == actor.agent
    else -> session != null && session == actor.session
}

object PlanRules {
    private fun holders(items: Map<String, PlanItem>): Map<String, List<String>> {
        val parents = items.values.mapNotNullTo(HashSet()) { it.parent }
        fun identity(value: BoardActor): String? = PlanIdentity.agent(value) ?: value.session?.takeIf { value.kind == BoardActorKind.Agent }
        val paired = items.values.mapNotNull { item ->
            val named = item.lease?.by?.let(PlanPeople::statedName) ?: PlanPeople.assignee(item, items)
            val session = item.lease?.by?.let(::identity)
            if (named == null || session == null) null else session to named
        }.groupBy({ it.first }, { it.second }).mapNotNull { (session, names) -> names.distinct().singleOrNull()?.let { session to it } }.toMap()
        fun actor(value: BoardActor): String = PlanPeople.statedName(value)?.let { "agent:$it" } ?: identity(value)?.let { paired[it]?.let { name -> "agent:$name" } ?: it }
            ?: "${value.kind}:${value.principal ?: value.name}"
        return items.values.filter { it.status == PlanStatus.Doing && it.kind != PlanKind.Component && it.id !in parents }
            .mapNotNull { item ->
                (item.lease?.by?.let(::actor)
                    ?: PlanPeople.assignee(item, items)?.let { "agent:$it" }
                    ?: item.by?.let(::actor))?.let { it to item.id }
            }.groupBy({ it.first }, { it.second })
    }

    private fun doingLimit(before: Map<String, List<String>>, after: Map<String, List<String>>, limit: Int, items: Collection<PlanItem>) {
        after.forEach { (holder, leaves) ->
            require(leaves.size <= limit || leaves.size <= before[holder].orEmpty().size) {
                val name = items.asSequence().mapNotNull { it.lease?.by ?: it.by }.firstOrNull {
                    holder == "${it.kind}:${it.principal ?: it.name}"
                }?.name ?: holder
                "$name has at most $limit Doing leaves per plan and holds ${leaves.joinToString()}; finish or release one in an earlier op or with plan.write before starting another item"
            }
        }
    }

    const val MaxOps = 100
    const val MaxImportOps = 2_000
    const val MaxChanges = 200
    const val MaxRefs = 20
    const val MaxRelations = 20
    const val MaxNote = 64_000
    const val MaxPreviews = 20
    const val MaxResultFiles = 20
    const val MaxResultSummary = 1_000
    const val MaxResultPath = 500
    val Key = Regex("[a-z][a-z0-9-]{0,39}")
    val Ref = Regex("(file|symbol|module|graph|op|flow|task|url|person|agent|unit|source|skill):\\S.{0,299}")

    fun validDocumentPath(path: String): Boolean =
        path.length <= 500 && path.startsWith("plans/") && path.endsWith(".md") &&
            path.none { it.isISOControl() || it in "\\:#" } &&
            path.split('/').all { it.isNotBlank() && it == it.trim() && it != "." && it != ".." }

    fun start(thread: String, patch: PlanPatch, by: BoardActor, now: Long): WorkPlan {
        require(BoardRefs.pattern.matches(thread)) { "$thread is not a thread: use hangar:, claude:, codex: or agy: with its id" }
        require(by.kind == BoardActorKind.Person || by.session == null || by.session == thread || thread.startsWith(BoardRefs.Hangar)) {
            "An agent starts a plan for its own thread only; read $thread's plan with plan.read or ask a person to attach you to it"
        }
        val title = BoardText.title(patch.title ?: (patch.ops.firstOrNull() as? PlanOp.Add)?.title ?: error("Name the plan with title"))
        return WorkPlan(thread, title, createdBy = by, createdAt = now, updatedAt = now)
    }

    fun apply(plan: WorkPlan, patch: PlanPatch, by: BoardActor, now: Long): PlanApplied = PlanCommands.preview(plan, patch, by, now)

    internal enum class Write(val maxOps: Int, val limit: String) {
        Patch(MaxOps, "A patch has at most $MaxOps ops; send the rest in another patch"),
        Declaration(MaxImportOps, "A declaration has at most $MaxImportOps operations"),
    }

    internal fun evaluate(
        plan: WorkPlan,
        patch: PlanPatch,
        by: BoardActor,
        now: Long,
        commands: PlanCommands,
        mode: Write,
    ): PlanApplied = PlanEvaluationContext(plan, patch, by, now, commands, mode).evaluate()

    private class PlanEvaluationContext(
        val plan: WorkPlan,
        val patch: PlanPatch,
        val by: BoardActor,
        val now: Long,
        val commands: PlanCommands,
        val mode: Write,
    ) {
        val revision = plan.revision + 1
        val items = LinkedHashMap(plan.items.associateBy { it.id })
        val refused = mutableListOf<PlanRefusal>()
        val summary = mutableListOf<String>()
        var next = plan.next
        var seats = plan.seats
        var order = plan.order
        val threadAgent = by.kind == BoardActorKind.Agent && by.session == plan.thread
        var claimed: PlanSeat? = null
        var seatedItems: Set<String> = emptySet()

        fun evaluate(): PlanApplied {
            require(patch.ops.size <= mode.maxOps) { mode.limit }
            val requestId = PlanFieldValidator.validateRequestId(patch.requestId)
            if (requestId != null && commands.received(requestId)) {
                return PlanApplied(plan, emptyList(), plan.news(patch.base ?: plan.revision, by))
            }
            if (mode == Write.Declaration) {
                require(patch.base == plan.revision) { "Read the current plan revision before importing" }
            }
            claimed = claimSeat()
            seatedItems = claimed?.items.orEmpty().flatMapTo(HashSet()) { root -> plan.under(root) }
            val metadataApplier = PlanMetadataApplier(this)
            val limits = metadataApplier.resolveLimits()
            applyOperations(limits)
            require(limits == plan.limits || holders(items).values.all { it.size <= limits.doingPerHolder }) {
                "The configured Doing limit is below the work still held; finish or release work first"
            }
            return metadataApplier.buildAppliedPlan(limits, requestId)
        }

        private fun claimSeat(): PlanSeat? = patch.seat?.let { id ->
            val seat = plan.seat(id) ?: error("$id is not a seat on this plan")
            val canClaim = by.kind == BoardActorKind.Person ||
                (seat.session == null && seat.agent == null) ||
                seat.heldBy(by)
            require(canClaim) { "$id belongs to ${seat.session ?: seat.agent}" }
            if (seat.session == null && by.session != null) {
                seats = seats.map { if (it.id == id) it.copy(session = by.session, agent = by.agent) else it }
            }
            seat
        }

        private fun applyOperations(limits: PlanLimits) {
            val opApplier = PlanOpApplier(this)
            patch.ops.forEachIndexed { index, op ->
                val snapshot = OperationSnapshot(LinkedHashMap(items), next, seats, order)
                val counts = holders(items)
                runCatching {
                    val line = opApplier.applyOp(op, snapshot.order)
                    val (actual, text) = commands.operation(snapshot.items.values, items.values, line) { projected ->
                        doingLimit(counts, holders(projected.associateBy { it.id }), limits.doingPerHolder, projected)
                    }
                    items.clear()
                    actual.forEach { items[it.id] = it }
                    text
                }.onSuccess { line -> line?.let(summary::add) }
                    .onFailure { failure ->
                        restore(snapshot)
                        refused += PlanRefusal(index, op.target, failure.message ?: "Refused")
                    }
            }
        }

        private fun restore(snapshot: OperationSnapshot) {
            items.clear()
            items.putAll(snapshot.items)
            next = snapshot.next
            seats = snapshot.seats
            order = snapshot.order
        }

        fun nextGeneratedId(): String =
            generateSequence(next) { it + 1 }
                .map { "p$it" }
                .first { it !in items }
                .also { next = it.removePrefix("p").toInt() + 1 }

        fun ownedBy(id: String): PlanSeat? {
            var current = items[id]
            val seen = HashSet<String>()
            while (current != null && seen.add(current.id)) {
                val seatId = current.seat
                val activeSeat = seatId?.let { target ->
                    seats.firstOrNull { it.id == target && it.retired == null }
                }
                if (activeSeat != null) return activeSeat
                current = current.parent?.let(items::get)
            }
            return null
        }

        fun allowed(id: String, reviewingStatus: Boolean = false): String? {
            if (by.kind == BoardActorKind.Person || threadAgent) return null
            val holder = commands.reviewHolder(id) ?: items[id]?.holder
            val otherHolder = holder?.takeIf {
                !reviewingStatus && it.kind == BoardActorKind.Agent && !commands.matches(it)
            }
            if (otherHolder != null) {
                return "$id is in progress by ${otherHolder.name}; " +
                    "pick another item, or ask them in a message to hand it over"
            }
            return checkSeatOwnership(id)
        }

        private fun checkSeatOwnership(id: String): String? {
            val activeSeat = claimed
            if (activeSeat != null) {
                val insideSeat = id in seatedItems || items[id]?.let { item ->
                    generateSequence(item) { it.parent?.let(items::get) }.any { it.id in seatedItems }
                } == true
                return if (insideSeat) {
                    null
                } else {
                    "$id is outside your seat ${activeSeat.id}; it covers ${activeSeat.items.joinToString()}"
                }
            }
            val owner = ownedBy(id) ?: return null
            return if (owner.heldBy(by)) {
                null
            } else {
                "$id belongs to seat ${owner.id} (${owner.profile}); " +
                    "only that agent, the thread's agent or a person changes it"
            }
        }

        fun fresh(id: String): String? {
            val base = patch.base ?: return null
            val item = items[id] ?: return null
            return if (item.revision > base && item.by?.let { !commands.matches(it) } == true) {
                "$id changed at revision ${item.revision} by ${item.by.name} " +
                    "after the revision $base you read; read the plan again and decide"
            } else {
                null
            }
        }

        fun cycles(child: String, parent: String?): Boolean {
            var current = parent
            val seen = HashSet<String>()
            while (current != null && seen.add(current)) {
                if (current == child) return true
                current = items[current]?.parent
            }
            return false
        }

        fun lineage(id: String?): List<String> =
            generateSequence(id) { items[it]?.parent }.take(items.size + 1).toList()

        fun subtree(id: String): Set<String> {
            val children = items.values.groupBy({ it.parent }, { it.id })
            val found = linkedSetOf<String>()
            val queue = ArrayDeque(listOf(id))
            while (queue.isNotEmpty()) {
                val nextId = queue.removeFirst()
                if (found.add(nextId)) queue.addAll(children[nextId].orEmpty())
            }
            return found
        }

        fun reaches(starts: Collection<String>, targets: Set<String>): Boolean {
            val children = items.values.groupBy({ it.parent }, { it.id })
            val queue = ArrayDeque(starts)
            val seen = HashSet<String>()
            while (queue.isNotEmpty()) {
                val key = queue.removeFirst()
                if (key in targets) return true
                if (key !in items || !seen.add(key)) continue
                lineage(key).forEach { queue.addAll(items[it]?.after.orEmpty()) }
                queue.addAll(children[key].orEmpty())
            }
            return false
        }

        fun touch(item: PlanItem) = item.copy(revision = revision, by = by, changedAt = now)

        fun currentRevision() {
            require(plan.revision == 0L || patch.base == plan.revision) {
                "The plan changed; your edit was not applied"
            }
        }
    }

    private class PlanOpApplier(
        private val ctx: PlanEvaluationContext,
    ) {
        private val edgesAndSeats = PlanEdgeAndSeatApplier(ctx)

        fun applyOp(op: PlanOp, beforeOrder: List<String>): String? = when (op) {
            is PlanOp.Add -> applyAdd(op)
            is PlanOp.Update -> applyUpdate(op, beforeOrder)
            is PlanOp.Status -> applyStatus(op)
            is PlanOp.Connect -> edgesAndSeats.applyConnect(op)
            is PlanOp.Disconnect -> edgesAndSeats.applyDisconnect(op)
            is PlanOp.Relate -> edgesAndSeats.applyRelate(op)
            is PlanOp.Unrelate -> edgesAndSeats.applyUnrelate(op)
            is PlanOp.RetireSeat -> edgesAndSeats.applyRetireSeat(op)
            is PlanOp.Remove -> edgesAndSeats.applyRemove(op)
        }

        private fun applyAdd(op: PlanOp.Add): String {
            val key = op.key?.also {
                require(Key.matches(it)) {
                    "A key is 1 to 40 lowercase letters, digits or dashes, starting with a letter"
                }
            }
            require(key == null || key !in ctx.items) { "$key exists; send update or status for it" }
            val parent = op.parent?.also { require(it in ctx.items) { "Parent $it is not on the plan" } }
            validateAddParent(parent)
            val after = op.after.distinct().onEach { require(it in ctx.items) { "$it is not on the plan" } }
            require(parent == null || !ctx.reaches(after, ctx.lineage(parent).toSet())) {
                "Waiting on ${after.joinToString()} under $parent would make a cycle"
            }
            val title = BoardText.title(op.title)
            val id = key ?: ctx.nextGeneratedId()
            val (reason, replacement) = PlanFieldValidator.closing(
                op.status,
                op.reason,
                op.replacement,
                id,
                ctx.items,
            )
            ctx.items[id] = ctx.touch(
                PlanFieldValidator.schedule(
                    PlanItem(
                        id = id,
                        title = title,
                        detail = PlanFieldValidator.note(op.detail),
                        status = op.status,
                        parent = parent,
                        after = after,
                        refs = PlanFieldValidator.refs(op.refs),
                        at = op.at,
                        kind = op.kind,
                        priority = op.priority,
                        reason = reason,
                        replacement = replacement,
                        createdAt = ctx.now,
                        previews = PlanFieldValidator.previews(op.previews),
                        effort = op.effort,
                        startDate = op.startDate,
                        dueDate = op.dueDate,
                    ),
                ),
            )
            if (ctx.order.isNotEmpty()) ctx.order = ctx.order + id
            return "Added $id “$title”"
        }

        private fun validateAddParent(parent: String?) {
            if (parent != null) {
                ctx.allowed(parent)?.let(::error)
            } else {
                val seat = ctx.claimed
                require(seat == null) {
                    "Add your items under one of your seat's items: ${seat!!.items.joinToString()}"
                }
            }
        }

        private fun applyUpdate(op: PlanOp.Update, beforeOrder: List<String>): String? {
            val item = ctx.items[op.item] ?: error("${op.item} is not on the plan")
            (ctx.allowed(item.id) ?: ctx.fresh(item.id))?.let(::error)
            if (hasScheduleChange(op)) {
                require(ctx.patch.base != null || ctx.plan.revision == 0L) {
                    "Name the revision you read before changing effort or dates"
                }
            }
            if (op.orderBefore != null || op.orderLast) reorderItem(item, op)
            val parent = resolveUpdatedParent(item, op)
            val (reason, replacement) = resolveUpdatedClosing(item, op)
            val updated = applyScheduleFields(
                applyContentFields(item, op, parent, reason, replacement),
                op,
            )
            val changed = PlanFieldValidator.schedule(updated)
            return commitUpdate(item, changed, beforeOrder)
        }

        private fun commitUpdate(
            item: PlanItem,
            changed: PlanItem,
            beforeOrder: List<String>,
        ): String? {
            val orderChanged = ctx.order != beforeOrder
            if (changed == item && !orderChanged) return null
            val positionOnly = changed.copy(at = item.at) == item && !orderChanged
            ctx.items[item.id] = if (positionOnly) changed else ctx.touch(changed)
            return when {
                orderChanged -> "Moved ${item.id} in the chosen order"
                changed.title != item.title -> "Renamed ${item.id} “${changed.title}”"
                positionOnly -> null
                else -> "Edited ${item.id}"
            }
        }

        private fun hasScheduleChange(op: PlanOp.Update): Boolean =
            op.effort != null ||
                op.startDate != null ||
                op.dueDate != null ||
                op.clearEffort ||
                op.clearStartDate ||
                op.clearDueDate

        private fun reorderItem(item: PlanItem, op: PlanOp.Update) {
            ctx.currentRevision()
            require(op.orderBefore == null || !op.orderLast) {
                "Choose a position before an item or at the end"
            }
            require(op.orderBefore == null || (op.orderBefore in ctx.items && op.orderBefore != item.id)) {
                "Choose another item on the plan"
            }
            val arranged = ((ctx.order + ctx.items.keys).distinct() - item.id).toMutableList()
            arranged.add(op.orderBefore?.let(arranged::indexOf) ?: arranged.size, item.id)
            val positions = arranged.withIndex().associate { it.value to it.index }
            ctx.items.values.forEach { candidate ->
                ctx.lineage(candidate.id)
                    .flatMap { ctx.items[it]?.after.orEmpty() }
                    .distinct()
                    .forEach { prerequisite ->
                        require(positions.getValue(prerequisite) < positions.getValue(candidate.id)) {
                            "${candidate.id} must stay after its prerequisite $prerequisite"
                        }
                    }
            }
            ctx.order = arranged
        }

        private fun resolveUpdatedParent(item: PlanItem, op: PlanOp.Update): String? {
            val parent = when {
                op.root -> null

                op.parent != null -> op.parent.also {
                    require(it in ctx.items) { "Parent $it is not on the plan" }
                    require(!ctx.cycles(item.id, it)) { "${item.id} cannot sit under its own part $it" }
                }

                else -> item.parent
            }
            if (parent != null && parent != item.parent) {
                ctx.items[item.id] = item.copy(parent = parent)
                val cyclic = ctx.reaches(listOf(item.id), ctx.lineage(parent).toSet()) ||
                    ctx.reaches(
                        ctx.lineage(parent).flatMap { ctx.items[it]?.after.orEmpty() },
                        ctx.subtree(item.id),
                    )
                ctx.items[item.id] = item
                require(!cyclic) { "${item.id} under $parent would wait on itself" }
            }
            return parent
        }

        private fun resolveUpdatedClosing(item: PlanItem, op: PlanOp.Update): Pair<String, String?> =
            if (op.reason != null || op.replacement != null) {
                PlanFieldValidator.closing(
                    item.status,
                    op.reason ?: item.reason,
                    op.replacement ?: item.replacement,
                    item.id,
                    ctx.items,
                )
            } else {
                item.reason to item.replacement
            }

        private fun applyContentFields(
            item: PlanItem,
            op: PlanOp.Update,
            parent: String?,
            reason: String,
            replacement: String?,
        ): PlanItem = item.copy(
            title = op.title?.let(BoardText::title) ?: item.title,
            detail = op.detail?.let(PlanFieldValidator::note) ?: item.detail,
            previews = op.previews?.let(PlanFieldValidator::previews) ?: item.previews,
            parent = parent,
            refs = op.refs?.let(PlanFieldValidator::refs) ?: item.refs,
            at = op.at ?: item.at,
            kind = op.kind ?: item.kind,
            priority = op.priority ?: item.priority,
            reason = reason,
            replacement = replacement,
        )

        private fun applyScheduleFields(item: PlanItem, op: PlanOp.Update): PlanItem = item.copy(
            effort = if (op.clearEffort) null else op.effort ?: item.effort,
            startDate = if (op.clearStartDate) null else op.startDate ?: item.startDate,
            dueDate = if (op.clearDueDate) null else op.dueDate ?: item.dueDate,
        )

        private fun applyStatus(op: PlanOp.Status): String? {
            val item = ctx.items[op.item] ?: error("${op.item} is not on the plan")
            val reviewing = op.status != PlanStatus.Doing && ctx.commands.hasPendingReview(item.id)
            (ctx.allowed(item.id, reviewing) ?: ctx.fresh(item.id))?.let(::error)
            val (reason, replacement) = PlanFieldValidator.closing(
                op.status,
                op.reason ?: item.reason,
                op.replacement ?: item.replacement,
                item.id,
                ctx.items,
            )
            val lease = resolveLease(item, op.status)
            val completion = resolveCompletion(item, op)
            val changed = item.copy(
                status = op.status,
                reason = reason,
                replacement = replacement,
                lease = lease,
                completion = completion,
            )
            if (changed == item) return null
            ctx.items[item.id] = ctx.touch(changed)
            return if (item.status == op.status && completion != item.completion) {
                "Recorded completion for ${item.id}"
            } else {
                "${item.id} → ${op.status.label}"
            }
        }

        private fun resolveLease(item: PlanItem, status: PlanStatus): PlanLease? = when {
            status != PlanStatus.Doing || ctx.commands.reviewHolder(item.id) != null -> null

            item.status == PlanStatus.Doing && item.lease != null -> item.lease

            ctx.by.kind == BoardActorKind.Agent && PlanIdentity.agent(ctx.by) != null ->
                PlanLease(ctx.by, ctx.now, ctx.now + PlanLease.DurationMillis)

            else -> null
        }

        private fun resolveCompletion(item: PlanItem, op: PlanOp.Status): PlanCompletion? {
            val result = op.result
            require(result == null || op.status == PlanStatus.Done) { "A completion report requires Done" }
            if (result == null) return item.completion
            val text = BoardText.bounded(result.summary, "A completion summary", MaxResultSummary)
            require(text.isNotEmpty()) { "A completion summary is required" }
            require(result.files.size <= MaxResultFiles) {
                "A completion report lists at most $MaxResultFiles files"
            }
            val files = result.files.map { file ->
                require(file.none { it.isISOControl() }) {
                    "A reported file path cannot contain control characters"
                }
                BoardText.bounded(file, "A reported file path", MaxResultPath).also {
                    require(it.isNotEmpty()) { "A reported file path is required" }
                }
            }.distinct()
            val previous = item.completion
            val unchanged = previous != null && previous.by == ctx.by && previous.summary == text
            return if (unchanged && previous.files == files) {
                previous
            } else {
                PlanCompletion(text, files, ctx.by, ctx.now)
            }
        }
    }

    private class PlanEdgeAndSeatApplier(
        private val ctx: PlanEvaluationContext,
    ) {
        fun applyConnect(op: PlanOp.Connect): String? {
            val to = ctx.items[op.to] ?: error("${op.to} is not on the plan")
            require(op.from in ctx.items) { "${op.from} is not on the plan" }
            (ctx.allowed(to.id) ?: ctx.fresh(to.id))?.let(::error)
            require(!ctx.reaches(listOf(op.from), ctx.subtree(op.to))) {
                "${op.to} waiting on ${op.from} would make a cycle"
            }
            if (op.from in to.after) return null
            ctx.items[to.id] = ctx.touch(to.copy(after = to.after + op.from))
            val moved = rebalanceOrderAfterConnect(to.id, op.from)
            val suffix = moved.takeIf { it.isNotEmpty() }
                ?.let { "; Moved ${it.joinToString()} after ${op.from}" }
                .orEmpty()
            return "${to.id} waits on ${op.from}$suffix"
        }

        private fun rebalanceOrderAfterConnect(toId: String, fromId: String): List<String> {
            val arranged = (ctx.order + ctx.items.keys).distinct()
            if (ctx.order.isEmpty() || arranged.indexOf(toId) >= arranged.indexOf(fromId)) return emptyList()
            ctx.currentRevision()
            val affected = arranged.filter { ctx.reaches(listOf(it), setOf(toId)) }
            val nextOrder = arranged.toMutableList()
            affected.forEach { id ->
                val prerequisites = ctx.lineage(id).flatMap { ctx.items[it]?.after.orEmpty() }.distinct()
                val last = prerequisites.maxOfOrNull(nextOrder::indexOf) ?: -1
                if (last >= nextOrder.indexOf(id)) {
                    nextOrder.remove(id)
                    nextOrder.add(prerequisites.maxOf(nextOrder::indexOf) + 1, id)
                }
            }
            ctx.order = nextOrder
            return affected
        }

        fun applyDisconnect(op: PlanOp.Disconnect): String? {
            val to = ctx.items[op.to] ?: error("${op.to} is not on the plan")
            (ctx.allowed(to.id) ?: ctx.fresh(to.id))?.let(::error)
            if (op.from !in to.after) return null
            ctx.items[to.id] = ctx.touch(to.copy(after = to.after - op.from))
            return "${to.id} no longer waits on ${op.from}"
        }

        fun applyRelate(op: PlanOp.Relate): String? {
            val from = ctx.items[op.from] ?: error("${op.from} is not on the plan")
            require(op.to in ctx.items) { "${op.to} is not on the plan" }
            require(op.from != op.to) { "An item does not relate to itself" }
            (ctx.allowed(from.id) ?: ctx.fresh(from.id))?.let(::error)
            val label = op.label.replace(Whitespace, " ").trim().also {
                require(it.length in 1..40) {
                    "Name a relation in 1 to 40 characters, such as calls, reads or renders"
                }
            }
            val kept = from.relations.filter { it.to != op.to }
            if (from.relations.any { it.to == op.to && it.label == label }) return null
            require(kept.size < MaxRelations) { "An item relates to at most $MaxRelations others" }
            ctx.items[from.id] = ctx.touch(from.copy(relations = kept + PlanRelation(op.to, label)))
            return "${from.id} $label ${op.to}"
        }

        fun applyUnrelate(op: PlanOp.Unrelate): String? {
            val from = ctx.items[op.from] ?: error("${op.from} is not on the plan")
            (ctx.allowed(from.id) ?: ctx.fresh(from.id))?.let(::error)
            if (from.relations.none { it.to == op.to }) return null
            ctx.items[from.id] = ctx.touch(from.copy(relations = from.relations.filter { it.to != op.to }))
            return "${from.id} no longer relates to ${op.to}"
        }

        fun applyRetireSeat(op: PlanOp.RetireSeat): String? {
            require(ctx.by.kind == BoardActorKind.Person) { "Only a person retires an attached seat" }
            require(ctx.patch.base == ctx.plan.revision) {
                "Read the current plan and pass its revision as base before retiring a seat"
            }
            val seat = ctx.seats.firstOrNull { it.id == op.seat }
                ?: error("${op.seat} is not a seat on this plan")
            val reason = BoardText.bounded(op.reason, "A retirement reason", 1_000).trim()
            require(reason.isNotEmpty()) { "Give a reason for retiring ${seat.id}" }
            if (seat.retired != null) return null
            require(seat.run == null && seat.session == null && seat.agent == null) {
                "${seat.id} is bound to a run or session; only unused seats can be retired"
            }
            require(ctx.items.values.none { it.status == PlanStatus.Doing && ctx.ownedBy(it.id)?.id == seat.id }) {
                "${seat.id} still owns work in progress; release it first"
            }
            val bound = ctx.items.values.filter { it.seat == seat.id }
            bound.forEach { ctx.fresh(it.id)?.let(::error) }
            ctx.seats = ctx.seats.map {
                if (it.id == seat.id) it.copy(retired = PlanSeatRetirement(ctx.by, ctx.now, reason)) else it
            }
            bound.forEach { ctx.items[it.id] = ctx.touch(it.copy(seat = null)) }
            return "Retired unused seat ${seat.id} (${seat.profile}): $reason"
        }

        fun applyRemove(op: PlanOp.Remove): String {
            require(ctx.by.kind == BoardActorKind.Person) {
                "Keep planned history: close the item as Dropped with a reason instead of removing it"
            }
            val item = ctx.items[op.item] ?: error("${op.item} is not on the plan")
            (ctx.allowed(item.id) ?: ctx.fresh(item.id))?.let(::error)
            ctx.items.remove(item.id)
            ctx.order = ctx.order - item.id
            ctx.items.values.toList().forEach { other ->
                if (referencesItem(other, item.id)) {
                    ctx.items[other.id] = other.copy(
                        parent = if (other.parent == item.id) item.parent else other.parent,
                        after = other.after - item.id,
                        relations = other.relations.filter { it.to != item.id },
                        replacement = other.replacement?.takeUnless { it == item.id },
                    )
                }
            }
            return "Removed ${item.id} “${item.title}”"
        }

        private fun referencesItem(other: PlanItem, id: String): Boolean =
            other.parent == id ||
                id in other.after ||
                other.relations.any { it.to == id } ||
                other.replacement == id
    }

    private class PlanMetadataApplier(
        private val ctx: PlanEvaluationContext,
    ) {
        fun resolveLimits(): PlanLimits {
            val resolved = ctx.patch.limits?.let { requested ->
                val fields = ctx.patch.limitFields
                if (fields == null) requested else mergeLimitFields(requested, fields)
            }?.also(::validateUpdatedLimits) ?: ctx.plan.limits
            require(resolved.doingPerHolder > 0) { "A holder must be allowed at least one Doing leaf" }
            return resolved
        }

        private fun mergeLimitFields(requested: PlanLimits, fields: Set<String>): PlanLimits {
            require(fields.all { it in AllowedLimitFields }) { "Unknown plan limit" }
            val current = ctx.plan.limits
            return current.copy(
                doingPerHolder = if ("doingPerHolder" in fields) requested.doingPerHolder else current.doingPerHolder,
                readBytes = if ("readBytes" in fields) requested.readBytes else current.readBytes,
                maxReadBytes = if ("maxReadBytes" in fields) requested.maxReadBytes else current.maxReadBytes,
            )
        }

        private fun validateUpdatedLimits(limits: PlanLimits) {
            require(limits.doingPerHolder > 0) { "A holder must be allowed at least one Doing leaf" }
            require(limits.readBytes in 4096..limits.maxReadBytes && limits.maxReadBytes <= 262_144) {
                "Plan read budgets must be between 4096 and 262144 bytes"
            }
            require(canEditOwnerMetadata()) {
                "Only a person, the plan's creator or its thread's agent can change its limits"
            }
            require(ctx.plan.revision == 0L || ctx.patch.base == ctx.plan.revision) {
                "Read the current plan and pass its revision as base before changing its limits"
            }
        }

        fun buildAppliedPlan(limits: PlanLimits, requestId: String?): PlanApplied {
            val title = ctx.patch.title?.let(BoardText::title)?.takeIf { it != ctx.plan.title }
            val goal = ctx.patch.goal?.let { BoardText.bounded(it, "A goal", 2_000) }
                ?.takeIf { it != ctx.plan.goal }
            val metadata = applyMetadata()
            recordSummaryUpdates(limits, title, goal)
            val news = ctx.plan.news(ctx.patch.base ?: ctx.plan.revision, ctx.by)
            if (isUnchanged()) return PlanApplied(ctx.plan, ctx.refused, news)
            val changes = if (ctx.summary.isEmpty()) {
                ctx.plan.changes
            } else {
                (ctx.plan.changes + PlanChange(ctx.revision, ctx.now, ctx.by, ctx.summary, requestId))
                    .takeLast(MaxChanges)
            }
            val changed = ctx.plan.copy(
                title = title ?: ctx.plan.title,
                goal = goal ?: ctx.plan.goal,
                items = ctx.items.values.toList(),
                seats = ctx.seats,
                documentPath = metadata.documentPath,
                limits = limits,
                documentText = metadata.documentText,
                documentSections = metadata.documentSections,
                documentAmendments = metadata.documentAmendments,
                councilRecords = metadata.councilRecords,
                approval = metadata.approval,
                approvalRevision = metadata.approvalRevision,
                approvalChangedRevision = resolveApprovalChangedRevision(metadata),
                order = ctx.order,
                revision = ctx.revision,
                next = ctx.next,
                updatedAt = ctx.now,
                changes = changes,
            )
            return PlanApplied(changed, ctx.refused, news)
        }

        private fun recordSummaryUpdates(limits: PlanLimits, title: String?, goal: String?) {
            if (limits != ctx.plan.limits) ctx.summary += "Changed the plan limits"
            if (title != null) ctx.summary += "Renamed the plan “$title”"
            if (goal != null) ctx.summary += "Changed the goal"
            ctx.patch.message?.replace(Whitespace, " ")?.trim()?.takeIf(String::isNotEmpty)?.let {
                ctx.summary += "Says: ${BoardText.bounded(it, "A message", 2_000)}"
            }
        }

        private fun isUnchanged(): Boolean =
            ctx.summary.isEmpty() && ctx.seats == ctx.plan.seats && ctx.items.values.toList() == ctx.plan.items

        private fun resolveApprovalChangedRevision(metadata: PlanMetadata): Long? =
            if (metadata.approval == PlanApproval.Approved &&
                ctx.plan.approval == PlanApproval.Approved &&
                ctx.by.kind != BoardActorKind.Person
            ) {
                ctx.revision
            } else {
                metadata.approvalChangedRevision
            }

        private fun applyMetadata(): PlanMetadata {
            var metadata = PlanMetadata(
                documentPath = ctx.plan.documentPath,
                documentText = ctx.plan.documentText,
                documentSections = ctx.plan.documentSections,
                documentAmendments = ctx.plan.documentAmendments,
                councilRecords = ctx.plan.councilRecords,
                approval = ctx.plan.approval,
                approvalRevision = ctx.plan.approvalRevision,
                approvalChangedRevision = ctx.plan.approvalChangedRevision,
            )
            ctx.patch.documentText?.let { text -> metadata = applyDocumentText(metadata, text) }
            ctx.patch.acceptAmendment?.let { id -> metadata = applyAcceptAmendment(metadata, id) }
            ctx.patch.recordCouncil?.let { record -> metadata = applyRecordCouncil(metadata, record) }
            ctx.patch.approval?.let { state -> metadata = applyApproval(metadata, state) }
            ctx.patch.documentPath?.let { path -> metadata = applyDocumentPath(metadata, path) }
            return metadata
        }

        private fun applyDocumentText(metadata: PlanMetadata, text: String): PlanMetadata =
            tryMetadataUpdate(metadata) {
                ctx.currentRevision()
                require((ctx.patch.documentPath ?: ctx.plan.documentPath).isNullOrBlank()) {
                    "Unlink the file before writing documentText"
                }
                require(text.encodeToByteArray().size <= 524_288) {
                    "The plan document is at most 512 KB of UTF-8"
                }
                require(canEditDocumentText()) { "Only the plan's owner can change its document" }
                if (text == metadata.documentText) {
                    metadata
                } else {
                    val provenance = PlanDocumentProvenance.reconcile(
                        previousText = metadata.documentText,
                        nextText = text,
                        previousAuthors = metadata.documentSections,
                        previousAmendments = metadata.documentAmendments,
                        by = ctx.by,
                        revision = ctx.revision,
                        now = ctx.now,
                        message = ctx.patch.message,
                    )
                    ctx.summary += "Updated the plan document"
                    metadata.copy(
                        documentText = text,
                        documentSections = provenance.sections,
                        documentAmendments = provenance.amendments,
                    )
                }
            }

        private fun applyAcceptAmendment(metadata: PlanMetadata, amendmentId: String): PlanMetadata =
            tryMetadataUpdate(metadata) {
                ctx.currentRevision()
                require(ctx.by.kind == BoardActorKind.Person) {
                    "Only a person accepts an agent revision to human plan text"
                }
                val target = metadata.documentAmendments.firstOrNull { it.id == amendmentId }
                    ?: return@tryMetadataUpdate metadata
                if (target.accepted) return@tryMetadataUpdate metadata
                val nextAmendments = metadata.documentAmendments.map {
                    if (it.id == amendmentId) it.copy(accepted = true) else it
                }
                val nextSections = metadata.documentSections.map { sec ->
                    if (sec.key == target.sectionKey) sec.copy(humanText = target.agentText, humanBy = ctx.by, humanAt = ctx.now) else sec
                }
                ctx.summary += "Accepted agent revision to “${target.heading}”"
                metadata.copy(documentSections = nextSections, documentAmendments = nextAmendments)
            }

        private fun applyRecordCouncil(metadata: PlanMetadata, raw: PlanCouncilRecord): PlanMetadata =
            tryMetadataUpdate(metadata) {
                require(canEditDocumentText()) { "Only the plan's owner or a seated agent can record a council decision" }
                val title = BoardText.bounded(raw.title, "A council title", 240).trim()
                require(title.isNotEmpty()) { "Name the council decision with title" }
                val decision = BoardText.bounded(raw.decision, "A council decision", 2_000).trim()
                require(decision.isNotEmpty()) { "Summarize the council decision" }
                val mode = BoardText.bounded(raw.mode.ifBlank { "Council" }, "A deliberation mode", 40).trim().ifEmpty { "Council" }
                val rationale = BoardText.bounded(raw.rationale, "A council rationale", 2_000).trim()
                val participants = raw.participants.map { BoardText.bounded(it, "A participant", 80).trim() }
                    .filter(String::isNotEmpty)
                    .distinct()
                    .take(16)
                val id = raw.id.trim().take(120).ifEmpty { "council@r${ctx.revision}" }
                val normalized = PlanCouncilRecord(
                    id = id,
                    title = title,
                    mode = mode,
                    participants = participants,
                    decision = decision,
                    rationale = rationale,
                    itemId = raw.itemId?.trim()?.takeIf(String::isNotEmpty)?.take(80),
                    runId = raw.runId?.trim()?.takeIf(String::isNotEmpty)?.take(120),
                    revision = ctx.revision,
                    at = if (raw.at > 0L) raw.at else ctx.now,
                )
                val existing = metadata.councilRecords.filterNot { it.id == normalized.id }
                val next = (existing + normalized).takeLast(MaxCouncilRecords)
                ctx.summary += "Recorded ${mode.lowercase()} decision “$title”"
                metadata.copy(councilRecords = next)
            }

        private fun applyApproval(metadata: PlanMetadata, state: PlanApproval): PlanMetadata =
            tryMetadataUpdate(metadata) {
                ctx.currentRevision()
                require(ctx.by.kind == BoardActorKind.Person) {
                    "Only a person changes the plan's approval state"
                }
                val reapproving = state == PlanApproval.Approved &&
                    metadata.approvalRevision != ctx.plan.revision
                if (state == metadata.approval && !reapproving) {
                    metadata
                } else {
                    ctx.summary += "Approval → $state"
                    metadata.copy(
                        approval = state,
                        approvalRevision = if (state == PlanApproval.Approved) ctx.revision else null,
                        approvalChangedRevision = null,
                    )
                }
            }

        private fun applyDocumentPath(metadata: PlanMetadata, path: String): PlanMetadata =
            tryMetadataUpdate(metadata) {
                val nextPath = path.ifEmpty { null }
                if (nextPath == metadata.documentPath) return@tryMetadataUpdate metadata
                require(nextPath == null || validDocumentPath(nextPath)) {
                    "Choose a Markdown document under plans/"
                }
                require(canEditOwnerMetadata()) { "Only the plan's owner can change its document" }
                require(ctx.plan.revision == 0L || ctx.patch.base == ctx.plan.revision) {
                    "Read the current plan and pass its revision as base before changing its document"
                }
                ctx.summary += if (nextPath == null) {
                    "Unlinked the plan document"
                } else {
                    "Linked plan document $nextPath"
                }
                val isAutoSeeded = nextPath != null &&
                    metadata.documentText != null &&
                    metadata.documentSections.isNotEmpty() &&
                    metadata.documentSections.all {
                        it.by.kind == BoardActorKind.Schedule && it.by.name == PlanDocumentProvenance.AutoSeedAuthorName
                    }
                if (isAutoSeeded) {
                    metadata.copy(documentPath = nextPath, documentText = null, documentSections = emptyList())
                } else {
                    metadata.copy(documentPath = nextPath)
                }
            }

        private fun canEditOwnerMetadata(): Boolean =
            ctx.by.kind == BoardActorKind.Person ||
                ctx.commands.matches(ctx.plan.createdBy) ||
                ctx.threadAgent

        private fun canEditDocumentText(): Boolean =
            canEditOwnerMetadata() ||
                ctx.claimed != null ||
                ctx.seats.any { it.heldBy(ctx.by) }

        private inline fun tryMetadataUpdate(
            fallback: PlanMetadata,
            block: () -> PlanMetadata,
        ): PlanMetadata = try {
            block()
        } catch (failure: IllegalArgumentException) {
            ctx.refused += PlanRefusal(-1, reason = failure.message ?: "Refused")
            fallback
        }
    }

    private object PlanFieldValidator {
        fun validateRequestId(raw: String?): String? = raw?.trim()?.takeIf(String::isNotEmpty)?.also {
            require(it.length <= 200 && it.none(Char::isISOControl)) {
                "A requestId is at most 200 printable characters"
            }
        }

        fun refs(values: List<String>): List<String> =
            values.map(String::trim).filter(String::isNotEmpty).distinct().also { list ->
                require(list.size <= MaxRefs) { "An item links at most $MaxRefs things" }
                list.firstOrNull { !Ref.matches(it) }?.let {
                    error(
                        "$it is not a link: use file:, symbol:, module:, graph:, op:, flow:, " +
                            "task:, url:, person:, agent:, unit:, source: or skill:",
                    )
                }
            }

        fun note(value: String): String = value.also {
            require(it.length <= MaxNote) { "A note is at most $MaxNote characters" }
        }

        fun previews(values: List<PlanPreview>): List<PlanPreview> {
            require(values.size <= MaxPreviews) { "An item has at most $MaxPreviews previews" }
            return values.map { preview ->
                val url = BoardText.bounded(preview.url, "A preview URL", 2_048)
                val match = PreviewUrl.matchEntire(url)
                require(match != null && '\\' !in url && url.none { it.isISOControl() }) {
                    "A preview needs an absolute HTTP or HTTPS URL"
                }
                val host = PreviewHost.matchEntire(match.groupValues[1].lowercase())
                require(host != null) { "A preview URL needs a host without credentials" }
                val port = host.groupValues[2]
                require(port.isEmpty() || port.toInt() in 1..65535) {
                    "A preview URL port must be between 1 and 65535"
                }
                PlanPreview(url, BoardText.bounded(preview.title, "A preview title", 200))
            }
        }

        fun closing(
            status: PlanStatus,
            reason: String,
            replacement: String?,
            id: String,
            items: Map<String, PlanItem>,
        ): Pair<String, String?> {
            val why = BoardText.bounded(reason, "A closing reason", 1_000)
            require(status != PlanStatus.Dropped || why.isNotBlank()) {
                "Give a closing reason when dropping $id"
            }
            val nextId = replacement?.trim()?.takeIf(String::isNotEmpty)
            require(nextId == null || (nextId != id && nextId in items)) {
                "A replacement must be another item on this plan"
            }
            return why to nextId
        }

        fun calendar(value: String?): String? = value?.also {
            require(CalendarPattern.matches(it)) { "Use a calendar date in YYYY-MM-DD format" }
            val year = it.substring(0, 4).toInt()
            val month = it.substring(5, 7).toInt()
            val day = it.substring(8, 10).toInt()
            val leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
            val days = listOf(31, if (leap) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
            require(year > 0 && month in 1..12 && day in 1..days[month - 1]) {
                "$it is not a calendar date"
            }
        }

        fun schedule(item: PlanItem): PlanItem = item.also {
            require(it.effort == null || (it.effort.isFinite() && it.effort >= 0)) {
                "Effort must be a finite, nonnegative number"
            }
            calendar(it.startDate)
            calendar(it.dueDate)
            require(it.startDate == null || it.dueDate == null || it.startDate <= it.dueDate) {
                "The due date must be on or after the start date"
            }
        }
    }

    private class OperationSnapshot(
        val items: LinkedHashMap<String, PlanItem>,
        val next: Int,
        val seats: List<PlanSeat>,
        val order: List<String>,
    )

    private data class PlanMetadata(
        val documentPath: String?,
        val documentText: String?,
        val documentSections: List<PlanSectionAuthor>,
        val documentAmendments: List<PlanHumanAmendment>,
        val councilRecords: List<PlanCouncilRecord>,
        val approval: PlanApproval,
        val approvalRevision: Long?,
        val approvalChangedRevision: Long?,
    )

    private const val MaxCouncilRecords = 50

    private val AllowedLimitFields = setOf("doingPerHolder", "readBytes", "maxReadBytes")
    private val Whitespace = Regex("\\s+")
    private val PreviewUrl = Regex("https?://([^/?#\\s]+)(?:[/?#][^\\s]*)?", RegexOption.IGNORE_CASE)
    private val PreviewHost = Regex("^(\\[[0-9a-f:]+\\]|[a-z0-9.-]+)(?::([0-9]{1,5}))?$")
    private val CalendarPattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

    fun attach(plan: WorkPlan, seat: PlanSeat, now: Long): WorkPlan {
        require(plan.seats.none { it.id == seat.id } && seat.retired == null) { "Attach a new, active seat id" }
        require(seat.items.isNotEmpty()) { "Choose the items the agent takes" }
        seat.items.forEach { id -> require(plan.item(id) != null) { "$id is not on the plan" } }
        val covered = seat.items.flatMapTo(HashSet()) { plan.under(it) }
        val revision = plan.revision + 1
        val changed = plan.copy(
            seats = plan.seats + seat,
            items = plan.items.map { if (it.id in seat.items) it.copy(seat = seat.id, revision = revision, by = if (it.status == PlanStatus.Doing) it.by else seat.by, changedAt = now) else it },
            revision = revision, updatedAt = now,
            changes = (plan.changes + PlanChange(revision, now, seat.by, listOf("Attached ${seat.profile} to ${seat.items.joinToString()} (${covered.size} items)"))).takeLast(MaxChanges),
        )
        doingLimit(holders(plan.items.associateBy { it.id }), holders(changed.items.associateBy { it.id }), plan.limits.doingPerHolder, changed.items)
        return changed
    }

}

val PlanOp.target: String? get() = when (this) {
    is PlanOp.Add -> key
    is PlanOp.Update -> item
    is PlanOp.Status -> item
    is PlanOp.Connect -> to
    is PlanOp.Disconnect -> to
    is PlanOp.Relate -> from
    is PlanOp.Unrelate -> from
    is PlanOp.Remove -> item
    is PlanOp.RetireSeat -> seat
}
