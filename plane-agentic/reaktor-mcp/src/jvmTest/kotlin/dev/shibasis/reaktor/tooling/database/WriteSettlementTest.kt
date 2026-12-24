package dev.shibasis.reaktor.tooling.database

import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.cloud.InfrastructureSession
import dev.shibasis.reaktor.cloud.database.QueryColumn
import dev.shibasis.reaktor.cloud.database.QueryReceipt
import dev.shibasis.reaktor.cloud.database.safety.FailureEvidence
import dev.shibasis.reaktor.cloud.database.safety.StoreEngine
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmission
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmissionDecision
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmissionRequest
import dev.shibasis.reaktor.cloud.database.safety.WriteAdmissions
import dev.shibasis.reaktor.cloud.database.safety.WriteEnvironment
import dev.shibasis.reaktor.cloud.database.safety.WriteIdentity
import dev.shibasis.reaktor.cloud.database.safety.WriteNotDispatched
import dev.shibasis.reaktor.cloud.database.safety.WriteOutcome
import dev.shibasis.reaktor.cloud.database.safety.WritePhase
import dev.shibasis.reaktor.cloud.database.safety.WritePolicy
import dev.shibasis.reaktor.cloud.database.safety.WriteRejected
import dev.shibasis.reaktor.cloud.database.safety.WriteTarget
import dev.shibasis.reaktor.cloud.http.ProviderHttpFailure
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import dev.shibasis.reaktor.tooling.operation.DatabaseConnection
import dev.shibasis.reaktor.tooling.operation.DatabaseJvmClient
import dev.shibasis.reaktor.tooling.operation.DatabaseProvider
import dev.shibasis.reaktor.tooling.operation.DatabaseResultFormat
import dev.shibasis.reaktor.tooling.operation.DatabaseWrite
import dev.shibasis.reaktor.tooling.operation.DatabaseWriteJvmClient
import dev.shibasis.reaktor.tooling.operation.InfrastructureOperation
import dev.shibasis.reaktor.tooling.operation.WriteFailures
import dev.shibasis.reaktor.tooling.operation.WriteSettlements
import dev.shibasis.reaktor.tooling.operation.writeDigest
import kotlinx.serialization.json.JsonPrimitive
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLState
import org.postgresql.util.ServerErrorMessage
import java.io.File
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WriteSettlementTest {
    private val postgresWrite =
        DatabaseWrite(
            DatabaseProvider.Postgres,
            DatabaseConnection.PostgresEnvironment,
            "UPDATE notes SET seen = true WHERE id = 7",
        )
    private val clickHouseWrite =
        DatabaseWrite(
            DatabaseProvider.ClickHouse,
            DatabaseConnection.KubernetesService("kubeconfig", "data", "clickhouse", 8123),
            "INSERT INTO events VALUES (1)",
        )
    private val receipt =
        QueryReceipt(
            provider = "Postgres",
            columns = listOf(QueryColumn("id", "int4")),
            rows = listOf(listOf(JsonPrimitive("7"))),
        )

    private fun admission(write: DatabaseWrite, now: Long = NOW): WriteAdmission {
        val engine = StoreEngine.valueOf(write.engine.name)
        val request =
            WriteAdmissionRequest(
                engine = engine,
                target = WriteTarget("target-1", write.connection.writeDigest()),
                identity = WriteIdentity("operator-1", PrincipalKind.USER, "operator:operator-1"),
                policy = WritePolicy("kernel-floor", "NonProductionWrite", false, "sha256:plan"),
                environment = WriteEnvironment.NonProduction,
                environmentName = "dev",
                statement = write.statement,
                receipt = "write-1",
            )
        return assertIs<WriteAdmissionDecision.Admitted>(WriteAdmissions.admit(request, now)).admission
    }

    private fun failingWith(write: DatabaseWrite, failure: Throwable): WriteOutcome =
        WriteSettlements.settle(admission(write), write, NOW) { throw failure }.outcome

    private fun evidence(failure: Throwable): FailureEvidence = WriteFailures.of(failure, WritePhase.Dispatch).evidence

    @Test
    fun anAcknowledgedWriteIsCommittedOnceAndItsReceiptIsCheckedOnlyAfterwards() {
        var dispatches = 0
        val broken = receipt.copy(rows = listOf(listOf(JsonPrimitive("7"), JsonPrimitive("8"))))
        val settled =
            WriteSettlements.settle(admission(postgresWrite), postgresWrite, NOW) {
                dispatches++
                broken
            }
        val committed = assertIs<WriteOutcome.Committed>(settled.outcome)
        assertEquals("Query result columns and cells do not match", committed.receiptProblem)
        assertEquals(broken, settled.receipt)
        assertEquals(1, dispatches)
        val clean = WriteSettlements.settle(admission(postgresWrite), postgresWrite, NOW) { receipt }
        assertNull(assertIs<WriteOutcome.Committed>(clean.outcome).receiptProblem)
    }

    @Test
    fun aDriftedWriteIsRefusedBeforeItIsDispatched() {
        val admitted = admission(postgresWrite)
        val service = DatabaseConnection.KubernetesService("kubeconfig", "data", "pg", 5432)
        val elsewhere = postgresWrite.copy(connection = service)
        val drifts =
            mapOf(
                "statement_drift" to (postgresWrite.copy(statement = "DELETE FROM notes") to NOW),
                "target_drift" to (elsewhere to NOW),
                "admission_expired" to (postgresWrite to NOW + WriteAdmission.MAX_TTL_MILLIS),
            )
        drifts.forEach { (code, attempt) ->
            val (write, now) = attempt
            val settled = WriteSettlements.settle(admitted, write, now) { error("A refused write reached its engine") }
            val notApplied = assertIs<WriteOutcome.NotApplied>(settled.outcome)
            assertEquals(code, notApplied.failure.code)
            assertEquals(WritePhase.Admission, notApplied.failure.phase)
        }
    }

    @Test
    fun aServerRejectionRollsBackOnlyOnATransactionalEngine() {
        val rejected = WriteRejected("23505", "duplicate key")
        assertIs<WriteOutcome.RolledBack>(failingWith(postgresWrite, rejected))
        val clickHouse = assertIs<WriteOutcome.OutcomeUnknown>(failingWith(clickHouseWrite, rejected))
        assertEquals("backup", clickHouse.recovery.kind)
    }

    @Test
    fun postgresSqlStatesTellRefusedLoginsRejectedStatementsAndLostConnectionsApart() {
        val duplicate = PSQLException(ServerErrorMessage("SERROR\u0000C23505\u0000Mduplicate key value\u0000"))
        val unreachable = PSQLException("Connection to db refused", PSQLState.CONNECTION_UNABLE_TO_CONNECT)
        val badPassword = PSQLException("password authentication failed", PSQLState.INVALID_PASSWORD)
        val lost = PSQLException("An I/O error occurred while sending to the backend", PSQLState.CONNECTION_FAILURE)
        val closed = PSQLException("This connection has been closed.", PSQLState.CONNECTION_DOES_NOT_EXIST)
        assertEquals(FailureEvidence.ServerRejected, evidence(duplicate))
        assertIs<WriteOutcome.RolledBack>(failingWith(postgresWrite, duplicate))
        listOf(unreachable, badPassword).forEach { assertIs<WriteOutcome.NotApplied>(failingWith(postgresWrite, it)) }
        listOf(lost, closed).forEach { assertIs<WriteOutcome.OutcomeUnknown>(failingWith(postgresWrite, it)) }
    }

    @Test
    fun interruptionsTimeoutsAndUnplacedFailuresAreUnknownNeverRolledBack() {
        val unknown =
            listOf(
                SocketTimeoutException("Read timed out"),
                InterruptedIOException(),
                IllegalStateException("odd"),
            )
        unknown.forEach { failure ->
            val outcome = assertIs<WriteOutcome.OutcomeUnknown>(failingWith(postgresWrite, failure))
            assertTrue(outcome.failure.evidence != FailureEvidence.ServerRejected)
        }
        assertEquals(FailureEvidence.Interrupted, evidence(InterruptedIOException()))
        assertEquals(FailureEvidence.TransportLost, evidence(SocketTimeoutException()))
        assertIs<WriteOutcome.NotApplied>(failingWith(postgresWrite, ConnectException("Connection refused")))
    }

    @Test
    fun httpFailuresSeparateRefusalsBeforeExecutionFromLostAnswers() {
        val memory = "Code: 241. DB::Exception: Memory limit exceeded"
        val syntax = "Code: 62. DB::Exception: Syntax"
        assertEquals(FailureEvidence.NotDispatched, evidence(ProviderHttpFailure(401, "")))
        assertEquals(FailureEvidence.NotDispatched, evidence(ProviderHttpFailure(400, syntax)))
        assertEquals(FailureEvidence.TransportLost, evidence(ProviderHttpFailure(504, "")))
        assertEquals(FailureEvidence.ServerRejected, evidence(ProviderHttpFailure(500, memory)))
        assertIs<WriteOutcome.OutcomeUnknown>(failingWith(clickHouseWrite, ProviderHttpFailure(500, memory)))
    }

    @Test
    fun credentialsNeverReachAFailureMessage() {
        val environment = mapOf("PGPASSWORD" to SECRET, "PGHOST" to "db.internal", "CLICKHOUSE_USER" to "ops")
        val secrets = WriteFailures.secrets(environment)
        assertEquals(listOf(SECRET), secrets)
        val failure = WriteFailures.of(IllegalStateException("login with $SECRET failed"), WritePhase.Dispatch, secrets)
        assertFalse(SECRET in failure.message, failure.message)
        assertEquals("login with [redacted] failed", failure.message)
    }

    @Test
    fun theRealClientSettlesUnpreparableWritesAsNotApplied() {
        InfrastructureSession().use { session ->
            val client = DatabaseWriteJvmClient(session)
            val hostOnly = mapOf("PGHOST" to "127.0.0.1")
            val settled = client.apply(admission(postgresWrite), postgresWrite, hostOnly, NOW)
            val notApplied = assertIs<WriteOutcome.NotApplied>(settled.outcome)
            assertEquals(FailureEvidence.NotDispatched, notApplied.failure.evidence)
            assertTrue("PGPORT" in notApplied.failure.message, notApplied.failure.message)
            val connection = DatabaseConnection.SQLiteFile("/tmp/notes.db")
            val sqlite = DatabaseWrite(DatabaseProvider.SQLite, connection, "DELETE FROM notes")
            assertFailsWith<WriteNotDispatched> { client.dispatch(sqlite, emptyMap()) }
        }
    }

    @Test
    fun aPostgresReadThatWouldSetSessionStateNeverLeavesTheAdapter() {
        val ownerOnly = PosixFilePermissions.asFileAttribute(OWNER_DIRECTORY)
        val root = Files.createTempDirectory("pooler-read-", ownerOnly).toFile()
        try {
            val owner = PosixFilePermissions.asFileAttribute(OWNER_FILE)
            val query = Files.createTempFile(root.toPath(), "query-", ".sql", owner).toFile()
            query.writeText("SELECT set_config('default_transaction_read_only', 'on', false)")
            val result = Files.createTempFile(root.toPath(), "result-", ".data", owner).toFile()
            val read =
                InfrastructureOperation.DatabaseRead(
                    DatabaseProvider.Postgres,
                    DatabaseConnection.PostgresEnvironment,
                    query.absolutePath,
                    result.absolutePath,
                    resultFormat = DatabaseResultFormat.QueryReceipt,
                )
            val refused =
                assertFailsWith<IllegalArgumentException> {
                    InfrastructureSession().use { DatabaseJvmClient(it).execute(read, emptyMap(), 10_000) }
                }
            assertTrue("pooled PostgreSQL backend" in refused.message.orEmpty(), refused.message)
            assertEquals(0L, result.length())
        } finally {
            root.deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val SECRET = "probe-credential-9d2e"
        val OWNER_DIRECTORY = PosixFilePermissions.fromString("rwx------")
        val OWNER_FILE = PosixFilePermissions.fromString("rw-------")
    }
}
