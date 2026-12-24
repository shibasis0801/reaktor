package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WriteAdmissionTest {
    private val now = 1_800_000_000_000L
    private val connection = WriteTarget.connectionDigest("""{"type":"PostgresEnvironment"}""")
    private val statement = "UPDATE notes SET seen = true WHERE id = 7"

    private fun request(
        engine: StoreEngine = StoreEngine.Postgres,
        statement: String = this.statement,
        environment: WriteEnvironment = WriteEnvironment.NonProduction,
        kind: PrincipalKind = PrincipalKind.USER,
        presence: Boolean = false,
        recovery: RecoveryPoint? = null,
    ): WriteAdmissionRequest =
        WriteAdmissionRequest(
            engine = engine,
            target = WriteTarget("target-1", connection),
            identity = WriteIdentity("operator-1", kind, "operator:operator-1"),
            policy = WritePolicy("kernel-floor", "NonProductionWrite", presence, "sha256:plan"),
            environment = environment,
            environmentName = "dev",
            statement = statement,
            receipt = "write-1",
            recovery = recovery,
        )

    private fun admitted(request: WriteAdmissionRequest = request()): WriteAdmission =
        assertIs<WriteAdmissionDecision.Admitted>(WriteAdmissions.admit(request, now)).admission

    private fun refusal(request: WriteAdmissionRequest): String =
        assertIs<WriteAdmissionDecision.Refused>(WriteAdmissions.admit(request, now)).code

    private fun WriteAdmission.refusedAs(
        statement: String = this@WriteAdmissionTest.statement,
        engine: StoreEngine = StoreEngine.Postgres,
        digest: String = connection,
        time: Long = now,
    ): String = assertIs<AdmissionVerification.Refused>(verify(statement, engine, digest, time)).code

    private fun WriteAdmission.resealed(): WriteAdmission = copy(bindingDigest = computeBindingDigest())

    @Test
    fun anAdmissionBindsEveryFactAndVerifiesTheWriteItAdmitted() {
        val admission = admitted()
        assertEquals(StatementClass.BoundedBatchDml, admission.statementClass)
        assertEquals("postgres.dml.update", admission.engineClassification)
        assertEquals(WriteAdmission.digestOf(statement), admission.statementDigest)
        assertEquals(now + WriteAdmission.DEFAULT_TTL_MILLIS, admission.expiresAtEpochMillis)
        assertEquals("write-1", admission.receipt)
        assertTrue(admission.recovery.supportsTransactionalRollback)
        assertEquals(admission.computeBindingDigest(), admission.bindingDigest)
        assertIs<AdmissionVerification.Valid>(admission.verify(statement, StoreEngine.Postgres, connection, now + 1))
    }

    @Test
    fun anExecutorRefusesEveryKindOfDrift() {
        val admission = admitted()
        val elsewhere = WriteTarget.connectionDigest("""{"type":"KubernetesService"}""")
        assertEquals("statement_drift", admission.refusedAs(statement = "DELETE FROM notes"))
        assertEquals("engine_drift", admission.refusedAs(engine = StoreEngine.ClickHouse))
        assertEquals("target_drift", admission.refusedAs(digest = elsewhere))
        assertEquals("admission_expired", admission.refusedAs(time = now + WriteAdmission.DEFAULT_TTL_MILLIS + 1))
        assertEquals("not_yet_valid", admission.refusedAs(time = now - 1))
        assertEquals("digest_drift", admission.copy(receipt = "write-2").refusedAs())
        val reclassified = admission.copy(statementClass = StatementClass.UnboundedDml).resealed()
        assertEquals("classification_drift", reclassified.refusedAs())
        val endless = admission.copy(expiresAtEpochMillis = now + WriteAdmission.MAX_TTL_MILLIS + 1).resealed()
        assertEquals("invalid_expiry_window", endless.refusedAs())
    }

    @Test
    fun unsupportedCombinationsAreRefusedBeforeAnythingRuns() {
        val oversized = "x".repeat(WriteAdmissions.MAX_STATEMENT_BYTES + 1)
        assertEquals("no_write_adapter", refusal(request(engine = StoreEngine.SQLite)))
        assertEquals("agent_view_only", refusal(request(engine = StoreEngine.ClickHouse, kind = PrincipalKind.AGENT)))
        assertEquals("session_setting", refusal(request(statement = "SET default_transaction_read_only = on")))
        assertEquals("empty_statement", refusal(request(statement = "  ")))
        assertEquals("statement_too_large", refusal(request(statement = oversized)))
        assertEquals("production_presence", refusal(request(environment = WriteEnvironment.Production)))
        val claimsUndo = RecoveryPoint("backup", "nightly", supportsTransactionalRollback = true)
        assertEquals("recovery_mismatch", refusal(request(engine = StoreEngine.ClickHouse, recovery = claimsUndo)))
        val noBookmark = RecoveryPoint("savepoint", "sp-1", supportsTransactionalRollback = false)
        assertEquals("missing_d1_bookmark", refusal(request(engine = StoreEngine.D1, recovery = noBookmark)))
        val alias = request().copy(target = WriteTarget("staging-alias", connection, sharesProduction = true))
        assertEquals("shared_production", refusal(alias))
        assertEquals("invalid_ttl", refusal(request().copy(ttlMillis = WriteAdmission.MAX_TTL_MILLIS + 1)))
    }

    @Test
    fun theSessionSettingRefusalExplainsThePoolerHazardAndTheSafeForm() {
        val decision = WriteAdmissions.admit(request(statement = "SET search_path = app"), now)
        val detail = assertIs<WriteAdmissionDecision.Refused>(decision).detail
        assertTrue("6543" in detail && "SET LOCAL" in detail, detail)
        val local = WriteAdmissions.admit(request(statement = "SET LOCAL lock_timeout = '5s'"), now)
        assertIs<WriteAdmissionDecision.Admitted>(local)
    }

    @Test
    fun aVerifiedProductionWriteAndAHumanClickHouseWriteAreAdmitted() {
        val production = admitted(request(environment = WriteEnvironment.Production, presence = true))
        assertEquals(WriteEnvironment.Production, production.environment)
        val clickHouse = admitted(request(engine = StoreEngine.ClickHouse, statement = "INSERT INTO events VALUES (1)"))
        assertEquals(WriteAdmissions.BACKUP_RECOVERY, clickHouse.recovery.kind)
        assertEquals(false, clickHouse.recovery.supportsTransactionalRollback)
        val d1 = admitted(request(engine = StoreEngine.D1, statement = "DELETE FROM notes WHERE id = 'n1'"))
        assertEquals(WriteAdmissions.D1_BOOKMARK, d1.recovery.kind)
        assertEquals("timestamp:${now / 1000}", d1.recovery.reference)
    }

    @Test
    fun theBindingCoversIdentityPolicyAndReceiptSoNoneCanBeSwapped() {
        val admission = admitted()
        val swaps =
            listOf(
                admission.copy(identity = admission.identity.copy(principal = "someone-else")),
                admission.copy(identity = admission.identity.copy(kind = PrincipalKind.AGENT)),
                admission.copy(policy = admission.policy.copy(presenceVerified = true)),
                admission.copy(policy = admission.policy.copy(plan = "sha256:other")),
                admission.copy(environmentName = "production"),
                admission.copy(recovery = admission.recovery.copy(reference = "elsewhere")),
                admission.copy(target = admission.target.copy(sharesProduction = true)),
            )
        swaps.forEach { swapped -> assertNotEquals(admission.bindingDigest, swapped.computeBindingDigest()) }
    }
}
