package dev.shibasis.reaktor.db.core

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import dev.shibasis.reaktor.db.ObjectChange

internal class RetainedChanges(
    private val driver: SqlDriver,
    table: String,
    private val prefix: String,
) {
    private val schema = ObjectJournalSchema(table, prefix)
    private val select =
        "SELECT sequence, store_name, key, payload, at_millis FROM ${table}_changes " +
            "WHERE store_name = ? AND sequence > ? ORDER BY sequence LIMIT ?"

    suspend fun install() {
        driver.execute(null, schema.createConfiguration, 0).await()
        driver.execute(null, schema.setConfiguration, 1) {
            bindString(0, prefix)
        }.await()
        val installed = driver.executeQuery(null, schema.getConfiguration, { cursor ->
            QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null)
        }, 0).await()
        check(installed == prefix) { "Journal prefix changes require an explicit storage migration" }
        schema.statements.forEach { driver.execute(null, it, 0).await() }
    }

    suspend fun read(store: String, after: Long, limit: Int): List<ObjectChange> {
        requireTracked(store)
        require(after >= 0 && limit in 1..256)
        return driver.executeQuery(null, select, { cursor ->
            val changes = mutableListOf<ObjectChange>()
            while (cursor.next().value) {
                changes += ObjectChange(
                    cursor.long(0), cursor.string(1), cursor.string(2), cursor.getString(3), cursor.long(4),
                )
            }
            QueryResult.Value(changes)
        }, 3) {
            bindString(0, store)
            bindLong(1, after)
            bindLong(2, limit.toLong())
        }.await()
    }

    suspend fun prune(store: String, through: Long, olderThan: Long) {
        requireTracked(store)
        require(through >= 0)
        driver.execute(null, schema.prune, 5) {
            bindString(0, store)
            bindLong(1, through)
            bindString(2, store)
            bindLong(3, olderThan)
            bindLong(4, through + 1)
        }.await()
    }

    private fun requireTracked(store: String) {
        require(store.startsWith(prefix)) { "Store was not opted into retained changes" }
    }
}
