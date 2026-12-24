package dev.shibasis.reaktor.db

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shibasis.reaktor.db.core.CachingSqliteDriver
import dev.shibasis.reaktor.db.core.ExpireAfter
import dev.shibasis.reaktor.db.core.SqliteObjectDatabase
import dev.shibasis.reaktor.db.core.TimestampProvider
import dev.shibasis.reaktor.db.core.createCachingSqliteDriver
import dev.shibasis.reaktor.db.core.sweepExpired
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class VersionedSqliteTest {
    @Test
    fun openingALegacyFileAddsVersionsAndConfiguresWal() = runTest {
        val directory = Files.createTempDirectory("versioned-objects")
        val file = directory.resolve("objects.sqlite")
        val url = "jdbc:sqlite:$file"
        try {
            createCachingSqliteDriver(url).use { driver ->
                driver.execute(
                    null,
                    """
                    CREATE TABLE object_db_legacy (
                        key TEXT NOT NULL, value TEXT NOT NULL, store_name TEXT NOT NULL,
                        created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY (store_name, key)
                    )
                    """.trimIndent(),
                    0,
                ).await()
                driver.execute(
                    null,
                    """INSERT INTO object_db_legacy VALUES ('one', '"legacy"', 'notes', 1, 1)""",
                    0,
                ).await()
                val database = SqliteObjectDatabase(driver, "legacy")
                assertEquals("legacy", database.note("one")?.value)
                assertEquals(0L, database.note("one")?.version)
                assertEquals("wal", driver.pragma("journal_mode"))
                assertEquals("5000", driver.pragma("busy_timeout"))
                assertEquals("67108864", driver.pragma("journal_size_limit"))
                assertTrue(database.replaceNote("one", 0, "fresh"))
                assertFalse(database.replaceNote("one", 0, "stale"))
            }
            JdbcSqliteDriver(url).use { driver ->
                val reopened = SqliteObjectDatabase(driver, "legacy")
                assertEquals("fresh", reopened.note("one")?.value)
                assertEquals(1L, reopened.note("one")?.version)
            }
        } finally {
            directory.toFile().deleteTreeSafely(within = directory.parent.toFile())
        }
    }

    @Test
    fun equalPayloadsAdvanceVersionsAndBatchesAreAllOrNothing() = runTest {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val database = SqliteObjectDatabase(driver, "batch")
            assertTrue(database.replaceNote("one", null, "same"))
            val before = checkNotNull(database.note("one"))
            assertTrue(database.replaceNote("one", before.version, "same"))
            assertFalse(database.replaceNote("one", before.version, "stale"))
            val current = checkNotNull(database.note("one"))
            assertEquals(before.version + 1, current.version)
            val writes = listOf(
                VersionedWrite("notes", "two", "\"inserted\"", null),
                VersionedWrite("notes", "one", "\"updated\"", current.version)
            )
            assertFalse(database.commit(WriteBatch(writes + VersionedWrite("notes", "missing", "\"bad\"", 0))))
            assertNull(database.note("two"))
            assertEquals(current, database.note("one"))
            assertTrue(database.commit(WriteBatch(writes)))
            assertEquals("inserted", database.note("two")?.value)
            assertEquals("updated", database.note("one")?.value)
            assertEquals(current.version + 1, database.note("one")?.version)
        }
    }

    @Test
    fun aDeletedClearedOrMovedAddressNeverTakesBackAVersion() = runTest {
        val directory = Files.createTempDirectory("versioned-retired")
        val url = "jdbc:sqlite:${directory.resolve("objects.sqlite")}"
        try {
            val stale = JdbcSqliteDriver(url).use { driver ->
                val database = SqliteObjectDatabase(driver, "retired")
                assertTrue(database.replaceNote("one", null, "first"))
                assertTrue(database.replaceNote("one", 0, "second"))
                val held = checkNotNull(database.note("one"))
                database.delete("notes", "one")
                assertTrue(database.replaceNote("one", null, "reborn"))
                val reborn = checkNotNull(database.note("one"))
                assertTrue(reborn.version > held.version, "a reinsert starts above the deleted row")
                assertFalse(database.replaceNote("one", held.version, "stale"))
                assertEquals("reborn", database.note("one")?.value)

                database.delete("notes", "one")
                database.put("notes", "one", "upserted", String.serializer())
                assertTrue(checkNotNull(database.note("one")).version > reborn.version)
                checkNotNull(database.note("one"))
            }
            JdbcSqliteDriver(url).use { driver ->
                val reopened = SqliteObjectDatabase(driver, "retired")
                reopened.clear("notes")
                assertTrue(reopened.replaceNote("one", null, "after reopen"))
                val fresh = checkNotNull(reopened.note("one"))
                assertTrue(fresh.version > stale.version, "the floor survives a reopen and a cleared store")
                assertFalse(reopened.replaceNote("one", stale.version, "stale"))

                val moved = checkNotNull(reopened.quarantine("notes", "one"))
                assertTrue(checkNotNull(reopened.note(moved)).version > fresh.version)
                assertTrue(reopened.replaceNote("one", null, "after move"))
                assertTrue(checkNotNull(reopened.note("one")).version > fresh.version)
                assertFalse(reopened.replaceNote("one", fresh.version, "stale"))
                assertTrue(reopened.replaceNote("untouched", null, "first"))
            }
        } finally {
            directory.toFile().deleteTreeSafely(within = directory.parent.toFile())
        }
    }

    @Test
    fun retentionSweepRemovesDeadShellsAndPreservesRetiredVersions() = runTest {
        var now = 1_000L
        val clock = object : TimestampProvider {
            override fun getTimestamp(): Long = now
        }
        val directory = Files.createTempDirectory("versioned-sweep")
        val url = "jdbc:sqlite:${directory.resolve("sweep.sqlite")}"
        try {
            CachingSqliteDriver(url, maxConnections = 2).use { driver ->
                val database = SqliteObjectDatabase(driver, "sweep", timestampProvider = clock)
                val store = database.store("shells") {
                    retention = ExpireAfter(500.milliseconds) { now }
                }
                assertTrue(database.replace("shells", "dead-1", null, "old-1", String.serializer()))
                assertTrue(database.replace("shells", "dead-1", 0, "old-1b", String.serializer()))
                val retiredVersion = checkNotNull(database.shell("dead-1")).version
                now = 1_200L
                assertTrue(database.replace("shells", "dead-2", null, "old-2", String.serializer()))
                now = 1_900L
                assertTrue(database.replace("shells", "alive", null, "fresh", String.serializer()))

                assertEquals(1, store.sweepExpired(limit = 1))
                assertNull(database.shell("dead-1"))
                assertEquals(1, store.sweepExpired())
                assertNull(database.shell("dead-2"))
                assertEquals("fresh", database.shell("alive")?.value)

                assertTrue(database.replace("shells", "dead-1", null, "reborn", String.serializer()))
                val reborn = checkNotNull(database.shell("dead-1"))
                assertTrue(reborn.version > retiredVersion, "Swept dead-shell key must never reclaim retired version")
                assertFalse(database.replace("shells", "dead-1", retiredVersion, "stale", String.serializer()))
            }
            CachingSqliteDriver(url, maxConnections = 2).use { driver ->
                val reopened = SqliteObjectDatabase(driver, "sweep")
                assertEquals("fresh", reopened.shell("alive")?.value)
                assertEquals("reborn", reopened.shell("dead-1")?.value)
                assertEquals("wal", driver.pragma("journal_mode"))
            }
        } finally {
            directory.toFile().deleteTreeSafely(within = directory.parent.toFile())
        }
    }

    @Test
    fun unchangedGaugeUpdatesDoNotBloatRetainedSqlJournal() = runTest {
        var now = 100L
        val clock = object : TimestampProvider {
            override fun getTimestamp(): Long = now
        }
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val database = SqliteObjectDatabase(
                driver,
                "gauges",
                timestampProvider = clock,
                journalStorePrefix = "tracked.",
            )
            database.put("tracked.metrics", "cpu", "42", String.serializer())
            repeat(20) {
                now += 10
                database.put("tracked.metrics", "cpu", "42", String.serializer())
            }
            val afterNoOps = database.readChanges("tracked.metrics", 0, 256)
            assertEquals(1, afterNoOps.size)
            val versionBefore = checkNotNull(
                database.getVersioned("tracked.metrics", "cpu", String::class, String.serializer()),
            ).version
            assertTrue(versionBefore >= 20L, "Integer versions must still advance on equal-payload writes")

            now += 10
            assertTrue(database.replace("tracked.metrics", "cpu", versionBefore, "43", String.serializer()))
            val afterChange = database.readChanges("tracked.metrics", 0, 256)
            assertEquals(2, afterChange.size)
            assertEquals("\"43\"", afterChange.last().payload)
        }
    }

    @Test
    fun readOnlySqliteDatabaseRejectsEveryMutationPath() = runTest {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val writable = SqliteObjectDatabase(driver, "ro")
            writable.put("notes", "one", "keep", String.serializer())

            val readOnly = SqliteObjectDatabase.readOnly(driver, "ro")
            assertEquals("keep", readOnly.note("one")?.value)
            assertFailsWith<IllegalStateException> { readOnly.put("notes", "two", "fail", String.serializer()) }
            assertFailsWith<IllegalStateException> { readOnly.delete("notes", "one") }
            assertFailsWith<IllegalStateException> { readOnly.deleteAll("notes", listOf("one")) }
            assertFailsWith<IllegalStateException> { readOnly.deleteUpdatedBefore("notes", Long.MAX_VALUE) }
            assertFailsWith<IllegalStateException> { readOnly.clear("notes") }
            assertFailsWith<IllegalStateException> { readOnly.clear() }
            assertFailsWith<IllegalStateException> {
                readOnly.replace("notes", "one", 0, "fail", String.serializer())
            }
            assertEquals("keep", writable.get("notes", "one", String::class, String.serializer())?.value)
        }
    }

    private suspend fun SqliteObjectDatabase.shell(key: String) =
        getVersioned("shells", key, String::class, String.serializer())

    private suspend fun SqliteObjectDatabase.note(key: String) =
        getVersioned("notes", key, String::class, String.serializer())

    private suspend fun SqliteObjectDatabase.replaceNote(key: String, version: Long?, value: String) =
        replace("notes", key, version, value, String.serializer())

    private suspend fun SqlDriver.pragma(name: String): String? =
        executeQuery(null, "PRAGMA $name", { cursor ->
            QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null)
        }, 0).await()
}
