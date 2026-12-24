package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.entry
import dev.shibasis.reaktor.work.graph.Contributes
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.EvidenceKind
import dev.shibasis.reaktor.work.graph.EvidencePolicy
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.QueryExpr
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Store
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.address
import dev.shibasis.reaktor.work.graph.verifiedProposition

internal object PlanStructure {
    fun delivery(title: String, scope: WorkId, id: WorkId, subject: WorkId) = verifiedProposition(
        title, scope, id, EvidencePolicy(Store.ENGINE, subject, subject.address(), EvidenceKind.RECEIPT),
    )

    fun elements(
        plan: WorkPlan,
        scope: WorkId,
        root: WorkId,
        entries: Map<String, PlanEntry>,
        put: (WorkId, Element) -> Unit,
    ) {
        val leaves = plan.leaves().mapTo(HashSet()) { it.id }
        fun done(id: String): QueryExpr = entries[id]?.let { QueryExpr.Holds(it.done) } ?: QueryExpr.Const(Truth.FAILS)
        val template = plan.template()
        template.steps.forEach { step ->
            val item = requireNotNull(plan.item(step.key))
            val entry = entries.getValue(step.key)
            val parent = step.parent?.let(entries::get)
            val needs = step.needs?.references().orEmpty().map(::done)
            put(entry.delivered, delivery(item.title, scope, entry.delivered, entry.subject))
            put(entry.ready, Proposition("${item.id} may start", scope,
                query = QueryExpr.All(needs + listOfNotNull(parent?.let { QueryExpr.Holds(it.ready) }))))
            put(entry.done, Proposition("${item.id} is done", scope,
                query = rollup(entry.commitment, plan.under(item.id).minus(item.id).filter(leaves::contains).map { entries.getValue(it).commitment })))
            put(entry.contributes, Contributes(entry.done, parent?.done ?: root, scope))
        }
        val roots = template.steps.filter { it.parent?.let(entries::containsKey) != true }
        put(root, Proposition(template.name, scope, query = QueryExpr.All(roots.map { top ->
            entries.getValue(top.key).let { QueryExpr.AnyOf(listOf(QueryExpr.Holds(it.done), QueryExpr.CommitmentState(it.commitment, setOf(State.RELEASED)))) }
        })))
    }

    private fun rollup(own: WorkId, leaves: List<WorkId>): QueryExpr {
        fun discharged(c: WorkId) = QueryExpr.CommitmentState(c, setOf(State.DISCHARGED))
        fun dropped(c: WorkId) = QueryExpr.CommitmentState(c, setOf(State.RELEASED))
        if (leaves.isEmpty()) return discharged(own)
        val closed = QueryExpr.All(leaves.map { QueryExpr.AnyOf(listOf(discharged(it), dropped(it))) } + QueryExpr.AnyOf(leaves.map(::discharged)))
        return QueryExpr.All(listOf(QueryExpr.Not(dropped(own)), QueryExpr.AnyOf(listOf(discharged(own), closed))))
    }
}
