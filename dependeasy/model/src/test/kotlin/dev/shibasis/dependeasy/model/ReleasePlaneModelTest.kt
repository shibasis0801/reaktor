package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.migrations.MigrationSqlClassifier
import kotlin.test.*

class ReleasePlaneModelTest {
    @Test fun `release stage ordering and owner grant boundaries hold`() {
        assertEquals(12, StageState.entries.size)
        assertEquals(ReleaseStage.ProdInternal, ReleaseStage.ProdPartial.previous)
        assertTrue(ReleaseStage.ProdPartial.requiresOwnerGrant)
        assertFalse(ReleaseStage.ProdInternal.requiresOwnerGrant)
    }

    @Test fun `rollout health evaluator respects sample floor stale telemetry and auto-halt margins`() {
        val strategy = RolloutStrategy.Gradual(steps = listOf(5, 25, 50), minRequests = 100, minErrors = 5, maxErrorDeltaPoints = 0.5)
        val now = 1_000_000L

        assertEquals(RolloutVerdictKind.StaleTelemetry, RolloutHealthEvaluator.evaluate(strategy, null, now).kind)
        val stale = RolloutTelemetrySample(200, 200, 0.1, 0.1, 0, 0, observedAtEpochMillis = now - 300_000L)
        assertEquals(RolloutVerdictKind.StaleTelemetry, RolloutHealthEvaluator.evaluate(strategy, stale, now).kind)

        // Low-traffic 10% error rate (1 of 10 requests) must NOT false-halt below floor.
        val lowTraffic = RolloutTelemetrySample(50, 10, 0.0, 10.0, 0, 1, observedAtEpochMillis = now - 10_000L)
        assertEquals(RolloutVerdictKind.InsufficientTraffic, RolloutHealthEvaluator.evaluate(strategy, lowTraffic, now).kind)

        // Genuine spike above floor halts.
        val spike = RolloutTelemetrySample(500, 500, 0.2, 1.4, 1, 2, observedAtEpochMillis = now - 5_000L)
        assertEquals(RolloutVerdictKind.AutoHalt, RolloutHealthEvaluator.evaluate(strategy, spike, now).kind)

        // Healthy candidate above floor passes.
        val healthy = RolloutTelemetrySample(500, 500, 0.2, 0.3, 1, 1, observedAtEpochMillis = now - 5_000L)
        assertEquals(RolloutVerdictKind.Healthy, RolloutHealthEvaluator.evaluate(strategy, healthy, now).kind)
    }

    @Test fun `migration SQL classifier distinguishes expand from destructive contract statements`() {
        val expand = MigrationSqlClassifier.classify("""
            -- Add nullable column and index for new feature
            ALTER TABLE accounts ADD COLUMN bio text;
            ALTER TABLE accounts ADD COLUMN active boolean NOT NULL DEFAULT true;
            CREATE INDEX CONCURRENTLY idx_accounts_active ON accounts(active);
        """.trimIndent())
        assertEquals(MigrationPhase.Expand, expand.phase)
        assertFalse(expand.deletesUserData)

        val contract = MigrationSqlClassifier.classify("""
            ALTER TABLE accounts DROP COLUMN legacy_bio;
            DELETE FROM sessions WHERE expired_at < now();
        """.trimIndent())
        assertEquals(MigrationPhase.Contract, contract.phase)
        assertTrue(contract.deletesUserData)
        assertFailsWith<IllegalArgumentException> {
            MigrationSqlClassifier.requirePhase("ALTER TABLE accounts DROP COLUMN legacy_bio;", MigrationPhase.Expand)
        }

        val notNullNoDefault = MigrationSqlClassifier.classify("ALTER TABLE accounts ADD COLUMN region text NOT NULL;")
        assertEquals(MigrationPhase.Contract, notNullNoDefault.phase)
    }

    @Test fun `release ticket canonical signing payload is stable across map key ordering`() {
        val d1 = "a".repeat(64)
        val d2 = "b".repeat(64)
        val t1 = ReleaseTicket(
            ticketId = "tkt-1", candidateId = "app/ios/1.0+51", product = "app", target = "app:ios",
            fromStage = ReleaseStage.ProdInternal, toStage = ReleaseStage.ProdPartial, runnerNode = "app:promote",
            planDigest = "sha256:$d1", artifactDigests = mapOf("b" to d2, "a" to d1),
            approverPrincipal = "owner", grantId = "grt-1", issuedAtEpochMillis = 1000L, expiresAtEpochMillis = 2000L,
        )
        val t2 = t1.copy(artifactDigests = linkedMapOf("a" to d1, "b" to d2), signature = "ed25519:ignored")
        assertEquals(t1.signingPayload(), t2.signingPayload())
    }

    @Test fun `release ticket and event digests resist delimiter injection and rollout rounds errors`() {
        val d1 = "a".repeat(64)
        val e1 = ReleaseEvent(1, "evt-1", "genesis", "PROMOTE", "a|b", "alice", 1000L)
        val e2 = ReleaseEvent(1, "evt-1", "genesis", "PROMOTE", "a", "b|alice", 1000L)
        assertNotEquals(e1.eventDigest(), e2.eventDigest())

        assertFailsWith<IllegalArgumentException> {
            ReleaseTicket(
                ticketId = "tkt\nforged", candidateId = "c1", product = "app", target = "app:ios",
                fromStage = null, toStage = ReleaseStage.ProdInternal, runnerNode = "node",
                planDigest = "sha256:$d1", artifactDigests = mapOf("a" to d1),
                approverPrincipal = "owner", issuedAtEpochMillis = 1000L, expiresAtEpochMillis = 2000L,
            )
        }

        val strategy = RolloutStrategy.Gradual(steps = listOf(5, 25, 50), minRequests = 50, minErrors = 29, maxErrorDeltaPoints = 1.0)
        val sample = RolloutTelemetrySample(
            baselineRequests = 100, candidateRequests = 100,
            baselineErrorRatePercent = 0.0, candidateErrorRatePercent = 29.0,
            baselineExceptions = 0, candidateExceptions = 0, observedAtEpochMillis = 10_000L,
        )
        val verdict = RolloutHealthEvaluator.evaluate(strategy, sample, nowEpochMillis = 20_000L)
        assertEquals(RolloutVerdictKind.AutoHalt, verdict.kind)
    }
}
