@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.analysis.PathOrder
import dev.shibasis.reaktor.work.graph.analysis.criticalPath
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

data class Eta(val commitment: WorkId, val estimate: Long?, val elapsed: Long, val remaining: Long?)

data class GraphEta(val open: Int, val unestimated: Int, val remaining: Long, val critical: Long, val criticalPath: List<WorkId>)

data class Usage(val byResource: Map<String, Long>, val byCommitment: Map<WorkId, Map<String, Long>>)

data class Retrospective(
    val scope: WorkId,
    val discharged: List<WorkId>,
    val onTime: List<WorkId>,
    val percentComplete: Double?,
    val violated: List<WorkId>,
    val atRisk: List<WorkId>,
    val escalated: List<WorkId>,
    val reopened: List<WorkId>,
    val reversedDecisions: List<WorkId>,
    val wasted: Map<String, Long>,
    val waited: Map<WorkId, Long>,
)

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.CommitmentHistory")
data class CommitmentHistory(
    val firstCommit: Long? = null,
    val firstActivation: Long? = null,
    val lastActivation: Long? = null,
    val broken: Boolean = false,
    val reopened: Boolean = false,
) {
    internal fun after(transition: Transition): CommitmentHistory = when (transition.verb) {
        "commit" -> if (firstCommit == null) copy(firstCommit = transition.at) else this
        "activate" -> copy(firstActivation = firstActivation ?: transition.at, lastActivation = transition.at)
        "miss", "violate", "fail" -> if (broken) this else copy(broken = true)
        "amend" -> if (broken && !reopened) copy(reopened = true) else this
        else -> this
    }
}

fun Snapshot.activatedAt(c: WorkId): Long? {
    val x = get(c) as? Commits ?: return null
    if (x.state == State.PROPOSED || x.state == State.CONDITIONAL || x.state == State.DECLINED) return null
    val history = commitmentHistory(c)
    return history.lastActivation ?: history.firstCommit
}

internal fun Snapshot.durationMedians(): Map<String, Long> {
    val samples = HashMap<String, MutableList<Long>>()
    for ((id, work) in all<Commits>()) {
        if (work.state != State.DISCHARGED) continue
        val end = work.closedAt ?: continue
        val start = activatedAt(id) ?: continue
        samples.getOrPut(work.terms.category) { ArrayList() }.add(end - start)
    }
    return samples.mapValues { (_, values) ->
        values.sort()
        values[values.size / 2]
    }
}

fun Snapshot.typicalMillis(category: String): Long? = medians[category]

fun Snapshot.eta(c: WorkId, now: Long): Eta {
    val x = get(c) as? Commits ?: refuse(c, "$c is not a commitment")
    val estimate = x.terms.estimatedMillis ?: typicalMillis(x.terms.category)
    val elapsed = activatedAt(c)?.let { now - it }?.coerceAtLeast(0) ?: 0
    val remaining = when {
        x.state !in OPEN -> 0L
        estimate == null -> null
        else -> maxOf(0, estimate - elapsed)
    }
    return Eta(c, estimate, elapsed, remaining)
}

private fun Snapshot.partCommitments(open: Map<WorkId, Commits>): Map<WorkId, List<WorkId>> {
    val parts = parts()
    if (parts.isEmpty()) return emptyMap()
    val byOutcome = HashMap<WorkId, List<WorkId>>()
    fun commitments(part: WorkId): List<WorkId> = byOutcome.getOrPut(part) {
        incident(part).filter { open[it]?.terms?.consequent == part }
    }
    return parts.mapValues { (_, children) -> children.distinct().flatMap(::commitments).sortedBy { it.slot } }
}

