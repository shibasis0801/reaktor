package dev.shibasis.reaktor.work.graph.lifecycle

import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.InternalV3Api
import dev.shibasis.reaktor.work.graph.NEVER
import dev.shibasis.reaktor.work.graph.Patch
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.View
import dev.shibasis.reaktor.work.graph.WorkId

@OptIn(InternalV3Api::class)
internal fun reopenClaim(view: View, c: WorkId, x: Commits, verb: String): Patch {
    val owed = x.copy(
        terms = x.terms.copy(debtor = null), state = State.PROPOSED,
        consented = true, inReview = false, reviewSince = null, atRisk = false, pending = null, escalation = null,
        acceptedAt = null, cureSince = null, nextCheck = NEVER,
    )
    // Invalidate prior claim evidence without replacing a subject's domain data with a counter.
    val scopes = x.terms.lease.associateWith { id -> view.get<Subject>(id) }
    return Patch(verb, scopes + (c to owed), commitment = c, exempt = setOf(c)).asVerb()
}
