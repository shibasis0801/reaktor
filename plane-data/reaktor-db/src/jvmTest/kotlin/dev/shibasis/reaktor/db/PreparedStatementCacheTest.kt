package dev.shibasis.reaktor.db

import app.cash.sqldelight.db.QueryResult
import dev.shibasis.reaktor.db.core.CachingConnection
import dev.shibasis.reaktor.db.core.CachingSqliteDriver
import dev.shibasis.reaktor.db.core.PreparedStatementCache
import dev.shibasis.reaktor.db.core.SqliteObjectDatabase
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@Serializable
private data class CachedRecord(val label: String, val count: Int)

class PreparedStatementCacheTest {
    @Test
    fun reusesPreparedStatementAndIsolatesParametersAcrossExecutions() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { raw ->
            val cache = PreparedStatementCache(maxEntries = 4)
            raw.createStatement().use { it.execute("CREATE TABLE items (id TEXT PRIMARY KEY, note TEXT)") }

            val insertSql = "INSERT INTO items (id, note) VALUES (?, ?)"
            val first = cache.borrow(raw, insertSql)
            first.setString(1, "a")
            first.setString(2, "alpha")
            first.executeUpdate()
            cache.release(insertSql, first, reusable = true)

            val second = cache.borrow(raw, insertSql)
            assertSame(first, second)
            // Only bind parameter 1; parameter 2 must be cleared to NULL rather than leaking "alpha".
            second.setString(1, "b")
            second.executeUpdate()
            cache.release(insertSql, second, reusable = true)

            assertEquals(1L, cache.hits)
            assertEquals(1L, cache.misses)

            val selectSql = "SELECT note FROM items WHERE id = ?"
            val query = cache.borrow(raw, selectSql)
            query.setString(1, "b")
            val note = query.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else "missing" }
            cache.release(selectSql, query, reusable = true)
            assertNull(note)

