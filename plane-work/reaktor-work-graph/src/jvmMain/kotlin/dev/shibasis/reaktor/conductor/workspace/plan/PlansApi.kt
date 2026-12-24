package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.PlanApproval
import dev.shibasis.reaktor.conductor.workspace.PlanBrief
import dev.shibasis.reaktor.conductor.workspace.PlanLimits
import dev.shibasis.reaktor.conductor.workspace.same
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.tooling.operation.Describe
import dev.shibasis.reaktor.tooling.operation.Schema
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

open class PlansApi : Service("reaktor.plan") {
    open val list by call<PlanListRequest, JsonElement>(effect = Effect.ReadOnly, summary = "Every thread's plan with its title, revision, progress and when it last changed.")

    open val read by call<PlanReadRequest, JsonElement>(effect = Effect.ReadOnly, summary = "One thread's plan, your own when thread is left out: each item with its status, order, parent, links, seat and who changed it, and the revision to send as base. since <revision> adds what others changed after it. " + PlanBrief.News)

    open val schedule by call<PlanScheduleRequest, JsonElement>(effect = Effect.ReadOnly, summary = "Remaining item steps, critical path and slack, dependency width of schedulable work, ready items and unresolved blockers. No duration estimates; steps and slack stay unknown while dependencies are unresolved.")

    open val score by call<PlanScoreRequest, JsonElement>(effect = Effect.ReadOnly, summary = "Granular telemetry scorecard for a plan DAG: per-item and per-component tokens (fresh, cached, cache-write, output, reasoning), peak context window utilization, compactions, native vs rate-card cost, check outcomes, critical path and unattributed session edits.")

    open val next by call<PlanNextRequest, JsonElement>(effect = Effect.ReadOnly, summary = "The highest ready item for the authenticated agent across plans, or one thread: inherited priority, work unblocked and age. Respects seats, profile kinds and refs, paused quota pools and reported provider limits. With take=true, atomically claims it Doing under a lease; otherwise reads only. Activity renews the lease, and quiet leases return to Todo with history.")

    open val write by call<PlanWriteRequest, JsonElement>(effect = Effect.LocalArtifactWrite, summary = "Draws or changes a thread's plan, the high-level design and running checklist people watch and edit in Hangar: components and their tasks, checks and decisions: add, update, status (Todo, Doing, Done, Dropped), connect, disconnect, relate, unrelate and remove items, with links into Reaktor. A person can retire an unused seat with retire-seat. The thread defaults to your own session. Pass base, the revision you read: an op on an item someone else changed after it is refused for that item only. An attached agent passes its seat.")

    open val attach by call<PlanAttachRequest, JsonElement>(effect = Effect.LocalArtifactWrite, summary = "Attaches a gallery agent (an agent profile) to items of a plan; Hangar starts that agent with a brief naming its seat.")

    open val shapeGraph by call<PlanShapeRequest, JsonElement>(name = "shape", effect = Effect.ReadOnly, summary = "The reaktor-graph shape of the plans named in threads, or of every plan: a graph per plan with a child graph per component, a node per item wired by order and relations, and an In Reaktor graph with a node per file, symbol, module or graph an item links, each naming the atlas call that explores it.")

