@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph

data class LawDrift(val sequence: Long, val verb: String, val witness: Witness)

/** Workspace invariants are mandatory. Owners may mount additional pure admission laws. */
class LawSet(vararg additional: Law) {
    val laws: List<Law> = listOf(
        Law(::lifecycle), Law(::acyclic), Law(::exclusive), Law(::acceptance),
    ) + additional

    /** Audit all transitions without publishing them. A broken seal still aborts replay. */
    fun shadow(
        entries: Iterable<JournalEntry>,
        from: Snapshot = Store.genesis(),
        rules: Rules = Rules.NONE,
    ): List<LawDrift> = buildList {
        val observe = Law { patch, before, after ->
            for (law in laws) {
                law.admit(patch, before, after)?.let { add(LawDrift(after.snapshot.sequence, patch.verb, it)) }
            }
            null
        }
        Store.replay(entries, from, laws = listOf(observe), rules = rules)
    }

    companion object {
        val Workspace = LawSet()

        /** Opt-in versioned commercial law set enforcing terms immutability, review integrity, and settlement proof. */
        val Commercial = LawSet(
            Law(::commercialTermsImmutable),
            Law(::commercialNoSelfDischarge),
            Law(::commercialSettlementRequired),
        )
    }
}

private val lifecycleGate = CommitmentLifecycle.commitmentLaw()

/** Historical imports materialise the initial state. They cannot reopen an existing commitment. */
private fun lifecycle(patch: Patch, before: View, after: View): Witness? {
    val row = after.snapshot.transition(after.snapshot.sequence)
    if (row?.actor == Store.ENGINE && row.commitment == null) {
        val debts = patch.writes.filterValues { it is Commits }
        if (patch.verb in setOf("import", "import-task-graphs") && debts.all { (id, value) ->
                before.read(id) == null && value is Commits && patch.imported(value)
            }
        ) return null
        if (patch.verb == "settle" && debts.all { (id, value) ->
                val prior = before.read(id) as? Commits
                val created = before.snapshot.createdAt(id)
                created != null && before.snapshot.transition(created)?.verb == "import" &&
                    value is Commits && value.state in LIVE && prior?.state in LIVE &&
                    prior?.copy(state = value.state) == value &&
                    (value.state == State.ACTIVE) == (value.terms.antecedent?.let(after::holds) != false)
            }
        ) return null
    }
    return lifecycleGate.admit(patch, before, after)
}

private fun Patch.imported(work: Commits): Boolean {
    val subject = work.terms.lease.singleOrNull() ?: return false
    val item = writes[subject] as? Subject ?: return false
    val delivered = writes[work.terms.consequent] as? Proposition ?: return false
    val ready = writes[work.terms.antecedent ?: return false] as? Proposition ?: return false
    val vocabulary = if (verb == "import") "plans" else "taskgraphs"
    return item.vocabulary.name == vocabulary && item.scope == work.scope && ready.scope == work.scope &&
        delivered.scope == work.scope && delivered.evidencePolicy?.subject == subject
}

private fun exclusive(patch: Patch, before: View, after: View): Witness? {
    val claims = HashMap<WorkId, WorkId>()
    for (id in patch.footprint) {
        val work = after.read(id) as? Commits ?: continue
        if (!work.holdsLease) continue
        for (key in work.terms.lease) {
            val prior = before.snapshot.leaseHolder(key)?.takeIf { it != id }
            val holder = prior?.let { after.read(it) as? Commits }
            if (claims.put(key, id) != null || holder?.holdsLease == true && key in holder.terms.lease) {
                return Witness(Clause.LEASE, key, id, reason = "exclusive lease already held on $key")
            }
        }
    }
    return null
}

private fun acceptance(patch: Patch, before: View, after: View): Witness? {
    for (id in patch.writes.keys) {
        val work = after.read(id) as? Commits ?: continue
        val prior = before.read(id) as? Commits ?: continue
        val closing = work.state == State.DISCHARGED && prior.state != State.DISCHARGED
        if (!closing && !(prior.acceptedAt == null && work.acceptedAt != null)) continue
        val terms = prior.terms
        val deemed = patch.verb == "deem" && terms.mayDeemWithoutProof && prior.inReview && after.now > prior.reviewEnds
        val ready = terms.antecedent?.let(after::holds) != false || patch.explicitAward(id, before, after)
        val accepted = deemed || after.accepted(terms) == Truth.HOLDS
        if (!ready || !accepted || closing && terms.followUp?.let(after::holds) == false) {
            return Witness(Clause.VALIDITY, terms.acceptanceQuery, id, reason = "unmet acceptance prerequisites for $id")
        }
    }
    return null
}