            cache.closeAll()
            assertTrue(first.isClosed)
            assertTrue(query.isClosed)
            assertEquals(0, cache.size)
        }
    }

    @Test
    fun evictsLeastRecentlyUsedStatementAndClosesIt() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { raw ->
            val cache = PreparedStatementCache(maxEntries = 2)
            val s1Sql = "SELECT 1"
            val s2Sql = "SELECT 2"
            val s3Sql = "SELECT 3"

            val s1 = cache.borrow(raw, s1Sql)
            cache.release(s1Sql, s1)
            val s2 = cache.borrow(raw, s2Sql)
            cache.release(s2Sql, s2)

            // Touch s1 so s2 becomes the least-recently-used entry.
            val s1Again = cache.borrow(raw, s1Sql)
            assertSame(s1, s1Again)
            cache.release(s1Sql, s1Again)

            val s3 = cache.borrow(raw, s3Sql)
            cache.release(s3Sql, s3)

            assertEquals(2, cache.size)
            assertEquals(1L, cache.evictions)
            assertFalse(s1.isClosed)
            assertTrue(s2.isClosed)
            assertFalse(s3.isClosed)

            cache.closeAll()
            assertTrue(s1.isClosed)
            assertTrue(s3.isClosed)
        }
    }

    @Test
    fun skipsCacheForDdlGeneratedKeysAndNonDefaultResultSetModes() {
        val raw = DriverManager.getConnection("jdbc:sqlite::memory:")
        val connection = CachingConnection(raw, maxCachedStatements = 8)
        try {
            connection.prepareStatement("CREATE TABLE seq (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT)").use {
                it.execute()
            }
            assertEquals(0, connection.statementCache.size)

            connection.prepareStatement("INSERT INTO seq (name) VALUES (?)", Statement.RETURN_GENERATED_KEYS).use { stmt ->
                stmt.setString(1, "one")
                stmt.executeUpdate()
            }
            assertEquals(0, connection.statementCache.size)

            assertFailsWith<SQLException> {
                connection.prepareStatement("SELECT name FROM seq", ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_READ_ONLY)
            }
            assertEquals(0, connection.statementCache.size)
            assertEquals(0L, connection.statementCache.misses)

            val selectSql = "SELECT name FROM seq WHERE id = ?"
            connection.prepareStatement(selectSql).use { stmt ->
                stmt.setInt(1, 1)
                stmt.executeQuery().use { rs ->
                    assertTrue(rs.next())
                    assertEquals("one", rs.getString(1))
                }
            }
            assertEquals(1, connection.statementCache.size)

            connection.prepareStatement(selectSql).use { stmt ->
                stmt.setInt(1, 1)
                stmt.executeQuery().use { rs ->
                    assertTrue(rs.next())
                    assertEquals("one", rs.getString(1))
                }
            }
            assertEquals(1L, connection.statementCache.hits)
        } finally {
            connection.close()
        }
        assertEquals(0, connection.statementCache.size)
        assertTrue(raw.isClosed)
    }

    @Test
    fun poisonedStatementsAreClosedRatherThanCached() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { raw ->
            val connection = CachingConnection(raw, maxCachedStatements = 4)
            connection.prepareStatement("CREATE TABLE uniq (id TEXT PRIMARY KEY)").use { it.execute() }
            val sql = "INSERT INTO uniq (id) VALUES (?)"
            connection.prepareStatement(sql).use { stmt ->
                stmt.setString(1, "dup")
                stmt.executeUpdate()
            }
            assertEquals(1, connection.statementCache.size)

            assertFailsWith<SQLException> {
                connection.prepareStatement(sql).use { stmt ->
                    stmt.setString(1, "dup")
                    stmt.executeUpdate()
                }
            }
            assertEquals(0, connection.statementCache.size)
            connection.close()
        }
    }

    @Test
    fun cachingSqliteDriverCachesAcrossObjectDatabaseOperationsAndCleansUpOnClose() = runTest {
        val dbFile = Files.createTempFile("reaktor-caching-driver", ".db")
        val driver = CachingSqliteDriver("jdbc:sqlite:${dbFile.toAbsolutePath()}", maxCachedStatements = 8)
        try {
            val db = SqliteObjectDatabase(driver, "cached")
            val store = db.store("items")
            repeat(20) { index ->
                store.put("k-$index", CachedRecord("item-$index", index))
            }
            // Clear the in-memory ObjectStore LRU so the gets also exercise SELECT statement reuse
            // alongside the single-statement INSERT ... ON CONFLICT ... RETURNING created_at upsert.
            store.cache.clear()
            repeat(20) { index ->
                assertEquals(CachedRecord("item-$index", index), store.get<CachedRecord>("k-$index")?.value)
            }
            assertTrue(driver.cacheHits() >= 30L, "Expected prepared statement reuse, hits=${driver.cacheHits()}")
            assertTrue(driver.cachedStatementCount() in 1..8)

            // Verify direct cursor null handling on nullable columns.
            val nullableValue = driver.executeQuery(
                null,
                "SELECT CAST(NULL AS INTEGER), CAST(NULL AS REAL), CAST(NULL AS TEXT)",
                { cursor ->
                    assertTrue(cursor.next().value)
                    QueryResult.Value(Triple(cursor.getLong(0), cursor.getDouble(1), cursor.getString(2)))
                },
                0,
            ).value
            assertEquals(Triple(null, null, null), nullableValue)
        } finally {
            driver.close()
            Files.deleteIfExists(dbFile)
        }
        assertEquals(0, driver.cachedStatementCount())
        assertEquals(0, driver.openConnectionCount())
    }

    @Test
    fun cachingSqliteDriverBoundsOpenConnectionsAcrossManyThreads() = runTest {
        val dbFile = Files.createTempFile("reaktor-bounded-pool", ".db")
        val props = java.util.Properties().apply {
            put("journal_mode", "WAL")
            put("busy_timeout", "5000")
        }
        val driver = CachingSqliteDriver(
            "jdbc:sqlite:${dbFile.toAbsolutePath()}",
            properties = props,
            maxCachedStatements = 8,
            maxConnections = 3,
        )
        try {
            val db = SqliteObjectDatabase(driver, "bounded")
            val store = db.store("items")
            store.put("seed", CachedRecord("seed", 0))
            val workers = java.util.concurrent.Executors.newFixedThreadPool(16)
            try {
                val futures = (1..48).map { index ->
                    workers.submit<Int> {
                        kotlinx.coroutines.runBlocking {
                            if (index % 4 == 0) {
                                store.put("k-$index", CachedRecord("v-$index", index))
                            }
                            assertNotNull(store.get<CachedRecord>("seed"))
                        }
                        driver.openConnectionCount()
                    }
                }
                val peak = futures.maxOf { it.get() }
                assertTrue(peak in 1..3, "Expected bounded pool <= 3 connections, saw $peak")
            } finally {
                workers.shutdownNow()
            }
            assertTrue(driver.openConnectionCount() in 1..3)
        } finally {
            driver.close()
            Files.deleteIfExists(dbFile)
        }
    }
}
