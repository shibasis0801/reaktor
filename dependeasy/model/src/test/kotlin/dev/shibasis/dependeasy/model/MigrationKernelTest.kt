package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.migrations.AppliedMigration
import dev.shibasis.dependeasy.model.migrations.DatabaseMigrations
import dev.shibasis.dependeasy.model.migrations.MigrationKernel
import dev.shibasis.dependeasy.model.migrations.MigrationPlan
import dev.shibasis.dependeasy.model.migrations.MigrationSpec
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MigrationKernelTest {
    @TempDir lateinit var root: File

    private val environment = Environment("test")
    private val spec = MigrationSpec(
        NodeId("fixture", ":database", "migrations"), environment,
        DatabaseMigrations.Postgres("migrations", mapOf(environment to "TEST_DATABASE"), emptyList()),
    )
    private val marker = "-- dependeasy:no-transaction"

    @Test fun onlyAnExactLeadingDirectiveOptsIn() {
        assertTrue(MigrationKernel.runsWithoutTransaction("$marker\nSELECT 1;"))
        assertTrue(MigrationKernel.runsWithoutTransaction("\n-- Header\r\n  $marker  \r\nSELECT 1;"))
        assertFalse(MigrationKernel.runsWithoutTransaction("SELECT 1;\n$marker"))
        assertFalse(MigrationKernel.runsWithoutTransaction("SELECT '$marker';"))
        assertFalse(MigrationKernel.runsWithoutTransaction("$marker-extra"))
    }

    @Test fun splitsPostgresStatementsAroundQuotesCommentsAndCompoundBodies() {
        val first = """SELECT ';', 'a'';b', "quoted;""name", E'escaped\';semicolon', id${'$'}tail, ${'$'}1"""
        val second = """/* outer ; /* inner ; */ */ DO ${'$'}body${'$'}BEGIN PERFORM ';'; END;${'$'}body${'$'}"""
        val third = """
            CREATE OR REPLACE FUNCTION f() RETURNS integer LANGUAGE SQL
            BEGIN ATOMIC
                SELECT CASE WHEN true THEN 1 ELSE 2 END;
            END
        """.trimIndent()
        val fourth = """CREATE RULE r AS ON INSERT TO t DO ALSO (SELECT 1; SELECT 2;)"""
        assertEquals(
            listOf(first, second, third, fourth, "SELECT 5"),
            MigrationKernel.postgresStatements("$first;\n$second;\n$third;\n$fourth; -- separator\r\n; SELECT 5; /* empty ; */").toList(),
        )
        assertEquals(
            listOf("""SELECT 'escaped\';semicolon'""", "SELECT 1"),
            MigrationKernel.postgresStatements("""SELECT 'escaped\';semicolon'; SELECT 1""") { false }.toList(),
        )
        val continued = "SELECT E'first' -- continued\n'second\\';semicolon'"
        assertEquals(listOf(continued, "SELECT 1"), MigrationKernel.postgresStatements("$continued; SELECT 1").toList())
        assertFailsWith<IllegalArgumentException> { MigrationKernel.postgresStatements("DO ${'$'}missing${'$'};").toList() }
    }

    @Test fun rollsBackAnOrdinaryBatchAndReleasesItsLock() = withDatabase { connect ->
        migration(1, "CREATE TABLE items (id integer PRIMARY KEY);")
        migration(2, "INSERT INTO items VALUES (1); SELECT unresolved_name;")
        val plan = plan(connect)
        val receipt = failedApply(connect, plan)
        assertEquals(null, receipt.remoteVersion)
        connect().use { db ->
            assertEquals("t", db.scalar("SELECT to_regclass('public.items') IS NULL"))
            assertEquals("t", db.scalar("SELECT to_regclass('public.schema_migrations') IS NULL"))
            assertEquals("t", db.scalar("SELECT pg_try_advisory_lock(1684369509, 1835624306)"))
        }
        assertEquals(listOf("0001", "0002"), plan(connect).pending)
    }

    @Test fun recordsTheConcurrentFileOnlyAfterAllStatementsSucceed() = withDatabase { connect ->
        migration(1, "CREATE TABLE items (id integer PRIMARY KEY, name text); INSERT INTO items VALUES (1, 'x'), (2, 'x');")
        migration(2, """
            $marker
            CREATE INDEX CONCURRENTLY IF NOT EXISTS items_name ON items (name);
            CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS items_unique_name ON items (name);
            DO ${'$'}check${'$'}
            BEGIN
                IF NOT (SELECT indisvalid FROM pg_index WHERE indexrelid = 'items_unique_name'::regclass) THEN
                    RAISE EXCEPTION 'Index is invalid';
                END IF;
            END;
            ${'$'}check${'$'};
        """.trimIndent())
        migration(3, "ALTER TABLE items ADD COLUMN active boolean DEFAULT true;")
        val before = plan(connect)
        val prefix = before.files.first()
        val prefixHead = "${prefix.version}:${prefix.checksum}"
        assertEquals(prefixHead, failedApply(connect, before).remoteVersion)
        connect().use { db ->
            assertEquals("t", db.scalar("SELECT indisvalid FROM pg_index WHERE indexrelid = 'items_name'::regclass"))
            assertEquals("f", db.scalar("SELECT indisvalid FROM pg_index WHERE indexrelid = 'items_unique_name'::regclass"))
            assertEquals("0001", db.scalar("SELECT max(version) FROM schema_migrations"))
        }
        val retry = plan(connect)
        assertEquals(listOf("0002", "0003"), retry.pending)
        assertEquals(prefixHead, failedApply(connect, retry).remoteVersion)
        connect().use { db ->
            assertEquals("0001", db.scalar("SELECT max(version) FROM schema_migrations"))
            db.execute("DELETE FROM items WHERE id = 2")
            db.execute("REINDEX INDEX CONCURRENTLY items_unique_name")
        }
        val receipts = mutableListOf<DeployReceipt>()
        val completed = plan(connect)
        val receipt = MigrationKernel.apply(completed, root, "retry", connect(), receipts::add)
        assertEquals(listOf(receipt), receipts)
        assertEquals(ReceiptStatus.Succeeded, receipt.result)
        assertEquals(emptyList(), plan(connect).pending)
        assertEquals(listOf("0001", "0002", "0003"), plan(connect).applied.map { it.version })
        connect().use { db ->
            assertEquals("t", db.scalar("SELECT active FROM items WHERE id = 1"))
            assertEquals("t", db.scalar("SELECT indisvalid FROM pg_index WHERE indexrelid = 'items_unique_name'::regclass"))
        }
    }

    @Test fun holdsTheSessionLockAcrossCommitsAndRejectsAnotherStalePlan() = withDatabase { connect ->
        migration(1, "CREATE TABLE items (id integer PRIMARY KEY);")
        migration(2, "$marker\nCREATE INDEX CONCURRENTLY items_copy ON items (id);\nSELECT pg_advisory_xact_lock(14791);")
        migration(3, "INSERT INTO items VALUES (13);")
        val plan = plan(connect)
        val pool = Executors.newFixedThreadPool(2)
        try {
            connect().use { blocker ->
                blocker.execute("SELECT pg_advisory_lock(14791)")
                val active = pool.submit<DeployReceipt> { MigrationKernel.apply(plan, root, "active", connect()) {} }
                try {
                    connect().use { probe ->
                        awaitLockWaiter(probe, "classid = 0 AND objid = 14791")
                        assertEquals("0001", probe.scalar("SELECT max(version) FROM schema_migrations"))
                        assertEquals("t", probe.scalar("SELECT indisvalid FROM pg_index WHERE indexrelid = 'items_copy'::regclass"))
                        assertEquals("f", probe.scalar("SELECT pg_try_advisory_lock(1684369509, 1835624306)"))
                        val stale = pool.submit<DeployReceipt> { failedApply(connect, plan) }
                        awaitLockWaiter(probe, "classid = 1684369509 AND objid = 1835624306")
                        blocker.execute("SELECT pg_advisory_unlock(14791)")
                        assertEquals(ReceiptStatus.Succeeded, active.get(15, TimeUnit.SECONDS).result)
                        assertEquals(ReceiptStatus.Failed, stale.get(15, TimeUnit.SECONDS).result)
                        assertEquals("13", probe.scalar("SELECT id FROM items"))
                        assertEquals("t", probe.scalar("SELECT pg_try_advisory_lock(1684369509, 1835624306)"))
                    }
                } finally {
                    blocker.execute("SELECT pg_advisory_unlock(14791)")
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun refusesNoTransactionMigrationWhenBackendPidRotatesBeforeLock() {
        migration(1, "$marker\nCREATE INDEX CONCURRENTLY items_name ON items (name);")
        val files = MigrationKernel.files(spec, root)
        val plan = MigrationPlan(spec, files, emptyList(), listOf("0001"), "git-sha", "runner")
        val fake = FakePostgresConnection(pids = ArrayDeque(listOf(101, 102)))
        val receipts = mutableListOf<DeployReceipt>()
        val failure = assertFailsWith<IllegalStateException> {
            MigrationKernel.apply(plan, root, "pooled-before-lock", fake.asConnection(), receipts::add)
        }
        assertEquals("No-transaction migrations require a direct or session-mode database connection", failure.message)
        assertEquals(ReceiptStatus.Failed, receipts.single().result)
        assertEquals(failure.message, receipts.single().failure)
        assertEquals(2, fake.executed.count { it.first && it.second == "SELECT pg_backend_pid()" })
        assertFalse(fake.executed.any { it.second.contains("pg_advisory_lock") })
        assertFalse(fake.executed.any { it.second.contains("pg_advisory_unlock") })
        assertFalse(fake.executed.any { it.second.contains("CREATE INDEX") })
        assertFalse(fake.sessionLockHeld)
    }

    @Test fun refusesNoTransactionMigrationAndUnlocksWhenBackendPidRotatesAfterLock() {
        migration(1, "$marker\nCREATE INDEX CONCURRENTLY items_name ON items (name);")
        val files = MigrationKernel.files(spec, root)
        val plan = MigrationPlan(spec, files, emptyList(), listOf("0001"), "git-sha", "runner")
        val fake = FakePostgresConnection(pids = ArrayDeque(listOf(101, 101, 102)))
        val receipts = mutableListOf<DeployReceipt>()
        val failure = assertFailsWith<IllegalStateException> {
            MigrationKernel.apply(plan, root, "pooled-after-lock", fake.asConnection(), receipts::add)
        }
        assertEquals("No-transaction migrations require a direct or session-mode database connection", failure.message)
        assertEquals(ReceiptStatus.Failed, receipts.single().result)
        assertEquals(failure.message, receipts.single().failure)
        assertEquals(3, fake.executed.count { it.first && it.second == "SELECT pg_backend_pid()" })
        assertEquals(1, fake.executed.count { it.second == "SELECT pg_advisory_lock(1684369509, 1835624306)" })
        assertEquals(1, fake.executed.count { it.second == "SELECT pg_advisory_unlock(1684369509, 1835624306)" })
        assertFalse(fake.executed.any { it.second.contains("CREATE INDEX") })
        assertFalse(fake.sessionLockHeld)
    }

    @Test fun transactionalMigrationsUseXactLockEvenWhenBackendPidRotates() {
        migration(1, "$marker\nCREATE INDEX CONCURRENTLY items_name ON items (name);")
        migration(2, "CREATE TABLE items (id integer PRIMARY KEY);")
        val allFiles = MigrationKernel.files(spec, root)
        val alreadyApplied = listOf(AppliedMigration(allFiles[0].version, allFiles[0].name, allFiles[0].checksum))
        val fake = FakePostgresConnection(
            pids = ArrayDeque(listOf(201, 202, 203, 204)),
            initialApplied = alreadyApplied,
            ledgerExists = true,
        )
        val plan = MigrationKernel.plan(spec, root, "git-sha", "runner", fake.asConnection())
        assertEquals(listOf("0002"), plan.pending)
        val receipts = mutableListOf<DeployReceipt>()
        val receipt = MigrationKernel.apply(plan, root, "tx-pooled", fake.asConnection(), receipts::add)
        assertEquals(ReceiptStatus.Succeeded, receipt.result)
        assertEquals(listOf(receipt), receipts)
        assertEquals(1, fake.executed.count { !it.first && it.second == "SELECT pg_advisory_xact_lock(1684369509, 1835624306)" })
        assertFalse(fake.executed.any { it.second.contains("pg_advisory_lock(") })
        assertFalse(fake.executed.any { it.second.contains("pg_advisory_unlock(") })
        assertFalse(fake.executed.any { it.second.contains("pg_backend_pid") })
        assertEquals(listOf("0001", "0002"), fake.applied.map { it.version })
    }

    @Test fun failsLoudlyWhenAdvisoryUnlockReturnsFalse() {
        migration(1, "$marker\nCREATE INDEX CONCURRENTLY items_name ON items (name);")
        val files = MigrationKernel.files(spec, root)
        val plan = MigrationPlan(spec, files, emptyList(), listOf("0001"), "git-sha", "runner")
        val fake = FakePostgresConnection(
            pids = ArrayDeque(listOf(301, 301, 301, 301, 301)),
            unlockResult = false,
        )
        val receipts = mutableListOf<DeployReceipt>()
        val failure = assertFailsWith<IllegalStateException> {
            MigrationKernel.apply(plan, root, "unlock-false", fake.asConnection(), receipts::add)
        }
        assertEquals("Failed to release database migration advisory lock", failure.message)
        assertEquals(ReceiptStatus.Failed, receipts.single().result)
        assertEquals(failure.message, receipts.single().failure)
        assertEquals(1, fake.executed.count { it.second == "SELECT pg_advisory_unlock(1684369509, 1835624306)" })
    }

    private class FakePostgresConnection(
        private val pids: ArrayDeque<Int>,
        initialApplied: List<AppliedMigration> = emptyList(),
        private var ledgerExists: Boolean = false,
        private val unlockResult: Boolean = true,
    ) {
        private var autoCommit = true
        private var readOnly = false
        private var lastPid = pids.firstOrNull() ?: 100
        val executed = mutableListOf<Pair<Boolean, String>>()
        val applied = initialApplied.toMutableList()
        private var pendingInserts = mutableListOf<AppliedMigration>()
        var sessionLockHeld = false

        fun asConnection(): Connection = Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, args ->
            when (method.name) {
                "setReadOnly" -> { readOnly = args[0] as Boolean; null }
                "isReadOnly" -> readOnly
                "setAutoCommit" -> { autoCommit = args[0] as Boolean; null }
                "getAutoCommit" -> autoCommit
                "commit" -> {
                    applied.addAll(pendingInserts)
                    pendingInserts.clear()
                    null
                }
                "rollback" -> {
                    pendingInserts.clear()
                    null
                }
                "close" -> null
                "isClosed" -> false
                "createStatement" -> statementProxy()
                "prepareStatement" -> preparedStatementProxy(args[0] as String)
                else -> error("Unsupported Connection method: ${method.name}")
            }
        } as Connection

        private fun nextPid(): Int {
            if (pids.isNotEmpty()) lastPid = pids.removeFirst()
            return lastPid
        }

        private fun statementProxy(): Statement = Proxy.newProxyInstance(
            Statement::class.java.classLoader,
            arrayOf(Statement::class.java),
        ) { _, method, args ->
            when (method.name) {
                "execute" -> {
                    val sql = args[0] as String
                    executed.add(autoCommit to sql)
                    if (sql.contains("CREATE TABLE IF NOT EXISTS public.schema_migrations")) ledgerExists = true
                    if (sql == "SELECT pg_advisory_lock(1684369509, 1835624306)") sessionLockHeld = true
                    true
                }
                "executeQuery" -> {
                    val sql = args[0] as String
                    executed.add(autoCommit to sql)
                    when (sql) {
                        "SELECT pg_backend_pid()" -> singleRowResultSet(listOf(nextPid()))
                        "SELECT pg_advisory_unlock(1684369509, 1835624306)" -> {
                            if (unlockResult) sessionLockHeld = false
                            singleRowResultSet(listOf(unlockResult))
                        }
                        "SELECT to_regclass('public.schema_migrations') IS NOT NULL" -> singleRowResultSet(listOf(ledgerExists))
                        "SELECT version, name, checksum FROM public.schema_migrations ORDER BY version" -> {
                            val rows = (applied + pendingInserts).sortedBy { it.version }.map { listOf<Any>(it.version, it.name, it.checksum) }
                            rowsResultSet(rows)
                        }
                        "SHOW standard_conforming_strings" -> singleRowResultSet(listOf("on"))
                        else -> error("Unsupported query: $sql")
                    }
                }
                "close" -> null
                else -> error("Unsupported Statement method: ${method.name}")
            }
        } as Statement

        private fun preparedStatementProxy(sql: String): PreparedStatement {
            val params = mutableMapOf<Int, String>()
            return Proxy.newProxyInstance(
                PreparedStatement::class.java.classLoader,
                arrayOf(PreparedStatement::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "setString" -> { params[args[0] as Int] = args[1] as String; null }
                    "executeUpdate" -> {
                        executed.add(autoCommit to sql)
                        val row = AppliedMigration(params.getValue(1), params.getValue(2), params.getValue(3))
                        if (autoCommit) applied.add(row) else pendingInserts.add(row)
                        1
                    }
                    "close" -> null
                    else -> error("Unsupported PreparedStatement method: ${method.name}")
                }
            } as PreparedStatement
        }

        private fun singleRowResultSet(row: List<Any>): ResultSet = rowsResultSet(listOf(row))

        private fun rowsResultSet(rows: List<List<Any>>): ResultSet {
            var index = -1
            return Proxy.newProxyInstance(
                ResultSet::class.java.classLoader,
                arrayOf(ResultSet::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "next" -> { index++; index < rows.size }
                    "getInt" -> rows[index][(args[0] as Int) - 1] as Int
                    "getBoolean" -> rows[index][(args[0] as Int) - 1] as Boolean
                    "getString" -> rows[index][(args[0] as Int) - 1] as String
                    "wasNull" -> false
                    "close" -> null
                    else -> error("Unsupported ResultSet method: ${method.name}")
                }
            } as ResultSet
        }
    }

    private fun awaitLockWaiter(db: Connection, predicate: String) {
        repeat(200) {
            if (db.scalar("SELECT EXISTS (SELECT 1 FROM pg_locks WHERE locktype = 'advisory' AND NOT granted AND $predicate)") == "t") return
            Thread.sleep(25)
        }
        error("PostgreSQL advisory lock waiter did not appear")
    }

    private fun migration(version: Int, sql: String) {
        val name = version.toString().padStart(4, '0') + "_fixture.sql"
        root.resolve("migrations").apply { mkdirs() }.resolve(name).writeText(sql)
    }

    private fun plan(connect: () -> Connection) = MigrationKernel.plan(spec, root, "git-sha", "runner", connect())

    private fun failedApply(connect: () -> Connection, plan: MigrationPlan): DeployReceipt {
        val receipts = mutableListOf<DeployReceipt>()
        val failure = assertFailsWith<IllegalStateException> {
            MigrationKernel.apply(plan, root, "failure", connect(), receipts::add)
        }
        assertEquals("Database migration failed; database details withheld", failure.message)
        return receipts.single().also { assertEquals(ReceiptStatus.Failed, it.result) }
    }

    private fun withDatabase(block: (() -> Connection) -> Unit) {
        val url = System.getenv("DEPENDEASY_TEST_POSTGRES_JDBC_URL")
            ?: File(".gradle/migration-test-jdbc.url").takeIf(File::isFile)?.readText()?.trim()
        assumeTrue(url != null, "Disposable PostgreSQL fixture not configured")
        require(url != null && Regex("""jdbc:postgresql://127\.0\.0\.1:[0-9]+/postgres\?[^#]+""").matches(url))
        val name = "migration_kernel_${UUID.randomUUID().toString().replace("-", "")}"
        DriverManager.getConnection(url).use { admin ->
            admin.execute("CREATE DATABASE $name")
            try {
                val target = url.replace("/postgres?", "/$name?")
                DriverManager.getConnection(target).use { db ->
                    for (role in listOf("anon", "authenticated")) {
                        db.execute("DO ${'$'}roles${'$'} BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '$role') THEN CREATE ROLE $role; END IF; END ${'$'}roles${'$'}")
                    }
                    println("PostgreSQL ${db.metaData.databaseProductVersion} migration kernel fixture")
                }
                block { DriverManager.getConnection(target) }
            } finally {
                admin.execute("DROP DATABASE $name WITH (FORCE)")
            }
        }
    }

    private fun Connection.execute(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.scalar(sql: String): String? = createStatement().use { statement ->
        statement.executeQuery(sql).use { rows -> if (rows.next()) rows.getString(1) else null }
    }
}