fun Snapshot.graphEta(now: Long, scope: WorkId = ROOT): GraphEta {
    val scopes = HashMap<WorkId, Boolean>()
    val open = all<Commits>().filter { (_, work) ->
        work.state in OPEN && scopes.getOrPut(work.scope) { within(work.scope, scope) }
    }.toMap()
    val parts = partCommitments(open)
    val remaining = open.keys.associateWith { eta(it, now).remaining }
    val path = criticalPath(open.keys, PathOrder.Encounter, { remaining[it] ?: 0L }) { id ->
        val observed = observedBy(id)
        val children = parts[open.getValue(id).terms.consequent].orEmpty()
        if (observed.isEmpty() && children.isEmpty()) return@criticalPath emptyList()
        val inputs = LinkedHashSet<WorkId>()
        for (predicate in observed) if (predicate.id in open) inputs.add(predicate.id)
        inputs.addAll(children)
        inputs.remove(id)
        inputs.toList()
    }
    return GraphEta(
        open = open.size,
        unestimated = remaining.values.count { it == null },
        remaining = remaining.values.sumOf { it ?: 0L },
        critical = path.duration,
        criticalPath = path.items,
    )
}

fun Snapshot.usage(prefixes: Set<String> = setOf("tokens:", "wall-ms")): Usage {
    val byResource = LinkedHashMap<String, Long>()
    val byCommitment = LinkedHashMap<WorkId, MutableMap<String, Long>>()
    for ((_, use) in all<Uses>()) {
        val name = (get(use.resource) as? Resource)?.name ?: continue
        if (prefixes.none { name.startsWith(it) }) continue
        byResource[name] = (byResource[name] ?: 0L) + (use.disposition?.allocation?.debit ?: use.amount)
        val mine = byCommitment.getOrPut(use.commitment) { LinkedHashMap() }
        mine[name] = (mine[name] ?: 0L) + (use.disposition?.allocation?.debit ?: use.amount)
    }
    return Usage(byResource, byCommitment)
}

fun Snapshot.retrospective(scope: WorkId, now: Long): Retrospective {
    val inside = all<Commits>().filter { (_, x) -> within(x.scope, scope) }.toList()
    val ids = inside.mapTo(HashSet()) { it.first }
    val discharged = inside.filter { it.second.state == State.DISCHARGED }.map { it.first }
    val onTime = inside.filter { (_, x) -> x.state == State.DISCHARGED && (x.closedAt ?: NEVER) <= x.terms.deadline }.map { it.first }
    val due = inside.filter { (_, x) -> x.scored && x.terms.deadline <= now }
    val reopened = inside.map { it.first }.filter { commitmentHistory(it).reopened }
    val decisions = all<Decides>().filter { (_, d) -> within(d.scope, scope) }.toList()
    val superseded = decisions.mapNotNull { it.second.supersedes }.distinct()
    val wasted = LinkedHashMap<String, Long>()
    for ((_, use) in all<Uses>()) {
        val x = get(use.commitment) as? Commits ?: continue
        if (use.commitment !in ids || x.state !in WITHDRAWN) continue
        val name = (get(use.resource) as? Resource)?.name ?: continue
        wasted[name] = (wasted[name] ?: 0L) + (use.disposition?.allocation?.debit ?: use.amount)
    }
    val waited = inside.mapNotNull { (c, _) ->
        val history = commitmentHistory(c)
        val committed = history.firstCommit ?: return@mapNotNull null
        val activated = history.firstActivation ?: return@mapNotNull null
        c to (activated - committed)
    }.toMap()
    return Retrospective(
        scope = scope,
        discharged = discharged,
        onTime = onTime,
        percentComplete = if (due.isEmpty()) null else due.count { (_, x) -> x.state == State.DISCHARGED && (x.closedAt ?: NEVER) <= x.terms.deadline }.toDouble() / due.size,
        violated = inside.filter { it.second.state == State.VIOLATED || it.second.lateCancellation }.map { it.first },
        atRisk = inside.filter { it.second.atRisk }.map { it.first },
        escalated = inside.filter { it.second.escalation != null }.map { it.first },
        reopened = reopened,
        reversedDecisions = superseded,
        wasted = wasted,
        waited = waited,
    )
}
