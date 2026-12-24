package dev.shibasis.reaktor.db.core

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import dev.shibasis.reaktor.core.utils.runCatchingCancellable

internal class ObjectTable(
    private val driver: SqlDriver,
    private val name: String,
    private val valueType: String,
) {
    /**
     * Keeps the highest version this table ever retired, by deleting a row or moving it to another key, inside
     * the statement that retired it. A new row starts above it, so no address ever takes back a version. Once in
     * place, opening needs no write lock, so a file another process holds still opens for reading.
     */
    private val retiredTable = "CREATE TABLE IF NOT EXISTS $RETIRED_VERSIONS " +
        "(object_table TEXT NOT NULL PRIMARY KEY, floor INTEGER NOT NULL)"
    private val retiredRow = "SELECT floor FROM $RETIRED_VERSIONS WHERE object_table = '$name'"
    private val seedRetired = "INSERT OR IGNORE INTO $RETIRED_VERSIONS (object_table, floor) " +
        "SELECT '$name', coalesce(max(version), -1) FROM $name"
    private val updatedAtIndexName = "${name}_updated_at"
    private val updatedAtIndexQuery =
        "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = '$updatedAtIndexName'"
    private val createUpdatedAtIndex =
        "CREATE INDEX IF NOT EXISTS $updatedAtIndexName ON $name (store_name, updated_at)"
    private val retireTriggers = listOf(
        retireOn("deleted", "AFTER DELETE ON $name"),
        retireOn(
            "moved",
            "AFTER UPDATE OF key, store_name ON $name " +
                "WHEN OLD.key IS NOT NEW.key OR OLD.store_name IS NOT NEW.store_name",
        ),
    )

    suspend fun open() {
        if ((runCatchingCancellable { currentBusyTimeout().await() }.getOrNull() ?: 0L) < MIN_BUSY_TIMEOUT_MILLIS) {
            configure("PRAGMA busy_timeout=$MIN_BUSY_TIMEOUT_MILLIS").await()
        }
        pragmas.forEach { configure(it).await() }
        create().await()
        if (!hasVersion().await()) {
            runCatchingCancellable { addVersion().await() }.onFailure { if (!hasVersion().await()) throw it }
        }
        if (!hasUpdatedAtIndex().await()) {
            driver.execute(null, createUpdatedAtIndex, 0).await()
        }
        driver.execute(null, retiredTable, 0).await()
        if (!seeded().await()) driver.execute(null, seedRetired, 0).await()
        retireTriggers.forEach { driver.execute(null, it, 0).await() }
    }

    fun openSynchronous() {
        if ((runCatching { currentBusyTimeout().value }.getOrNull() ?: 0L) < MIN_BUSY_TIMEOUT_MILLIS) {
            configure("PRAGMA busy_timeout=$MIN_BUSY_TIMEOUT_MILLIS").value
        }
        pragmas.forEach { configure(it).value }
        create().value
        if (!hasVersion().value) {
            runCatching { addVersion().value }.onFailure { if (!hasVersion().value) throw it }
        }
        if (!hasUpdatedAtIndex().value) {
            driver.execute(null, createUpdatedAtIndex, 0).value
        }
        driver.execute(null, retiredTable, 0).value
        if (!seeded().value) driver.execute(null, seedRetired, 0).value
        retireTriggers.forEach { driver.execute(null, it, 0).value }
    }

    private fun hasUpdatedAtIndex(): QueryResult<Boolean> =
        driver.executeQuery(null, updatedAtIndexQuery, { cursor -> QueryResult.Value(cursor.next().value) }, 0)

    private fun seeded(): QueryResult<Boolean> =
        driver.executeQuery(null, retiredRow, { cursor -> QueryResult.Value(cursor.next().value) }, 0)

    private fun retireOn(event: String, trigger: String): String =
        "CREATE TRIGGER IF NOT EXISTS ${name}_retire_$event $trigger BEGIN " +
            "UPDATE $RETIRED_VERSIONS SET floor = max(floor, OLD.version) WHERE object_table = '$name'; END"

    private fun create(): QueryResult<Long> = driver.execute(
        null,
        """
        CREATE TABLE IF NOT EXISTS $name (
            key TEXT NOT NULL,
            value $valueType NOT NULL,
            store_name TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            version INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (store_name, key)
        )
        """.trimIndent(),
        0,
    )

    private fun currentBusyTimeout(): QueryResult<Long?> =
        driver.executeQuery(null, "PRAGMA busy_timeout", { cursor ->
            QueryResult.Value(if (cursor.next().value) cursor.getLong(0) else null)
        }, 0)

    private fun configure(sql: String): QueryResult<Unit> =
        driver.executeQuery(null, sql, { cursor ->
            cursor.next().value
            QueryResult.Value(Unit)
        }, 0)

    fun hasVersion(): QueryResult<Boolean> = driver.executeQuery(
        null, "PRAGMA table_info($name)", { cursor ->
            var present = false
            while (cursor.next().value) if (cursor.getString(1) == "version") present = true
            QueryResult.Value(present)
        }, 0,
    )

    private fun addVersion() =
        driver.execute(null, "ALTER TABLE $name ADD COLUMN version INTEGER NOT NULL DEFAULT 0", 0)
}

/** One row per object table, named outside the `object_db_` prefix that legacy table renames scan. */
private const val RETIRED_VERSIONS = "reaktor_retired_versions"

/** SQL for the version a new row starts at: one above every version [table] has retired. */
internal fun firstVersionSql(table: String): String =
    "coalesce((SELECT floor + 1 FROM $RETIRED_VERSIONS WHERE object_table = '$table'), 0)"

/** The version an update allocates: the row's current version is the highest its address ever held. */
internal fun versionAfter(expected: Long): Long {
    require(expected in 0 until Long.MAX_VALUE) { "Version $expected cannot advance" }
    return expected + 1
}

private const val MIN_BUSY_TIMEOUT_MILLIS = 5_000L

private val pragmas = listOf(
    "PRAGMA journal_mode=WAL",
    "PRAGMA journal_size_limit=67108864",
)
