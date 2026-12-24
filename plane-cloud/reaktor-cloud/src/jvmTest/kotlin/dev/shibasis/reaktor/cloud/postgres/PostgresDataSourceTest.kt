package dev.shibasis.reaktor.cloud.postgres

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PostgresDataSourceTest {
    private val spec = PostgresConnectionSpec(
        host = "db.example.internal",
        port = 6543,
        database = "app_stage",
        user = "inspector_ro",
        credential = MaskedCredential("probe-credential"),
        sslMode = "verify-full",
    )

    @Test
    fun aConnectionLeavesNothingOnAPooledBackend() {
        val source = spec.dataSource("127.0.0.1", 15432, PostgresBudget.of(20_000), PostgresJvmClient.READ_APPLICATION)
        assertEquals(0, source.prepareThreshold)
        assertEquals(READ_ONLY_PER_TRANSACTION, source.readOnlyMode)
        assertEquals(STARTUP_PARAMETER_SERVER_VERSION, source.assumeMinServerVersion)
        assertTrue(source.tcpKeepAlive)
        assertEquals("reaktor-kernel", source.applicationName)
    }

    @Test
    fun aConnectionReachesTheTargetItWasGiven() {
        val source = spec.dataSource("127.0.0.1", 15432, PostgresBudget.of(20_000), PostgresJvmClient.WRITE_APPLICATION)
        assertEquals(listOf("127.0.0.1"), source.serverNames.toList())
        assertEquals(listOf(15432), source.portNumbers.toList())
        assertEquals("app_stage", source.databaseName)
        assertEquals("inspector_ro", source.user)
        assertEquals("probe-credential", source.password)
        assertEquals("verify-full", source.sslMode)
        assertEquals("reaktor-kernel-write", source.applicationName)
    }

    @Test
    fun theSocketOutlivesEveryStatementTimeout() {
        listOf(1L, 999L, 1_000L, 2_500L, 5_000L, 20_000L, 60_000L, 900_000L).forEach { timeout ->
            val budget = PostgresBudget.of(timeout, startedNanos = 0)
            val statement = budget.statementSeconds(nowNanos = 0)
            assertTrue(statement >= 1, "timeout $timeout gave statement $statement")
            assertTrue(budget.socketSeconds - statement >= PostgresBudget.CANCEL_GRACE_SECONDS, "timeout $timeout")
            val source = spec.dataSource("127.0.0.1", 15432, budget, PostgresJvmClient.READ_APPLICATION)
            assertEquals(budget.socketSeconds, source.socketTimeout)
            assertEquals(budget.loginSeconds, source.loginTimeout)
            assertEquals(budget.connectSeconds, source.connectTimeout)
        }
    }

    @Test
    fun theDatabaseIsAskedToCancelBeforeTheCallersDeadline() {
        listOf(3_000L, 5_000L, 20_000L, 60_000L, 900_000L).forEach { timeout ->
            val statement = PostgresBudget.of(timeout, startedNanos = 0).statementSeconds(nowNanos = 0)
            assertTrue(statement * 1000L <= timeout - PostgresBudget.DEADLINE_MARGIN_MILLIS, "timeout $timeout")
        }
        assertEquals(18, PostgresBudget.of(20_000, startedNanos = 0).statementSeconds(nowNanos = 0))
    }

    @Test
    fun aStatementLaterInTheCallGetsOnlyWhatIsLeft() {
        val budget = PostgresBudget.of(20_000, startedNanos = 0)
        assertEquals(8, budget.statementSeconds(nowNanos = 10_000_000_000))
        assertEquals(1, budget.statementSeconds(nowNanos = 30_000_000_000))
        assertEquals(5, budget.inspectorSeconds(nowNanos = 0))
        assertEquals(1, budget.inspectorSeconds(nowNanos = 18_000_000_000))
    }

    @Test
    fun aShortBudgetCapsConnectAndLogin() {
        val short = PostgresBudget.of(3_000, startedNanos = 0)
        assertEquals(3, short.connectSeconds)
        assertEquals(3, short.loginSeconds)
        assertEquals(1, short.statementSeconds(nowNanos = 0))
        val long = PostgresBudget.of(60_000, startedNanos = 0)
        assertEquals(PostgresBudget.CONNECT_SECONDS, long.connectSeconds)
        assertEquals(PostgresBudget.LOGIN_SECONDS, long.loginSeconds)
        assertFailsWith<IllegalArgumentException> { PostgresBudget.of(0) }
    }

    @Test
    fun scopedKeysAreExactlyTheKeysTheSpecReads() {
        val scoped = mapOf(
            "PGHOST" to "db.example.internal",
            "PGPORT" to "6543",
            "PGDATABASE" to "app_stage",
            "PGUSER" to "inspector_ro",
            "PGPASSWORD" to "probe-credential",
            "PGSSLMODE" to "verify-full",
            "REAKTOR_PG_INSPECTOR_POLICY" to "bounded-read-session",
        )
        assertEquals(PostgresConnectionSpec.SCOPED_KEYS, scoped.keys)
        val parsed = PostgresConnectionSpec.fromScopedMap(scoped)
        assertEquals(spec.copy(inspectorPolicy = "bounded-read-session"), parsed)
        assertTrue(PostgresConnectionSpec.PROCESS_ENVIRONMENT_KEYS.none(PostgresConnectionSpec.SCOPED_KEYS::contains))
        PostgresConnectionSpec.PROCESS_ENVIRONMENT_KEYS.forEach { key ->
            assertFailsWith<IllegalArgumentException>(key) {
                PostgresConnectionSpec.fromScopedMap(scoped + (key to "/Users/operator"))
            }
        }
    }
}
