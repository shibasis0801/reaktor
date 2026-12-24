package dev.shibasis.reaktor.cloud.database.branches

import dev.shibasis.reaktor.cloud.database.safety.BeforeImageDigest
import dev.shibasis.reaktor.cloud.database.safety.CopyOnWriteBranchScope
import dev.shibasis.reaktor.cloud.database.safety.DataMaskingMode
import dev.shibasis.reaktor.cloud.database.safety.EngineDryRun
import dev.shibasis.reaktor.cloud.database.safety.EngineDryRuns
import dev.shibasis.reaktor.cloud.database.safety.ImpactEstimate
import dev.shibasis.reaktor.cloud.database.safety.LockSeverity
import dev.shibasis.reaktor.cloud.database.safety.PlanVerification
import dev.shibasis.reaktor.cloud.database.safety.RecoveryPoint
import dev.shibasis.reaktor.cloud.database.safety.StoreEngine
import dev.shibasis.reaktor.cloud.database.safety.StoreRef
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmission
import dev.shibasis.reaktor.cloud.database.safety.WritePlan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

class ScopedWritePlanTest {
    private val production = StoreRef("production", "orders", StoreEngine.Postgres)
    private val branch = production.copy(branchId = "review")
    private val scope = CopyOnWriteBranchScope.maskedAgentBranch("review", 100L, 50L)
    private val sql = "DELETE FROM orders WHERE id = 7"

    private fun seal(target: StoreRef, binding: CopyOnWriteBranchScope?, time: Long = 110L): WritePlan {
        val dryRun = assertIs<EngineDryRun.Ready>(EngineDryRuns.rehearse(StoreEngine.Postgres, sql))
        return dryRun.seal(
            planId = "run",
            targetStore = target,
            impact = ImpactEstimate(1, LockSeverity.RowLevel, 1),
            beforeImage = BeforeImageDigest.capture(emptyList()),
            recovery = RecoveryPoint("transaction", "run", true),
            explainDigest = WriteAdmission.digestOf(sql),
            summary = dryRun.classified.engineClassification,
            rollbackVerified = false,
            nowMillis = time,
            branchScope = binding,
        )
    }

    private fun WritePlan.rejection(target: StoreRef, time: Long): String =
        assertIs<PlanVerification.Rejected>(verifyForApply(sql, target, time)).code

    @Test
    fun liveApplyNeedsANewPlanEvenWhenStatementAndEngineMatch() {
        val rehearsal = seal(branch, scope)
        assertEquals("branch_plan_replay_forbidden", rehearsal.rejection(production, 120))
        assertEquals("branch_plan_replay_forbidden", rehearsal.rejection(branch.copy(branchId = "other"), 120))
        val fresh = seal(production, null)
        assertNotEquals(rehearsal.bindingDigest, fresh.bindingDigest)
        assertIs<PlanVerification.Valid>(fresh.verifyForApply(sql, production, 120))
        assertEquals("store_drift", fresh.rejection(branch, 120))
    }

    @Test
    fun absentMismatchedAndStrippedScopesFailClosed() {
        assertFailsWith<IllegalArgumentException> { seal(branch, null) }
        assertFailsWith<IllegalArgumentException> { seal(production, scope) }
        assertFailsWith<IllegalArgumentException> { seal(branch.copy(branchId = "other"), scope) }
        val stripped = seal(branch, scope).copy(branchScope = null)
        val rebound = stripped.copy(bindingDigest = stripped.computeBindingDigest())
        assertEquals("branch_scope_required", rebound.rejection(branch, 120))
    }

    @Test
    fun scopeLifetimeIsBoundAndTheRetirementInstantIsExclusive() {
        val plan = seal(branch, scope)
        assertEquals(150L, plan.expiresAtEpochMillis)
        assertIs<PlanVerification.Valid>(plan.verifyForApply(sql, branch, 149))
        assertEquals("branch_expired", plan.rejection(branch, 150))
        assertEquals("branch_window_invalid", plan.rejection(branch, 109))
        val shifted = scope.copy(createdAtEpochMillis = 99L, ttlMillis = 51L)
        assertEquals("digest_drift", plan.copy(branchScope = shifted).rejection(branch, 120))
        assertFailsWith<IllegalArgumentException> { seal(branch, scope, 99) }
        assertFailsWith<IllegalArgumentException> { seal(branch, scope, 150) }
    }

    @Test
    fun noLiveModeMalformedPathOrOverflowCanCreateAScope() {
        assertFailsWith<IllegalArgumentException> { scope.copy(masking = DataMaskingMode.Live) }
        assertFailsWith<IllegalArgumentException> { scope.copy(branchId = "branch:a/store:other") }
        assertFailsWith<IllegalArgumentException> { scope.copy(createdAtEpochMillis = Long.MAX_VALUE) }
        assertFailsWith<IllegalArgumentException> { scope.copy(ttlMillis = 0) }
        assertFailsWith<IllegalArgumentException> { scope.copy(ttlMillis = 86_400_001) }
    }
}
