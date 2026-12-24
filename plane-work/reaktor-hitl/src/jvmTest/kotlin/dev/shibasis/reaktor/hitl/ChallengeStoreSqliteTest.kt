package dev.shibasis.reaktor.hitl

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shibasis.reaktor.db.core.SqliteObjectDatabase
import dev.shibasis.reaktor.hitl.model.Challenge
import dev.shibasis.reaktor.hitl.model.ChallengeKind
import dev.shibasis.reaktor.hitl.model.ChallengePhase
import dev.shibasis.reaktor.hitl.store.ChallengeStore
import dev.shibasis.reaktor.hitl.store.RevisionConflict
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ChallengeStoreSqliteTest {
    @Test
    fun sqliteFencesWritersStartingFromALegacyRevision() = runTest {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val first = ChallengeStore(SqliteObjectDatabase(driver, "hitl"))
            val second = ChallengeStore(SqliteObjectDatabase(driver, "hitl"))
            val entry = legacyChallenge()
            first.save(entry)
            val snapshot = requireNotNull(second.find(entry.id))
            val resolved = entry.copy(phase = ChallengePhase.Resolved, revision = 1)
            val declined = entry.copy(phase = ChallengePhase.Declined, revision = 1)

            assertEquals(resolved, first.compareAndSet(entry, 0, resolved))
            val conflict = assertFailsWith<RevisionConflict> { second.compareAndSet(snapshot, 0, declined) }
            assertEquals(1L, conflict.actual)
            assertEquals(resolved, second.find(entry.id))
        }
    }

    private fun legacyChallenge() = Challenge(
        id = "legacy",
        kind = ChallengeKind.Approval,
        title = "Work item",
        requesterId = "requester",
        requesterName = "Requester",
        createdAtMillis = 0,
        expiresAtMillis = 30_000,
    )
}