/** A dispute can be resolved before delivery only by the escrow's designated adjudicator. */
private fun Patch.explicitAward(id: WorkId, before: View, after: View): Boolean {
    if (verb != "settle" && verb != "transfer") return false
    val actor = after.snapshot.transition(after.snapshot.sequence)?.actor ?: return false
    return cites.any { hold ->
        val use = before.read(hold) as? Uses ?: return@any false
        val escrow = use.escrow ?: return@any false
        val paid = writes[hold] as? Uses ?: return@any false
        val decision = paid.disposition ?: return@any false
        use.commitment == id && use.disposition == null && paid.copy(disposition = null) == use &&
            decision.actor == actor && (actor == Store.ENGINE || actor == escrow.arbiter) &&
            decision.allocation.transferred == use.amount && decision.allocation.recipient == escrow.beneficiary
    }
}

private fun acyclic(patch: Patch, before: View, after: View): Witness? {
    val dependencies = mutableSetOf<WorkId>()
    val parts = mutableSetOf<WorkId>()
    for (id in patch.footprint) {
        when (val item = after.read(id)) {
            is Proposition -> dependencies.add(id)
            is Commits -> if (item.terms != (before.read(id) as? Commits)?.terms) dependencies.add(id)
            is Contributes -> parts.add(item.part)
            else -> Unit
        }
    }
    val loop = cycle(dependencies) { id -> after.dependencies(id) } ?: cycle(parts) { part ->
        after.incident(part).mapNotNull { edge ->
            (after.read(edge) as? Contributes)?.takeIf { it.part == part }?.whole
        }
    }
    return loop?.let { Witness(Clause.VALIDITY, it, reason = "dependency cycle at $it") }
}

private fun View.dependencies(id: WorkId): List<WorkId> = when (val item = read(id)) {
    is Commits -> with(item.terms) {
        listOfNotNull(antecedent, acceptanceQuery, followUp) + obligations.map { it.proposition }
    }
    is Proposition -> item.query.dependencies()
    else -> emptyList()
}

private fun QueryExpr.dependencies(): List<WorkId> = when (this) {
    is QueryExpr.Holds -> listOf(proposition)
    is QueryExpr.CommitmentState -> listOf(commitment)
    is QueryExpr.SettlementVerified -> listOf(subject)
    is QueryExpr.Attested -> listOfNotNull(report?.commitment)
    is QueryExpr.Not -> expr.dependencies()
    is QueryExpr.All -> items.flatMap { it.dependencies() }
    is QueryExpr.AnyOf -> items.flatMap { it.dependencies() }
    is QueryExpr.Quorum -> items.flatMap { it.dependencies() }
    else -> emptyList()
}

/** Only an edge reachable from a changed source can close a new cycle. */
private fun cycle(sources: Set<WorkId>, edges: (WorkId) -> List<WorkId>): WorkId? {
    val finished = HashSet<WorkId>()
    val path = HashSet<WorkId>()
    val stack = ArrayDeque<Pair<WorkId, Boolean>>()
    for (start in sources) {
        stack.addLast(start to false)
        while (stack.isNotEmpty()) {
            val (id, leaving) = stack.removeLast()
            if (leaving) {
                path.remove(id)
                finished.add(id)
                continue
            }
            if (id in finished) continue
            if (!path.add(id)) return id
            stack.addLast(id to true)
            for (child in edges(id)) stack.addLast(child to false)
        }
    }
    return null
}

private fun commercialTermsImmutable(patch: Patch, before: View, after: View): Witness? {
    for (id in patch.writes.keys) {
        val prior = before.read(id) as? Commits ?: continue
        val next = after.read(id) as? Commits ?: continue
        val priorPolicy = prior.terms.commercialPolicy ?: continue
        val nextPolicy = next.terms.commercialPolicy
        if (nextPolicy == null || nextPolicy.termsDigest != priorPolicy.termsDigest) {
            return Witness(Clause.VALIDITY, id, reason = "commercial terms digest is immutable after formation")
        }
    }
    return null
}

private fun commercialNoSelfDischarge(patch: Patch, before: View, after: View): Witness? {
    val actor = after.snapshot.transition(after.snapshot.sequence)?.actor ?: return null
    for (id in patch.writes.keys) {
        val prior = before.read(id) as? Commits ?: continue
        val next = after.read(id) as? Commits ?: continue
        if (prior.terms.commercialPolicy == null || !prior.terms.creditorDecides) continue
        if (prior.state != State.DISCHARGED && next.state == State.DISCHARGED &&
            prior.debtor != null && actor == prior.debtor
        ) {
            return Witness(Clause.AUTHORITY, id, reason = "debtor cannot self-discharge client-controlled commercial work")
        }
    }
    return null
}

private fun commercialSettlementRequired(patch: Patch, before: View, after: View): Witness? {
    for (id in patch.writes.keys) {
        val prior = before.read(id) as? Commits ?: continue
        val next = after.read(id) as? Commits ?: continue
        val policy = prior.terms.commercialPolicy ?: continue
        if (!policy.requireVerifiedSettlement || prior.terms.linkedWork == null) continue
        if (prior.state != State.DISCHARGED && next.state == State.DISCHARGED &&
            after.accepted(prior.terms) != Truth.HOLDS
        ) {
            return Witness(Clause.VALIDITY, prior.terms.acceptanceQuery, id, reason = "commercial payment requires verified settlement")
        }
    }
    return null
}
