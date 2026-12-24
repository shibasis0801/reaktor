package dev.shibasis.reaktor.db

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.shibasis.reaktor.db.core.SqliteObjectDatabase
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class AsyncNote(val title: String)

private class AsyncDriver(private val driver: SqlDriver) : SqlDriver by driver {
    var schemaExecutions = 0

    override fun execute(identifier: Int?, sql: String, parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<Long> =
        QueryResult.AsyncValue {
            yield()
            if (sql.startsWith("CREATE TABLE IF NOT EXISTS object_db_")) schemaExecutions++
            driver.execute(identifier, sql, parameters, binders).await()
        }

    override fun <R> executeQuery(identifier: Int?, sql: String, mapper: (SqlCursor) -> QueryResult<R>, parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<R> =
        QueryResult.AsyncValue {
            yield()
            driver.executeQuery(identifier, sql, mapper, parameters, binders).await()
        }
}

class SqliteObjectDatabaseAsyncTest {
    @Test
    fun createsTheDriverAndExecutesReadsAndWritesOnTheDatabaseDispatcher() = runTest {
        val caller = Thread.currentThread()
        val threads = mutableListOf<Thread>()
        Executors.newSingleThreadExecutor { operation -> Thread(operation, "object-database-test") }
            .asCoroutineDispatcher().use { dispatcher ->
                val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
                try {
                    val recording = object : SqlDriver by driver {
                        override fun execute(
                            identifier: Int?,
                            sql: String,
                            parameters: Int,
                            binders: (SqlPreparedStatement.() -> Unit)?,
                        ): QueryResult<Long> {
                            threads += Thread.currentThread()
                            return driver.execute(identifier, sql, parameters, binders)
                        }

                        override fun <R> executeQuery(
                            identifier: Int?,
                            sql: String,
                            mapper: (SqlCursor) -> QueryResult<R>,
                            parameters: Int,
                            binders: (SqlPreparedStatement.() -> Unit)?,
                        ): QueryResult<R> {
                            threads += Thread.currentThread()
                            return driver.executeQuery(identifier, sql, mapper, parameters, binders)
                        }
                    }
                    val database = SqliteObjectDatabase(
                        driverFactory = {
                            threads += Thread.currentThread()
                            recording
                        },
                        name = "dispatch",
                        dispatcher = dispatcher,
                    )
                    assertTrue(threads.isEmpty())
                    val notes = database.store("notes")
                    notes.put("one", AsyncNote("Written"))
                    assertEquals("Written", notes.get<AsyncNote>("one")?.value?.title)
                    notes.delete("one")
                    assertTrue(threads.size >= 5)
                    val background = threads.distinct().single()
                    assertNotEquals(caller, background)
                    assertEquals("object-database-test", background.name)
                } finally {
                    driver.close()
                }
            }
    }

    @Test
    fun asyncDriverInitializesOnceAndAwaitsEveryMutation() = runTest {
        val driver = AsyncDriver(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))
        val db = SqliteObjectDatabase({ driver }, "async", dispatcher = StandardTestDispatcher(testScheduler))
        listOf(async { db.ready() }, async { db.ready() }).awaitAll()
        assertEquals(1, driver.schemaExecutions)
        val notes = db.store("notes")
        notes.put("one", AsyncNote("First"))
        notes.put("two", AsyncNote("Second"))
        assertEquals(2, notes.getAll<AsyncNote>().size)
        val renamed = db.quarantine("notes", "one")!!
        assertEquals("First", notes.get<AsyncNote>(renamed)?.value?.title)
        assertTrue(db.exportRaw().none { it.key == "one" })
        notes.delete(renamed)
        assertNull(notes.get<AsyncNote>(renamed))
        assertNull(db.quarantine("notes", "missing"))
        notes.clear()
        assertTrue(notes.getAll<AsyncNote>().isEmpty())
        notes.put("one", AsyncNote("Again"))
        db.clear()
        assertTrue(db.exportRaw().isEmpty())
        driver.close()
    }

    @Test
    fun asyncDeleteAllRunsInOneTransaction() = runTest {
        val driver = AsyncDriver(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))
        val db = SqliteObjectDatabase({ driver }, "async", dispatcher = StandardTestDispatcher(testScheduler))
        db.importRaw((1..50).map { RawObject("n$it", "notes", "{\"title\":\"$it\"}", 1, 1) })
        db.deleteAll("notes", (1..49).map { "n$it" })
        assertEquals(listOf("n50"), db.exportRaw().map { it.key })
        driver.close()
    }

