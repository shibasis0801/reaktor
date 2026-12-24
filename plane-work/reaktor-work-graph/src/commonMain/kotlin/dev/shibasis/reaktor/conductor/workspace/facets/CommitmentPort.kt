package dev.shibasis.reaktor.conductor.workspace.facets

import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Proposition
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.WorkId

/** Both boards project the same obligation. A stale facet cannot attach a different item's evidence. */
internal interface CommitmentPort {
    val subject: WorkId
    val ready: WorkId
    val delivered: WorkId
    val commitment: WorkId

    fun resolve(at: Snapshot): Commits {
        val owed = checkNotNull(at[commitment] as? Commits) { "Missing commitment $commitment" }
        check(owed.terms.consequent == delivered && owed.terms.antecedent == ready && subject in owed.terms.lease)
        check((at[subject] as? Subject)?.scope == owed.scope)
        check((at[ready] as? Proposition)?.scope == owed.scope && (at[delivered] as? Proposition)?.scope == owed.scope)
        return owed
    }
}
