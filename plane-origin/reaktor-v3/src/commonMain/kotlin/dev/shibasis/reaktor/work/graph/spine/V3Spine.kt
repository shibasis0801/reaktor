package dev.shibasis.reaktor.work.graph.spine

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Independence
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Truth

enum class V3KernelBackend { Auto, NativeCpp, PureKotlin }

object V3Spec {
    const val ABI_VERSION: Int = 1
    const val FINGERPRINT: Long = -132239794410665975L
    const val OK: Int = 0
    const val ERR_INVALID_ARGUMENT: Int = 1
    const val ERR_CAPACITY_EXCEEDED: Int = 2
    const val ERR_CYCLE_DETECTED: Int = 3
    const val ERR_INVALID_HOLD: Int = 4
    const val ERR_AUTHORITY_DENIED: Int = 5
    const val ERR_LAW_DENIED: Int = 6
    const val ERR_INTERNAL: Int = 7
}

enum class GrantAttenuationReason(val wireCode: Int) {
    OK(0),
    RIGHTS_ESCALATION(1),
    SCOPE_ESCAPE(2),
    EXPIRY_ESCALATION(3),
    RULE_RELAXATION(4),
    NEGATIVE_BUDGET(5),
    BUDGET_EXCEEDED(6),
    PARENT_NOT_LIVE(7);

    companion object {
        fun fromWireCode(code: Int): GrantAttenuationReason =
            entries.firstOrNull { it.wireCode == code } ?: RIGHTS_ESCALATION
    }
}

data class IntervalHold(val amount: Long, val from: Long, val until: Long)

data class SweepOutcome(val peakLoad: Long, val exceeded: Boolean)

data class AttestationCandidate(
    val slot: Int,
    val storedIndependence: Independence,
    val reDerivedIndependence: Independence,
    val verdict: Truth,
    val withdrawn: Boolean = false,
    val stale: Boolean = false,
    val verifierEligible: Boolean = true,
    val atRevision: Long = 0L,
)

data class AttestationRankOutcome(
    val found: Boolean,
    val verdict: Truth,
    val effectiveIndependence: Independence,
    val winningSlot: Int,
)

data class ScopeNode(val id: Int, val parentId: Int?)

data class GrantLink(
    val id: Int,
    val parentId: Int?,
    val expiry: Long,
    val revoked: Boolean = false,
    val conditionHolds: Boolean = true,
)

data class GrantAttenuationRequest(
    val parentRightsMask: Int,
    val childRightsMask: Int,
    val parentLive: Boolean,
    val scopeWithin: Boolean,
    val parentRuleIsAuthority: Boolean,
    val rulesEqual: Boolean,
    val parentExpiry: Long,
    val childExpiry: Long,
    val parentBudget: Long = 0L,
    val parentSpent: Long = 0L,
    val liveChildrenBudgetSum: Long = 0L,
    val deadChildrenSpendSum: Long = 0L,
    val childRequestedBudget: Long = 0L,
)

data class GrantAttenuationOutcome(
    val allowed: Boolean,
    val reason: GrantAttenuationReason,
    val remainingBudget: Long,
)

data class ResourceCapacity(val id: Int, val capacity: Long)

data class SnapshotHold(
    val resourceId: Int,
    val commitmentState: State,
    val amount: Long,
    val from: Long,
    val until: Long,
)

data class SnapshotState(
    val revision: Long,
    val scopes: List<ScopeNode>,
    val resources: List<ResourceCapacity>,
    val holds: List<SnapshotHold>,
)

data class AdmitProposal(
    val now: Long,
    val scopeWrites: List<ScopeNode> = emptyList(),
    val resourceWrites: List<ResourceCapacity> = emptyList(),
    val holdWrites: List<SnapshotHold> = emptyList(),
    val laws: AdmissionLaws = AdmissionLaws(),
)

