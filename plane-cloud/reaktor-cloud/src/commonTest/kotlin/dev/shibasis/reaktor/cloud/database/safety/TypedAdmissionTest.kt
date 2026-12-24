package dev.shibasis.reaktor.cloud.database.safety

import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.cloud.database.Bind
import dev.shibasis.reaktor.cloud.database.TypedStatement
import dev.shibasis.reaktor.cloud.database.TypedWrite
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class TypedAdmissionTest {
    private val now = 1_800_000_000_000L
    private val connection = WriteTarget.connectionDigest("""{"type":"PostgresEnvironment"}""")
    private val token = "0b6c4f8e-2d1a-4a57-9a43-6f1d2c3b4a5e"
    private val other = "7d3e2f10-5c4b-4a39-8e21-0f9a8b7c6d5e"

    private fun revoke(id: String) =
        TypedWrite(
            listOf(
                TypedStatement(
                    "UPDATE heimdall.personal_access_token SET revoked_at = CURRENT_TIMESTAMP WHERE id = ?",
                    listOf(Bind.uuid(id)),
                ),
                TypedStatement(
                    "INSERT INTO heimdall.auth_audit_event (id, event_type, outcome, token_id) VALUES (?, ?, ?, ?)",
                    listOf(Bind.uuid(other), Bind.text("TOKEN_REVOKE"), Bind.text("SUCCESS"), Bind.text(id)),
                ),
            ),
        )

    private fun request(
        typed: TypedWrite = revoke(token),
        engine: StoreEngine = StoreEngine.Postgres,
        statement: String = typed.text,
        environment: WriteEnvironment = WriteEnvironment.NonProduction,
    ) = WriteAdmissionRequest(
        engine = engine,
        target = WriteTarget("heimdall/dev", connection),
        identity = WriteIdentity("operator-1", PrincipalKind.USER, "operator:operator-1"),
        policy = WritePolicy("kernel-floor", "NonProductionWrite", false, "sha256:plan"),
        environment = environment,
        environmentName = "dev",
        statement = statement,
        receipt = "auth-apply-1",
        typed = typed,
    )

    private fun admitted(request: WriteAdmissionRequest = request()): WriteAdmission =
        assertIs<WriteAdmissionDecision.Admitted>(WriteAdmissions.admit(request, now)).admission

    private fun refusal(request: WriteAdmissionRequest): String =
        assertIs<WriteAdmissionDecision.Refused>(WriteAdmissions.admit(request, now)).code

    private fun AdmissionVerification.code(): String = assertIs<AdmissionVerification.Refused>(this).code

    @Test
    fun aTypedWriteIsAdmittedWithItsParametersBoundAndVerifiedAsAWhole() {
        val admission = admitted()
        val typed = revoke(token)
        assertEquals(typed.parameterDigest, admission.parameterDigest)
        assertEquals(WriteAdmission.digestOf(typed.text), admission.statementDigest)
        assertEquals(StatementClass.BoundedBatchDml, admission.statementClass)
        assertIs<AdmissionVerification.Valid>(admission.verify(typed, StoreEngine.Postgres, connection, now + 1))
    }

    @Test
    fun anExecutorRefusesChangedValuesAndAnyPathThatDropsTheParameters() {
        val admission = admitted()
        val typed = revoke(token)
        assertEquals("parameter_drift", admission.verify(revoke(other), StoreEngine.Postgres, connection, now).code())
        assertEquals("parameter_drift", admission.verify(typed.text, StoreEngine.Postgres, connection, now).code())
        val script = admitted(request().copy(typed = null))
        assertNull(script.parameterDigest)
        assertEquals("parameter_drift", script.verify(typed, StoreEngine.Postgres, connection, now).code())
        assertIs<AdmissionVerification.Valid>(script.verify(typed.text, StoreEngine.Postgres, connection, now))
        val swapped = admission.copy(parameterDigest = revoke(other).parameterDigest)
        assertNotEquals(admission.bindingDigest, swapped.computeBindingDigest())
        assertEquals("digest_drift", swapped.verify(revoke(other), StoreEngine.Postgres, connection, now).code())
    }

    @Test
    fun unsupportedTypedCombinationsAreRefusedBeforeAnythingRuns() {
        assertEquals("typed_write_unsupported", refusal(request(engine = StoreEngine.ClickHouse)))
        assertEquals("typed_write_unsupported", refusal(request(engine = StoreEngine.D1)))
        assertEquals("typed_text_drift", refusal(request(statement = revoke(token).text + " AND 1 = 1")))
        val everySession = TypedStatement("UPDATE heimdall.session SET expires_at = ?", listOf(Bind.timestamp(null)))
        assertEquals("typed_statement_class", refusal(request(TypedWrite(listOf(everySession)))))
        val ddl = TypedWrite(listOf(TypedStatement("DROP TABLE heimdall.session")))
        assertEquals("typed_statement_class", refusal(request(ddl)))
        assertEquals("production_presence", refusal(request(environment = WriteEnvironment.Production)))
    }
}