    @Test
    fun asyncImportPreservesPayloadAndTimestamps() = runTest {
        val driver = AsyncDriver(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))
        val db = SqliteObjectDatabase({ driver }, "async", dispatcher = StandardTestDispatcher(testScheduler))
        val rows = listOf(RawObject("one", "notes", "{\"title\":\"Migrated\"}", 100, 200))
        db.importRaw(rows)
        assertEquals(rows, db.exportRaw())
        assertEquals("Migrated", db.store("notes").get<AsyncNote>("one")?.value?.title)
        driver.close()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun directDriverRunsDeterministicallyOnCallerTestDispatcher() = runTest {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            val caller = Thread.currentThread()
            val threads = mutableListOf<Thread>()
            val recording = object : SqlDriver by driver {
                override fun execute(
                    identifier: Int?,
                    sql: String,
                    parameters: Int,
                    binders: (SqlPreparedStatement.() -> Unit)?,
                ): QueryResult<Long> {
                    threads += Thread.currentThread()
                    return driver.execute(identifier, sql, parameters, binders)
                }

                override fun <R> executeQuery(
                    identifier: Int?,
                    sql: String,
                    mapper: (SqlCursor) -> QueryResult<R>,
                    parameters: Int,
                    binders: (SqlPreparedStatement.() -> Unit)?,
                ): QueryResult<R> {
                    threads += Thread.currentThread()
                    return driver.executeQuery(identifier, sql, mapper, parameters, binders)
                }
            }
            val database = SqliteObjectDatabase(recording, "sync-test")
            var restored: String? = null
            val job = launch(StandardTestDispatcher(testScheduler)) {
                val notes = database.store("notes")
                notes.put("one", AsyncNote("Deterministic"))
                restored = notes.get<AsyncNote>("one")?.value?.title
            }
            runCurrent()
            assertTrue(job.isCompleted)
            assertEquals("Deterministic", restored)
            assertEquals(listOf(caller), threads.distinct())
        } finally {
            driver.close()
        }
    }

    @Test
    fun directDriverHonorsExplicitDispatcher() = runTest {
        val caller = Thread.currentThread()
        val threads = mutableListOf<Thread>()
        Executors.newSingleThreadExecutor { operation -> Thread(operation, "direct-driver-dispatch") }
            .asCoroutineDispatcher().use { dispatcher ->
                val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
                try {
                    val recording = object : SqlDriver by driver {
                        override fun execute(
                            identifier: Int?,
                            sql: String,
                            parameters: Int,
                            binders: (SqlPreparedStatement.() -> Unit)?,
                        ): QueryResult<Long> {
                            threads += Thread.currentThread()
                            return driver.execute(identifier, sql, parameters, binders)
                        }

                        override fun <R> executeQuery(
                            identifier: Int?,
                            sql: String,
                            mapper: (SqlCursor) -> QueryResult<R>,
                            parameters: Int,
                            binders: (SqlPreparedStatement.() -> Unit)?,
                        ): QueryResult<R> {
                            threads += Thread.currentThread()
                            return driver.executeQuery(identifier, sql, mapper, parameters, binders)
                        }
                    }
                    val database = SqliteObjectDatabase(recording, "explicit-dispatch", dispatcher = dispatcher)
                    database.store("notes").put("one", AsyncNote("Dispatched"))
                    assertEquals("Dispatched", database.store("notes").get<AsyncNote>("one")?.value?.title)
                    val background = threads.distinct().single()
                    assertNotEquals(caller, background)
                    assertEquals("direct-driver-dispatch", background.name)
                } finally {
                    driver.close()
                }
            }
    }

    @Test
    fun driverFactoryDefaultsToAsyncDispatcher() = runTest {
        val caller = Thread.currentThread()
        val threads = mutableListOf<Thread>()
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            val recording = object : SqlDriver by driver {
                override fun execute(
                    identifier: Int?,
                    sql: String,
                    parameters: Int,
                    binders: (SqlPreparedStatement.() -> Unit)?,
                ): QueryResult<Long> {
                    threads += Thread.currentThread()
                    return driver.execute(identifier, sql, parameters, binders)
                }

                override fun <R> executeQuery(
                    identifier: Int?,
                    sql: String,
                    mapper: (SqlCursor) -> QueryResult<R>,
                    parameters: Int,
                    binders: (SqlPreparedStatement.() -> Unit)?,
                ): QueryResult<R> {
                    threads += Thread.currentThread()
                    return driver.executeQuery(identifier, sql, mapper, parameters, binders)
                }
            }
            val database = SqliteObjectDatabase(
                driverFactory = {
                    threads += Thread.currentThread()
                    recording
                },
                name = "default-async",
            )
            assertTrue(threads.isEmpty())
            database.store("notes").put("one", AsyncNote("OffCaller"))
            assertEquals("OffCaller", database.store("notes").get<AsyncNote>("one")?.value?.title)
            assertTrue(threads.isNotEmpty())
            assertTrue(threads.none { it == caller })
        } finally {
            driver.close()
        }
    }
}
