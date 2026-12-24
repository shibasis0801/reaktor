package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.facets.PlanRows
import dev.shibasis.reaktor.conductor.workspace.plan.PlanCompletionReview
import dev.shibasis.reaktor.conductor.workspace.plan.PlanEntry
import dev.shibasis.reaktor.conductor.workspace.plan.PlanLedger
import dev.shibasis.reaktor.conductor.workspace.plan.PlanPolicy
import dev.shibasis.reaktor.conductor.workspace.plan.PlanReviewState
import dev.shibasis.reaktor.conductor.workspace.plan.PlanVocabulary
import dev.shibasis.reaktor.conductor.workspace.plan.originalAdder
import dev.shibasis.reaktor.work.graph.Attests
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Contributes
import dev.shibasis.reaktor.work.graph.Kind
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.ROOT
import dev.shibasis.reaktor.work.graph.Record
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.WorkId
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanMember")
internal data class PlanMember(
    val actor: BoardActor,
    val id: WorkId,
    val grant: WorkId,
    @OptIn(ExperimentalSerializationApi::class) @EncodeDefault(EncodeDefault.Mode.NEVER)
    val principal: String? = actor.principal,
)

internal fun Iterable<PlanMember>.resolvePlanMember(actor: BoardActor, recorded: Boolean = false): PlanMember? {
    val legacy = PlanLedger.legacyKey(actor)
    val principal = actor.principal
    if (principal != null) {
        firstOrNull { it.actor.kind == actor.kind && it.principal == principal }?.let { return it }
    }
    val exact = filter { PlanLedger.legacyKey(it.actor) == legacy && (principal == null || it.principal == null) }
    val aliases = if (exact.isEmpty() && principal == null && actor.kind == BoardActorKind.Agent &&
        actor.agent != null
    ) {
        filter { it.actor.kind == BoardActorKind.Agent && it.principal == null && it.actor.agent == actor.agent }
    } else {
        exact
    }
    if (recorded && principal == null) aliases.singleOrNull { it.actor.principal == null }?.let { return it }
    require(aliases.size <= 1 || recorded) { "The plan actor ${actor.name} is ambiguous without a principal" }
    return aliases.singleOrNull()
}

@Serializable
@SerialName("dev.shibasis.reaktor.conductor.workspace.PlanDocument")
internal data class PlanDocument(
    val metadata: WorkPlan,
    val root: WorkId,
    val entries: Map<String, PlanEntry>,
    val requests: Set<String> = emptySet(),
    val archive: WorkPlan? = null,
    val evidenceAuthors: Map<String, BoardActor> = emptyMap(),
    val visibleEvidence: Map<String, WorkId> = emptyMap(),
    val policy: PlanPolicy = PlanPolicy.Default,
    val adders: Map<String, BoardActor?> = emptyMap(),
    val reviews: List<PlanCompletionReview> = emptyList(),
    val reviewEvidence: Map<String, WorkId> = emptyMap(),
) {
    fun adder(item: String): BoardActor? = if (item in adders) adders[item] else metadata.originalAdder(item)

    fun pending(at: Snapshot, item: String): PlanCompletionReview? =
        reviews.lastOrNull { it.item == item && it.state == PlanReviewState.Pending }
            ?.takeIf { (entries[item]?.let { at[it.commitment] } as? Commits)?.inReview == true }

    fun project(at: Snapshot): WorkPlan {
        val done = entries.entries.associate { (key, entry) -> entry.done to key }
        return metadata.copy(
            items = metadata.items.map { item ->
                val entry = entries.getValue(item.id)
                val owed = entry.resolve(at)
                val status = owed.state.planStatus()
                val query = (at[entry.ready] as Proposition).query as QueryExpr.All
                val parent = (at[entry.contributes] as Contributes).whole
                item.copy(
                    status = status,
                    parent = done[parent],
                    after = query.items.mapNotNull { expr -> (expr as? QueryExpr.Holds)?.proposition?.let(done::get) },
                    lease = item.lease?.takeIf { status == PlanStatus.Doing && !owed.inReview },
                    completion = evidenceAuthors[item.id]?.takeUnless {
                        policy != PlanPolicy.Default &&
                            status != PlanStatus.Done
                    }?.let { author ->
                        val report = checkNotNull(visibleEvidence[item.id] ?: at.attestations(entry).maxByOrNull {
                            it.slot
                        }) { "Missing report for ${item.id}" }
                        val claim = at[report] as? Attests
                        check(claim != null && claim.proposition == entry.delivered && entry.subject in claim.about) {
                            "Missing or misbound report for ${item.id}"
                        }
                        checkNotNull(at.completion(report, author)) { "Missing completion evidence" }
                    },
                )
            }
        )
    }

    companion object {
        fun from(
            at: Snapshot, plan: WorkPlan, root: WorkId, entries: Map<String, PlanEntry>,
            requests: Set<String> = emptySet(),
            archive: WorkPlan? = null, policy: PlanPolicy = PlanPolicy.Default, adders: Map<String, BoardActor?> = emptyMap(),
            reviews: List<PlanCompletionReview> = emptyList(), reviewEvidence: Map<String, WorkId> = emptyMap(),
        ) = PlanDocument(
            plan.copy(
                items = plan.items.map {
                    it.copy(status = PlanStatus.Todo, parent = null, after = emptyList(), completion = null)
                }
            ),
            root,
            entries,
            requests,
            archive,
            plan.items.mapNotNull { item -> item.completion?.let { item.id to it.by } }.toMap(),
            plan.items.mapNotNull { item ->
                val wanted = item.completion ?: return@mapNotNull null
                val approved = reviews.lastOrNull {
                    it.item == item.id && it.state == PlanReviewState.Approved &&
                        it.report == wanted
                }
                val id = approved?.let { reviewEvidence[it.id] }
                    ?: at.attestations(entries.getValue(item.id)).filter {
                        at.completion(it, wanted.by) == wanted
                    }.maxByOrNull { it.slot }
                    ?: error("The completion of ${item.id} is missing its evidence")
                item.id to id
            }.toMap(),
            policy,
            adders,
            reviews,
            reviewEvidence,
        )
    }
}

