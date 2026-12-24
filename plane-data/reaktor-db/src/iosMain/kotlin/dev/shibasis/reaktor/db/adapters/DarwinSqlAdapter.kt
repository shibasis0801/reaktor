package dev.shibasis.reaktor.db.adapters

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import co.touchlab.sqliter.DatabaseConfiguration
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUserDomainMask

private const val DATABASE_NAME = "reaktor.db"

@OptIn(ExperimentalForeignApi::class)
class DarwinSqlAdapter: SqlAdapter<Unit>(Unit) {
    override fun createDriver(): SqlDriver {
        // Accepted intent cannot be erased because an open failed (including transient lock errors).
        return openDriver()
    }

    private fun openDriver(): SqlDriver {
        val driver = NativeSqliteDriver(DatabaseConfiguration(DATABASE_NAME, 1, {}), 1)
        try {
            // Connections open lazily, so read the schema page now. Left to itself, a corrupt
            // file would surface at some later query, far from the only place that can still
            // choose to start over.
            driver.executeQuery(
                identifier = null,
                sql = "SELECT count(*) FROM sqlite_master",
                mapper = { cursor -> QueryResult.Value(cursor.next().value) },
                parameters = 0,
            ).value
        } catch (throwable: Throwable) {
            runCatching { driver.close() }
            throw throwable
        }
        excludeFromBackup()
        return driver
    }

    private fun excludeFromBackup() {
        val supportDir = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
            .firstOrNull() as? String ?: return
        val manager = NSFileManager.defaultManager
        val dbDir = "$supportDir/databases"
        listOf(
            dbDir,
            "$dbDir/$DATABASE_NAME",
            "$dbDir/$DATABASE_NAME-wal",
            "$dbDir/$DATABASE_NAME-shm",
        ).forEach { path ->
            if (manager.fileExistsAtPath(path)) {
                runCatching {
                    NSURL.fileURLWithPath(path).setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)
                }
            }
        }
    }
}
