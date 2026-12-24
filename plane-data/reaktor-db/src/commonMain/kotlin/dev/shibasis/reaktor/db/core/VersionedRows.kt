package dev.shibasis.reaktor.db.core

import app.cash.sqldelight.SuspendingTransacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import dev.shibasis.reaktor.db.VersionedObject
import dev.shibasis.reaktor.db.WriteBatch
import dev.shibasis.reaktor.io.serialization.ObjectSerializer
import kotlinx.serialization.KSerializer

internal class VersionedRows(
    private val driver: SqlDriver,
    private val table: String,
    private val codec: ObjectSerializer<*>,
    private val clock: TimestampProvider,
) {
    private val insert =
        "INSERT OR IGNORE INTO $table (key, value, store_name, created_at, updated_at, version) " +
            "VALUES (?, ?, ?, ?, ?, ${firstVersionSql(table)})"
    private val update =
        "UPDATE $table SET value = ?, updated_at = ?, version = ? WHERE store_name = ? AND key = ? AND version = ?"

    suspend fun <T : Any> load(
        store: String,
        key: String,
        serializer: KSerializer<T>,
        hasVersion: Boolean,
    ): VersionedObject<T>? {
        val version = if (hasVersion) "version" else "0"
        val sql = "SELECT key, value, store_name, created_at, updated_at, $version FROM $table " +
            "WHERE store_name = ? AND key = ?"
        return driver.executeQuery(null, sql, { cursor ->
            val stored = if (cursor.next().value) {
                VersionedObject(codec.decodeRow(cursor, serializer), cursor.long(5))
            } else {
                null
            }
            QueryResult.Value(stored)
        }, 2) {
            bindString(0, store)
            bindString(1, key)
        }.await()
    }

    suspend fun <T : Any> replace(
        store: String,
        key: String,
        expectedVersion: Long?,
        value: T,
        serializer: KSerializer<T>,
    ): Boolean = write(store, key, expectedVersion, checkNotNull(codec.serialize(serializer, value)))

    suspend fun commit(batch: WriteBatch, transacter: SuspendingTransacter): Boolean =
        transacter.transactionWithResult {
            for (item in batch.writes) {
                if (!write(item.storeName, item.key, item.expectedVersion, item.payload)) rollback(false)
            }
            true
        }

    suspend fun <T : Any> compareAndSet(
        store: String,
        key: String,
        expected: T?,
        value: T,
        serializer: KSerializer<T>,
    ): Boolean {
        val version = if (expected == null) {
            null
        } else {
            matchingVersion(store, key, codec.serialize(serializer, expected)) ?: return false
        }
        return replace(store, key, version, value, serializer)
    }

    private suspend fun matchingVersion(store: String, key: String, expected: Any?): Long? =
        driver.executeQuery(null, "SELECT version, value FROM $table WHERE store_name = ? AND key = ?", { cursor ->
            val found = cursor.next().value && when (expected) {
                is String -> expected == cursor.getString(1)
                is ByteArray -> expected.contentEquals(cursor.getBytes(1))
                else -> false
            }
            QueryResult.Value(if (found) cursor.long(0) else null)
        }, 2) {
            bindString(0, store)
            bindString(1, key)
        }.await()

    private suspend fun write(store: String, key: String, expected: Long?, encoded: Any): Boolean {
        val now = clock.getTimestamp()
        val written = if (expected == null) {
            driver.execute(null, insert, 5) {
                bindString(0, key)
                bindPayload(1, encoded)
                bindString(2, store)
                bindLong(3, now)
                bindLong(4, now)
            }
        } else {
            val allocated = versionAfter(expected)
            driver.execute(null, update, 6) {
                bindPayload(0, encoded)
                bindLong(1, now)
                bindLong(2, allocated)
                bindString(3, store)
                bindString(4, key)
                bindLong(5, expected)
            }
        }
        return written.await() > 0
    }
}

private fun SqlPreparedStatement.bindPayload(index: Int, encoded: Any) {
    when (encoded) {
        is String -> bindString(index, encoded)
        is ByteArray -> bindBytes(index, encoded)
        else -> error("Unsupported encoded object")
    }
}
