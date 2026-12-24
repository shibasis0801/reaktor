package dev.shibasis.reaktor.auth

import dev.shibasis.reaktor.auth.services.AuthRetentionReaper
import dev.shibasis.reaktor.auth.services.RetentionSweepReport
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant

class AuthRetentionReaperTest {
    private val now = OffsetDateTime.of(2026, 11, 25, 0, 0, 0, 0, ZoneOffset.UTC)
    private val clock = object : Clock {
        override fun now() = Instant.parse(now.toInstant().toString())
    }

    @Test
    fun h2DryRunAndBoundedSweepsPreserveFreshAndReferencedRows() = runBlocking {
        val url = "jdbc:h2:mem:${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"
        withSchema(url) { fixture -> verifySweeps(url, fixture) }
    }

    @Test
    fun postgresDryRunAndBoundedSweepsPreserveFreshAndReferencedRows() = runBlocking {
        val marker = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .map { it.resolve(".gradle/auth-retention-fixture.url") }
            .firstOrNull(Files::isRegularFile)
        assumeTrue("No disposable PostgreSQL fixture", marker != null)
        val url = Files.readString(requireNotNull(marker)).trim()
        require(Regex("""jdbc:postgresql://127\.0\.0\.1:[0-9]+/auth_retention_fixture\?[^#]+""").matches(url))
        withSchema(url) { fixture ->
            verifySweeps(url, fixture)
            verifyConcurrentReference(url, fixture)
            println("Verified dry-run, bounded sweeps, and concurrent FK protection on PostgreSQL ${fixture.metaData.databaseProductVersion}")
        }
    }

    private suspend fun verifySweeps(url: String, fixture: Connection) {
        fixture.insertSession(1, -70)
        fixture.insertSession(2, -60)
        fixture.insertSession(3, -50)
        fixture.insertSession(4, -49)
        fixture.insertSession(5, -45)
        fixture.insertSession(6, -40)
        fixture.insertSession(7, -37)
        fixture.insertSession(8, -30)
        fixture.insertSession(9, 40)

        fixture.insertToken(11, 5, -45)
        fixture.insertToken(12, 9, -31)
        fixture.insertToken(13, 5, 90, revoked = -35)
        fixture.insertToken(14, 6, 20)
        fixture.insertToken(15, 9, -30)
        fixture.insertToken(16, 9, 20, revoked = -30)

        fixture.insertAudit(21, null, -125)
        fixture.insertAudit(22, 4, -120)
        fixture.insertAudit(23, null, -110)
        fixture.insertAudit(24, 7, -5)
        fixture.insertAudit(25, 9, -90)

        val before = listOf(
            (1..9).map { id(it) to null },
            listOf(11 to 5, 12 to 9, 13 to 5, 14 to 6, 15 to 9, 16 to 9).map { (row, session) ->
                id(row) to id(session)
            },
            listOf(id(21) to null, id(22) to id(4), id(23) to null, id(24) to id(7), id(25) to id(9)),
        )
        assertEquals(before, fixture.rows())
        assertEquals(RetentionSweepReport(3, 3, 3, true), reaper(url).sweep())
        assertEquals(before, fixture.rows())

        val live = reaper(url, dryRun = false)
        assertEquals(RetentionSweepReport(2, 2, 2, false), live.sweep())
        assertEquals((3..9).map { id(it) }, fixture.rows()[0].map { it.first })
        assertEquals(listOf(13, 14, 15, 16).map { id(it) }, fixture.rows()[1].map { it.first })
        assertEquals(listOf(23, 24, 25).map { id(it) }, fixture.rows()[2].map { it.first })
        assertEquals(RetentionSweepReport(1, 2, 1, false), live.sweep())
        assertEquals(RetentionSweepReport(0, 1, 0, false), live.sweep())
        assertEquals(RetentionSweepReport(0, 0, 0, false), live.sweep())
        assertEquals(
            listOf(
                (6..9).map { id(it) to null },
                listOf(id(14) to id(6), id(15) to id(9), id(16) to id(9)),
                listOf(id(24) to id(7), id(25) to id(9)),
            ),
            fixture.rows(),
        )
    }