    open val archive by call<PlanArchiveRequest, JsonElement>(effect = Effect.LocalArtifactWrite, summary = "Archive completed (Done) and closed (Dropped) leaf items from a thread's plan into plans/archive/ so large multi-wave plans stay compact.")
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanListRequest")
data class PlanListRequest(
    @Describe("Worktree scope: current, related (sibling git worktrees, default), or all")
    @Schema(nullable = false)
    val scope: String = "related",
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanReader")
data class PlanReader(
    @Describe("Who makes the change") val kind: BoardActorKind,
    @Describe("The person's name, or the agent's seat") val name: String,
    @Describe("The writer's own session ref") @Schema(nullable = false) val session: String? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanReadRequest")
data class PlanReadRequest(
    @Describe("hangar:<conversation id>, claude:<session id>, codex:<session id> or agy:<conversation id>; your own session when left out") @Schema(nullable = false) val thread: String? = null,
    @Describe("The revision you last read. " + PlanBrief.News) @Schema(minimum = 0, nullable = false) val since: Long? = null,
    @Describe("Include the last 200 changes") val history: Boolean = false,
    @Schema(nullable = false) val by: PlanReader? = null,
    @Describe("Encoded UTF-8 answer budget in bytes, from 4096 up to the plan's cap. Defaults to the plan's budget and carries over on continuation.") @Schema(nullable = false) val budgetBytes: Int? = null,
    @Describe("Read this component and its descendants") @Schema(nullable = false) val frame: String? = null,
    @Describe("Pass the returned token by itself until complete is true. It keeps the plan and frame. A changed revision requires restarting.") @Schema(nullable = false) val continuation: String? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanScheduleRequest")
data class PlanScheduleRequest(
    @Describe("One plan; your authenticated session when left out") @Schema(nullable = false) val thread: String? = null,
    @Schema(nullable = false) val budgetBytes: Int? = null,
    @Schema(nullable = false) val frame: String? = null,
    @Schema(nullable = false) val continuation: String? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanScoreRequest")
data class PlanScoreRequest(
    @Describe("One plan; your authenticated session when left out") @Schema(nullable = false) val thread: String? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanNextRequest")
data class PlanNextRequest(
    @Describe("One plan, or every plan when left out") @Schema(nullable = false) val thread: String? = null,
    @Describe("The authenticated agent key or session; cannot select for another agent") @Schema(nullable = false) val agent: String? = null,
    @Describe("An attached seat held by this agent") @Schema(nullable = false) val seat: String? = null,
    @Describe("Atomically take the candidate as a lease, renewed by authenticated activity") val take: Boolean = false,
    @Describe("Only consider this item key in the named thread; the same readiness, seat and lease rules apply") @Schema(nullable = false) val item: String? = null,
    @Describe("Encoded UTF-8 answer budget; defaults to the plan's 64 KB budget, at most 256 KB") @Schema(nullable = false) val budgetBytes: Int? = null,
    @Describe("Read this component and its descendants") @Schema(nullable = false) val frame: String? = null,
    @Describe("Continue an answer at the same plan revision; a changed plan requires restarting") @Schema(nullable = false) val continuation: String? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanWriteRequest")
@Schema(emptyRequired = true)
data class PlanWriteRequest(
    @Describe("hangar:<conversation id>, claude:<session id>, codex:<session id> or agy:<conversation id>; your own session when left out") @Schema(nullable = false) val thread: String? = null,
    @Describe("The plan's name, the request in a few words") @Schema(nullable = false) val title: String? = null,
    @Describe("What done looks like") @Schema(nullable = false) val goal: String? = null,
    @Describe("add {key, title, detail, previews, kind, status, parent, after, refs, at, priority, reason, replacement}; update {item, title, detail, previews, kind, parent, root, refs, at, priority, reason, replacement}; detail is the shared Markdown note (up to 64000 characters). previews is a list of up to 20 {url, title} HTTP/HTTPS image URLs for the Results gallery (screenshots or diagrams, never websites); omit to keep existing previews, [] to clear them. status {item, status: Todo | Doing | Done | Dropped, reason, replacement, result}. When marking Done, include result {summary, files?} for work performed outside change.apply. Summarize what changed in up to 1000 characters and list up to 20 changed paths (500 characters each). The plan records the caller and time and keeps the latest report across status changes. Dropped requires a nonblank reason; replacement names another item on the plan. Priority is Low, Normal (default), High or Urgent; connect {from, to}, where to waits on from; disconnect {from, to}; relate {from, to, label}, where label says what passes between them, such as reads or calls; unrelate {from, to}; remove {item}; retire-seat {seat, reason} (person only, current base required; refuses bound runs, sessions or work in progress and retains seat history). kind is Component, Task, Check or Decision. Each op is an object with its type, such as {type: \"status\", item: \"api\", status: \"Done\"}")
    @Schema(openItems = true) val ops: List<JsonObject> = emptyList(),
    @Describe("The revision you read") @Schema(minimum = 0, nullable = false) val base: Long? = null,
    @Describe("Your seat when a person attached you to part of this plan") @Schema(nullable = false) val seat: String? = null,
    @Describe("A note to the others on this plan: kept in its log and delivered to them at their next step") @Schema(nullable = false) val message: String? = null,
    @Describe("Workspace-relative Markdown document under plans/, such as plans/launch.md. Headings with {#item-key} link to matching DAG items. Omit to keep the link; empty string unlinks it. Changing an existing plan's link requires its current base revision.") @Schema(nullable = false) val documentPath: String? = null,
    @Describe("Optional idempotency key; repeating the same requestId from the same writer returns the already-applied revision without re-applying") @Schema(nullable = false) val requestId: String? = null,
    @Describe("Per-plan Doing and read budgets; requires the current base and the plan owner") @Schema(nullable = false) val limits: PlanLimits? = null,
    @Describe("Shared Markdown document with {#item} anchors; current base required") @Schema(nullable = false) val documentText: String? = null,
    @Describe("One approval state for every view; a person changes it with the current base") @Schema(nullable = false) val approval: PlanApproval? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanArchiveRequest")
data class PlanArchiveRequest(
    @Describe("hangar:<conversation id>, claude:<session id>, codex:<session id> or agy:<conversation id>; your own session when left out") @Schema(nullable = false) val thread: String? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanAttachRequest")
data class PlanAttachRequest(
    @Describe("hangar:<conversation id>, claude:<session id>, codex:<session id> or agy:<conversation id>; your own session when left out") val thread: String,
    @Schema(itemsDescription = "An item id; the seat covers it and everything under it") val items: List<String>,
    @Describe("The agent profile id") val profile: String,
    @Describe("What the person wants from this agent, added to its brief") @Schema(nullable = false) val note: String? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.plan.PlanShapeRequest")
data class PlanShapeRequest(
    @Schema(nullable = false, itemsDescription = "A thread whose plan to include") val threads: List<String>? = null,
    @Schema(nullable = false) val by: PlanReader? = null,
    @Schema(nullable = false) val budgetBytes: Int? = null,
    @Schema(nullable = false) val frame: String? = null,
    @Schema(nullable = false) val continuation: String? = null,
)