data class AdmissionLaws(
    val guardHolds: Boolean = true,
    val fresh: Boolean = true,
    val authorized: Boolean = true,
    val leaseHolds: Boolean = true,
) {
    internal fun failedMask(): Int {
        var mask = 0
        if (!guardHolds) mask = mask or (1 shl Clause.GUARD.ordinal)
        if (!fresh) mask = mask or (1 shl Clause.FRESHNESS.ordinal)
        if (!authorized) mask = mask or (1 shl Clause.AUTHORITY.ordinal)
        if (!leaseHolds) mask = mask or (1 shl Clause.LEASE.ordinal)
        return mask
    }
}

data class AdmitOutcome(
    val statusCode: Int,
    val refusalClause: Clause,
    val nextRevision: Long,
)

fun Set<Right>.toRightsMask(): Int = fold(0) { mask, right -> mask or (1 shl right.ordinal) }

interface V3Spine {
    val backend: V3KernelBackend

    fun validateHold(amount: Long, from: Long, until: Long): Boolean

    fun sweepPeakLoad(holds: List<IntervalHold>, from: Long, until: Long, capacity: Long): SweepOutcome

    fun rankAttestations(
        candidates: List<AttestationCandidate>,
        minIndependence: Independence,
        requireFresh: Boolean,
    ): AttestationRankOutcome

    fun checkGrantAttenuation(request: GrantAttenuationRequest): GrantAttenuationOutcome

    fun grantChainLive(links: List<GrantLink>, headId: Int, now: Long): Boolean

    fun hasScopeCycle(nodes: List<ScopeNode>): Boolean

    fun scopeWithin(nodes: List<ScopeNode>, scopeId: Int, ancestorId: Int): Boolean

    fun admitSnapshot(base: SnapshotState, proposal: AdmitProposal): AdmitOutcome

    companion object {
        private val native by lazy(::nativeV3Spine)

        fun select(backend: V3KernelBackend = V3KernelBackend.Auto): V3Spine = when (backend) {
            V3KernelBackend.Auto -> native ?: PureV3Spine

            V3KernelBackend.NativeCpp ->
                checkNotNull(native) { "A compatible libreaktor_v3 native library is unavailable" }

            V3KernelBackend.PureKotlin -> PureV3Spine
        }
    }
}

object PureV3Spine : V3Spine {
    override val backend: V3KernelBackend = V3KernelBackend.PureKotlin

    private val openOrViolated = setOf(State.PROPOSED, State.CONDITIONAL, State.ACTIVE, State.VIOLATED)

    override fun validateHold(amount: Long, from: Long, until: Long): Boolean = amount > 0L && from < until

    override fun sweepPeakLoad(holds: List<IntervalHold>, from: Long, until: Long, capacity: Long): SweepOutcome {
        require(capacity >= 0L) { "Resource capacity must be non-negative" }
        if (from >= until) return SweepOutcome(0L, false)
        val events = holds
            .filter { it.amount > 0L && it.from < it.until && it.from < until && from < it.until }
            .flatMap { listOf(maxOf(from, it.from) to it.amount, minOf(until, it.until) to -it.amount) }
            .sortedWith(compareBy<Pair<Long, Long>> { it.first }.thenBy { it.second })
        var load = 0L
        var peak = 0L
        for ((_, delta) in events) {
            if (delta > capacity - load) return SweepOutcome(capacity, true)
            load += delta
            if (load > peak) peak = load
        }
        return SweepOutcome(peak, false)
    }

    override fun rankAttestations(
        candidates: List<AttestationCandidate>,
        minIndependence: Independence,
        requireFresh: Boolean,
    ): AttestationRankOutcome {
        var best: Pair<AttestationCandidate, Independence>? = null
        for (candidate in candidates) {
            val effective = eligibleEffectiveIndependence(candidate, minIndependence, requireFresh) ?: continue
            if (best == null || isBetterAttestation(candidate, effective, best.first, best.second)) {
                best = candidate to effective
            }
        }
        val winner = best ?: return AttestationRankOutcome(false, Truth.UNKNOWN, minIndependence, -1)
        return AttestationRankOutcome(true, winner.first.verdict, winner.second, winner.first.slot)
    }