    private suspend fun verifyConcurrentReference(url: String, fixture: Connection) {
        fixture.insertSession(31, -80)
        fixture.insertSession(32, -75)
        DriverManager.getConnection(url).use { writer ->
            writer.autoCommit = false
            writer.insertToken(33, 31, 15)
            assertEquals(RetentionSweepReport(0, 1, 0, false), reaper(url, dryRun = false).sweep())
            assertEquals(listOf(6, 7, 8, 9, 31).map { id(it) }, fixture.rows()[0].map { it.first })
            writer.commit()
        }
        assertEquals(RetentionSweepReport(0, 0, 0, false), reaper(url, dryRun = false).sweep())
        assertEquals(id(33) to id(31), fixture.rows()[1].last())
    }

    private fun reaper(url: String, dryRun: Boolean = true) =
        AuthRetentionReaper({ DriverManager.getConnection(url) }, AuthRetentionReaper.Policy(batchSize = 2, dryRun = dryRun), clock)

    private suspend fun withSchema(url: String, check: suspend (Connection) -> Unit) {
        DriverManager.getConnection(url).use { fixture ->
            fixture.execute("CREATE SCHEMA heimdall")
            try {
                fixture.execute("CREATE TABLE heimdall.session (id uuid PRIMARY KEY, expires_at timestamp with time zone NOT NULL)")
                fixture.execute(
                    "CREATE TABLE heimdall.refresh_token (id uuid PRIMARY KEY, session_id uuid NOT NULL " +
                        "REFERENCES heimdall.session(id) ON DELETE CASCADE, expires_at timestamp with time zone NOT NULL, revoked_at timestamp with time zone)"
                )
                fixture.execute(
                    "CREATE TABLE heimdall.auth_audit_event (id uuid PRIMARY KEY, session_id uuid " +
                        "REFERENCES heimdall.session(id) ON DELETE SET NULL, created_at timestamp with time zone NOT NULL)"
                )
                check(fixture)
            } finally {
                fixture.execute("DROP SCHEMA heimdall CASCADE")
            }
        }
    }

    private fun Connection.insertSession(key: Int, expires: Long) =
        execute("INSERT INTO heimdall.session (id, expires_at) VALUES (?, ?)", id(key), now.plusDays(expires))

    private fun Connection.insertToken(key: Int, session: Int, expires: Long, revoked: Long? = null) =
        execute(
            "INSERT INTO heimdall.refresh_token (id, session_id, expires_at, revoked_at) VALUES (?, ?, ?, ?)",
            id(key), id(session), now.plusDays(expires), revoked?.let(now::plusDays),
        )

    private fun Connection.insertAudit(key: Int, session: Int?, created: Long) =
        execute(
            "INSERT INTO heimdall.auth_audit_event (id, session_id, created_at) VALUES (?, ?, ?)",
            id(key), session?.let(::id), now.plusDays(created),
        )

    private fun Connection.execute(sql: String, vararg values: Any?) {
        prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.execute()
        }
    }

    private fun Connection.rows(): List<List<Pair<UUID, UUID?>>> = listOf(
        "SELECT id, CAST(NULL AS uuid) FROM heimdall.session ORDER BY id",
        "SELECT id, session_id FROM heimdall.refresh_token ORDER BY id",
        "SELECT id, session_id FROM heimdall.auth_audit_event ORDER BY id",
    ).map { sql ->
        createStatement().use { statement ->
            statement.executeQuery(sql).use { result ->
                buildList {
                    while (result.next()) add(result.getObject(1, UUID::class.java) to result.getObject(2, UUID::class.java))
                }
            }
        }
    }

    private fun id(key: Int) = UUID(0, key.toLong())
}