internal object PlanData {
    fun root(at: Snapshot): WorkId? = at.childScope(ROOT, "plans")

    fun member(scope: WorkId, member: PlanMember) = Subject(
        Kind.STATE, PlanLedger.key(member.actor), PlanVocabulary, "Intent",
        ConductorJson.encodeToJsonElement(PlanMember.serializer(), member), scope, address = "plan-party:${PlanLedger.key(member.actor)}",
    )

    fun documents(at: Snapshot): Sequence<Triple<WorkId, WorkId, PlanDocument>> =
        at.subjectsIn("plan-document")
            .filter { (_, subject) ->
                subject.vocabulary == PlanVocabulary && subject.address?.startsWith("plan-document:") == true
            }.map { (id, subject) ->
                Triple(id, subject.scope, PlanRows.read(at, subject))
            }

    fun document(at: Snapshot, thread: String): Triple<WorkId, WorkId, PlanDocument>? =
        at.subjectsAt("plan-document:$thread").firstOrNull { (_, subject) ->
            subject.vocabulary == PlanVocabulary
        }?.let { (id, subject) ->
            Triple(id, subject.scope, PlanRows.read(at, subject))
        }

    fun memberRows(at: Snapshot): Sequence<Pair<WorkId, PlanMember>> =
        at.subjectsIn("plan-party")
            .filter { (_, subject) ->
                subject.vocabulary == PlanVocabulary && subject.address?.startsWith("plan-party:") == true
            }.map { (row, subject) ->
                row to ConductorJson.decodeFromJsonElement(PlanMember.serializer(), requireNotNull(subject.extent))
            }

    fun members(at: Snapshot): Sequence<PlanMember> = memberRows(at).map { it.second }

    fun people(at: Snapshot): Map<WorkId, BoardActor> = members(at).associate { it.id to it.actor }
}

internal fun Snapshot.attestations(entry: PlanEntry): Sequence<WorkId> = incident(entry.delivered).asSequence().filter {
        id
    ->
    (get(id) as? Attests)?.proposition == entry.delivered
}

private fun Snapshot.completion(id: WorkId, author: BoardActor): PlanCompletion? {
    val claim = get(id) as? Attests ?: return null
    val receipt = get(claim.evidence) as? Record ?: return null
    val record = if (claim.provenance == null) receipt else {
        claim.about.mapNotNull { get(it) as? Record }.singleOrNull() ?: return null
    }
    if (record.scope != claim.scope || receipt.scope != claim.scope) return null
    val files = claim.about.mapNotNull { id ->
        (get(id) as? Subject)?.address?.takeIf { it.startsWith("file:") }?.removePrefix("file:")
    }
    return PlanCompletion(record.content, files, author, record.at)
}

internal fun State.planStatus() = when (this) {
    State.PROPOSED, State.CANCELLED, State.DECLINED -> PlanStatus.Todo
    State.CONDITIONAL, State.ACTIVE, State.VIOLATED -> PlanStatus.Doing
    State.DISCHARGED -> PlanStatus.Done
    State.RELEASED -> PlanStatus.Dropped
}
