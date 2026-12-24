package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WriteOutcomeTest {
    private val now = 1_800_000_000_000L

    private fun admission(engine: StoreEngine, statement: String = "INSERT INTO events VALUES (1)"): WriteAdmission {
        val request =
            WriteAdmissionRequest(
                engine = engine,
                target = WriteTarget("target-1", WriteTarget.connectionDigest(engine.name)),
                identity = WriteIdentity("operator-1", PrincipalKind.USER, "operator:operator-1"),
                policy = WritePolicy("kernel-floor", "NonProductionWrite", false, "sha256:plan"),
                environment = WriteEnvironment.NonProduction,
                environmentName = "dev",
                statement = statement,
                receipt = "write-1",
            )
        return assertIs<WriteAdmissionDecision.Admitted>(WriteAdmissions.admit(request, now)).admission
    }

    private fun failure(phase: WritePhase, evidence: FailureEvidence, message: String = "boom") =
        WriteFailure(phase, evidence, code = null, message = message)

    private fun dispatched(evidence: FailureEvidence, message: String = "boom") =
        failure(WritePhase.Dispatch, evidence, message)

    @Test
    fun onlyATransactionalEnginesOwnRejectionProvesARollback() {
        val postgres = admission(StoreEngine.Postgres)
        val rejected = dispatched(FailureEvidence.ServerRejected, "duplicate key")
        assertIs<WriteOutcome.RolledBack>(WriteOutcomes.settle(postgres, rejected))
        val unproven = listOf(FailureEvidence.TransportLost, FailureEvidence.Interrupted, FailureEvidence.Unclassified)
        unproven.forEach { evidence ->
            val outcome = WriteOutcomes.settle(postgres, dispatched(evidence))
            assertEquals(postgres.recovery, assertIs<WriteOutcome.OutcomeUnknown>(outcome).recovery)
        }
    }

    @Test
    fun anEngineWithoutTransactionalUndoNeverClaimsARollback() {
        listOf(StoreEngine.ClickHouse, StoreEngine.D1).forEach { engine ->
            val outcome = WriteOutcomes.settle(admission(engine), dispatched(FailureEvidence.ServerRejected))
            assertIs<WriteOutcome.OutcomeUnknown>(outcome)
            val line = WriteOutcomes.line(outcome)
            assertFalse(line.contains("rolled back", ignoreCase = true), line)
            assertTrue(line.startsWith("Outcome unknown · read the target before retrying"), line)
        }
    }

    @Test
    fun aFailureBeforeDispatchProvesTheWriteWasNotApplied() {
        val postgres = admission(StoreEngine.Postgres)
        listOf(WritePhase.Admission, WritePhase.Prepare).forEach { phase ->
            val outcome = WriteOutcomes.settle(postgres, failure(phase, FailureEvidence.Unclassified))
            assertIs<WriteOutcome.NotApplied>(outcome)
        }
        val refusedLogin = dispatched(FailureEvidence.NotDispatched, "password authentication failed")
        val clickHouse = admission(StoreEngine.ClickHouse)
        val notApplied = assertIs<WriteOutcome.NotApplied>(WriteOutcomes.settle(clickHouse, refusedLogin))
        assertEquals("Not applied · password authentication failed", WriteOutcomes.line(notApplied))
    }

    @Test
    fun anAcknowledgedWriteStaysCommittedEvenWhenItsReceiptIsBroken() {
        val postgres = admission(StoreEngine.Postgres)
        val broken = failure(WritePhase.Acknowledged, FailureEvidence.Unclassified, "too many rows")
        val committed = assertIs<WriteOutcome.Committed>(WriteOutcomes.settle(postgres, broken))
        assertEquals("Committed · receipt incomplete: too many rows", WriteOutcomes.line(committed))
        assertEquals("Committed", WriteOutcomes.line(WriteOutcome.Committed(postgres.bindingDigest)))
    }

    @Test
    fun theOutcomeLeadsTheReceiptLineAndNamesTheAdmissionItSettles() {
        val postgres = admission(StoreEngine.Postgres)
        val rolledBack = WriteOutcomes.settle(postgres, dispatched(FailureEvidence.ServerRejected, "a\nb"))
        assertEquals("Rolled back · a", WriteOutcomes.line(rolledBack).lineSequence().first())
        assertEquals(postgres.bindingDigest, rolledBack.admission)
        val unknown = WriteOutcomes.settle(postgres, dispatched(FailureEvidence.TransportLost))
        assertTrue("recovery transaction single-transaction" in WriteOutcomes.line(unknown))
    }

    @Test
    fun outcomesRoundTripAsTypedJson() {
        val unknown = WriteOutcomes.settle(admission(StoreEngine.D1), dispatched(FailureEvidence.TransportLost))
        val encoded = Json.encodeToString(WriteOutcome.serializer(), unknown)
        assertTrue("\"type\":\"outcome-unknown\"" in encoded, encoded)
        assertEquals(unknown, Json.decodeFromString(WriteOutcome.serializer(), encoded))
    }
}