    private fun eligibleEffectiveIndependence(
        candidate: AttestationCandidate,
        minIndependence: Independence,
        requireFresh: Boolean,
    ): Independence? {
        if (candidate.withdrawn || !candidate.verifierEligible) return null
        val effective = minOf(candidate.storedIndependence, candidate.reDerivedIndependence)
        if (effective < minIndependence || (requireFresh && candidate.stale)) return null
        return effective
    }

    override fun checkGrantAttenuation(request: GrantAttenuationRequest): GrantAttenuationOutcome {
        val structural = checkStructuralGrantRules(request)
        if (structural != null) return GrantAttenuationOutcome(false, structural, 0L)
        if (hasNegativeBudgetField(request)) {
            return GrantAttenuationOutcome(false, GrantAttenuationReason.NEGATIVE_BUDGET, 0L)
        }
        var remaining = (request.parentBudget - request.parentSpent).coerceAtLeast(0L)
        remaining -= minOf(request.liveChildrenBudgetSum, remaining)
        remaining -= minOf(request.deadChildrenSpendSum, remaining)
        if (request.childRequestedBudget > remaining) {
            return GrantAttenuationOutcome(false, GrantAttenuationReason.BUDGET_EXCEEDED, remaining)
        }
        return GrantAttenuationOutcome(true, GrantAttenuationReason.OK, remaining - request.childRequestedBudget)
    }

    override fun hasScopeCycle(nodes: List<ScopeNode>): Boolean =
        scopeMapHasCycle(nodes.associate { it.id to it.parentId })

    override fun grantChainLive(links: List<GrantLink>, headId: Int, now: Long): Boolean {
        val index = links.associateBy { it.id }
        var current = headId
        repeat(index.size) {
            val link = index[current] ?: return false
            if (link.revoked || !link.conditionHolds || now >= link.expiry) return false
            current = link.parentId ?: return true
        }
        return false
    }

    override fun scopeWithin(nodes: List<ScopeNode>, scopeId: Int, ancestorId: Int): Boolean {
        val parents = nodes.associate { it.id to it.parentId }
        var current = scopeId
        var within = false
        repeat(parents.size) {
            if (current !in parents) return false
            within = within || current == ancestorId
            current = parents[current] ?: return within
        }
        return false
    }

    override fun admitSnapshot(base: SnapshotState, proposal: AdmitProposal): AdmitOutcome {
        if (proposal.holdWrites.any { !validateHold(it.amount, it.from, it.until) }) {
            return AdmitOutcome(V3Spec.ERR_INVALID_HOLD, Clause.VALIDITY, 0L)
        }
        val mergedScopes = base.scopes.associate { it.id to it.parentId }.toMutableMap()
        proposal.scopeWrites.forEach { mergedScopes[it.id] = it.parentId }
        val hasMissing = mergedScopes.values.any { parent -> parent != null && parent !in mergedScopes }
        if (hasMissing || scopeMapHasCycle(mergedScopes)) {
            return AdmitOutcome(V3Spec.ERR_CYCLE_DETECTED, Clause.AUTHORITY, 0L)
        }
        return admitResourcesAndHolds(base, proposal)
    }

