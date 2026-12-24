package dev.shibasis.reaktor.work.graph.spine

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Independence
import dev.shibasis.reaktor.work.graph.Right
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Truth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class V3DualBackendTest {
    private val pure: V3Spine = V3Spine.select(V3KernelBackend.PureKotlin)

    private fun activeBackends(): List<V3Spine> {
        val auto = V3Spine.select()
        val configured = System.getProperty("reaktor.v3.library") ?: System.getenv("REAKTOR_V3_LIBRARY")
        if (!configured.isNullOrBlank()) assertEquals(V3KernelBackend.NativeCpp, auto.backend)
        return listOf(pure, auto).distinctBy { it.backend }
    }

    @Test
    fun liveChainAndAdmissionLawOrderMatchAcrossBackends() {
        val links = listOf(GrantLink(-1, null, 10L), GrantLink(2, -1, 20L))
        val base = SnapshotState(1L, emptyList(), emptyList(), emptyList())
        val refusalOrder = listOf(
            AdmissionLaws(false, false, false, false) to AdmitOutcome(V3Spec.ERR_LAW_DENIED, Clause.GUARD, 0L),
            AdmissionLaws(true, false, false, false) to AdmitOutcome(V3Spec.ERR_LAW_DENIED, Clause.FRESHNESS, 0L),
            AdmissionLaws(true, true, false, false) to AdmitOutcome(V3Spec.ERR_AUTHORITY_DENIED, Clause.AUTHORITY, 0L),
            AdmissionLaws(leaseHolds = false) to AdmitOutcome(V3Spec.ERR_LAW_DENIED, Clause.LEASE, 0L),
        )
        for (spine in activeBackends()) {
            assertTrue(spine.grantChainLive(links, 2, 9L))
            assertFalse(spine.grantChainLive(links, 2, 10L))
            assertFalse(spine.grantChainLive(links.drop(1), 2, 9L))
            assertFalse(spine.grantChainLive(listOf(links[0].copy(revoked = true), links[1]), 2, 9L))
            assertFalse(spine.grantChainLive(listOf(links[0].copy(conditionHolds = false), links[1]), 2, 9L))
            for ((laws, expected) in refusalOrder) {
                assertEquals(expected, spine.admitSnapshot(base, AdmitProposal(now = 9L, laws = laws)))
            }
        }
    }

    @Test
    fun sweepLinePeakLoadAndHoldValidationMatchAcrossBackends() {
        val adjacent = listOf(IntervalHold(5L, 10L, 20L), IntervalHold(5L, 20L, 30L))
        val overlap = listOf(IntervalHold(5L, 10L, 25L), IntervalHold(4L, 20L, 30L))
        for (spine in activeBackends()) {
            assertTrue(spine.validateHold(1L, 0L, 1L))
            assertFalse(spine.validateHold(0L, 0L, 1L))
            assertFalse(spine.validateHold(5L, 10L, 10L))
            assertEquals(SweepOutcome(5L, false), spine.sweepPeakLoad(adjacent, 0L, 40L, 5L))
            assertEquals(SweepOutcome(8L, true), spine.sweepPeakLoad(overlap, 0L, 40L, 8L))
            assertEquals(SweepOutcome(9L, false), spine.sweepPeakLoad(overlap, 0L, 40L, 9L))
        }
    }

    @Test
    fun independenceRankingAndGrantAttenuationMatchAcrossBackends() {
        val candidates = listOf(
            AttestationCandidate(10, Independence.MECHANICAL, Independence.RELATED, Truth.HOLDS, atRevision = 100L),
            AttestationCandidate(5, Independence.INDEPENDENT, Independence.MECHANICAL, Truth.HOLDS, atRevision = 50L),
            AttestationCandidate(99, Independence.MECHANICAL, Independence.MECHANICAL, Truth.FAILS, withdrawn = true),
        )
        val parentRights = setOf(Right.WRITE, Right.RESERVE).toRightsMask()
        val childRights = setOf(Right.WRITE, Right.ACT_FOR).toRightsMask()
        val okGrant = GrantAttenuationRequest(
            parentRightsMask = parentRights,
            childRightsMask = childRights,
            parentLive = true,
            scopeWithin = true,
            parentRuleIsAuthority = true,
            rulesEqual = true,
            parentExpiry = 1_000L,
            childExpiry = 900L,
            parentBudget = 100L,
            parentSpent = 20L,
            liveChildrenBudgetSum = 30L,
            deadChildrenSpendSum = 10L,
            childRequestedBudget = 40L,
        )
        val overBudget = okGrant.copy(childRequestedBudget = 41L)
        for (spine in activeBackends()) {
            assertEquals(
                AttestationRankOutcome(false, Truth.UNKNOWN, Independence.INDEPENDENT, -1),
                spine.rankAttestations(emptyList(), Independence.INDEPENDENT, requireFresh = true),
            )
            assertEquals(
                AttestationRankOutcome(true, Truth.HOLDS, Independence.INDEPENDENT, 5),
                spine.rankAttestations(candidates, Independence.INDEPENDENT, requireFresh = true),
            )
            assertEquals(
                GrantAttenuationOutcome(true, GrantAttenuationReason.OK, 0L),
                spine.checkGrantAttenuation(okGrant),
            )
            assertEquals(
                GrantAttenuationOutcome(false, GrantAttenuationReason.BUDGET_EXCEEDED, 40L),
                spine.checkGrantAttenuation(overBudget),
            )
        }
    }

    @Test
    fun scopeCyclesWithinAndSnapshotAdmissionMatchAcrossBackends() {
        val acyclic = listOf(ScopeNode(0, null), ScopeNode(1, 0), ScopeNode(2, 1))
        val cyclic = listOf(ScopeNode(0, null), ScopeNode(1, 2), ScopeNode(2, 1))
        val base = SnapshotState(
            revision = 1L,
            scopes = acyclic,
            resources = listOf(ResourceCapacity(10, 10L)),
            holds = listOf(SnapshotHold(10, State.ACTIVE, 6L, 10L, 20L)),
        )
        val validProp = AdmitProposal(now = 5L, holdWrites = listOf(SnapshotHold(10, State.ACTIVE, 4L, 15L, 25L)))
        val overProp = AdmitProposal(now = 5L, holdWrites = listOf(SnapshotHold(10, State.ACTIVE, 5L, 15L, 25L)))
        val badHoldProp = AdmitProposal(now = 5L, holdWrites = listOf(SnapshotHold(10, State.ACTIVE, 0L, 15L, 25L)))
        for (spine in activeBackends()) {
            assertFalse(spine.hasScopeCycle(acyclic))
            assertTrue(spine.hasScopeCycle(cyclic))
            assertTrue(spine.scopeWithin(acyclic, 2, 0))
            assertFalse(spine.scopeWithin(acyclic, 0, 2))
            assertEquals(AdmitOutcome(V3Spec.OK, Clause.VALIDITY, 2L), spine.admitSnapshot(base, validProp))
            assertEquals(
                AdmitOutcome(V3Spec.ERR_CAPACITY_EXCEEDED, Clause.AUTHORITY, 0L),
                spine.admitSnapshot(base, overProp),
            )
            assertEquals(
                AdmitOutcome(V3Spec.ERR_INVALID_HOLD, Clause.VALIDITY, 0L),
                spine.admitSnapshot(base, badHoldProp),
            )
        }
    }
}