    private fun admitResourcesAndHolds(base: SnapshotState, proposal: AdmitProposal): AdmitOutcome {
        if (proposal.resourceWrites.any { it.capacity < 0L }) {
            return AdmitOutcome(V3Spec.ERR_INVALID_ARGUMENT, Clause.VALIDITY, 0L)
        }
        val resources = base.resources.associate { it.id to it.capacity }.toMutableMap()
        proposal.resourceWrites.forEach { resources[it.id] = it.capacity }
        val touched = proposal.resourceWrites.mapTo(HashSet()) { it.id }
        proposal.holdWrites.mapTo(touched) { it.resourceId }
        if (touched.any { (resources[it] ?: -1L) < 0L }) {
            return AdmitOutcome(V3Spec.ERR_INVALID_ARGUMENT, Clause.VALIDITY, 0L)
        }
        firstLawRefusal(proposal.laws)?.let { return it }
        val liveByResource = (base.holds + proposal.holdWrites).asSequence()
            .filter { it.resourceId in touched && proposal.now < it.until && it.commitmentState in openOrViolated }
            .groupBy { it.resourceId }
        for ((id, live) in liveByResource) {
            val intervals = live.map { IntervalHold(it.amount, it.from, it.until) }
            val from = live.minOf { it.from }
            val until = live.maxOf { it.until }
            val result = sweepPeakLoad(intervals, from, until, resources.getValue(id))
            if (result.exceeded) return AdmitOutcome(V3Spec.ERR_CAPACITY_EXCEEDED, Clause.AUTHORITY, 0L)
        }
        if (!proposal.laws.leaseHolds) return AdmitOutcome(V3Spec.ERR_LAW_DENIED, Clause.LEASE, 0L)
        return AdmitOutcome(V3Spec.OK, Clause.VALIDITY, base.revision + 1L)
    }

    private fun firstLawRefusal(laws: AdmissionLaws): AdmitOutcome? = when {
        !laws.guardHolds -> AdmitOutcome(V3Spec.ERR_LAW_DENIED, Clause.GUARD, 0L)
        !laws.fresh -> AdmitOutcome(V3Spec.ERR_LAW_DENIED, Clause.FRESHNESS, 0L)
        !laws.authorized -> AdmitOutcome(V3Spec.ERR_AUTHORITY_DENIED, Clause.AUTHORITY, 0L)
        else -> null
    }

    private fun isBetterAttestation(
        candidate: AttestationCandidate,
        effective: Independence,
        current: AttestationCandidate,
        currentEff: Independence,
    ): Boolean = when {
        effective != currentEff -> effective > currentEff
        candidate.atRevision != current.atRevision -> candidate.atRevision > current.atRevision
        else -> candidate.slot > current.slot
    }

    private fun checkStructuralGrantRules(request: GrantAttenuationRequest): GrantAttenuationReason? {
        val actForBit = 1 shl Right.ACT_FOR.ordinal
        val checkedRights = request.childRightsMask and actForBit.inv()
        return when {
            !request.parentLive -> GrantAttenuationReason.PARENT_NOT_LIVE
            (checkedRights and request.parentRightsMask.inv()) != 0 -> GrantAttenuationReason.RIGHTS_ESCALATION
            !request.scopeWithin -> GrantAttenuationReason.SCOPE_ESCAPE
            request.childExpiry > request.parentExpiry -> GrantAttenuationReason.EXPIRY_ESCALATION
            !request.parentRuleIsAuthority && !request.rulesEqual -> GrantAttenuationReason.RULE_RELAXATION
            else -> null
        }
    }

    private fun hasNegativeBudgetField(request: GrantAttenuationRequest): Boolean =
        request.childRequestedBudget < 0L ||
            request.parentBudget < 0L ||
            request.parentSpent < 0L ||
            request.liveChildrenBudgetSum < 0L ||
            request.deadChildrenSpendSum < 0L

    private fun scopeMapHasCycle(parents: Map<Int, Int?>): Boolean {
        val visited = HashSet<Int>()
        val path = HashSet<Int>()
        for (start in parents.keys) {
            path.clear()
            var current: Int? = start
            while (current != null && current !in visited) {
                if (!path.add(current)) return true
                current = parents[current]
            }
            visited.addAll(path)
        }
        return false
    }
}

internal expect fun nativeV3Spine(): V3Spine?
