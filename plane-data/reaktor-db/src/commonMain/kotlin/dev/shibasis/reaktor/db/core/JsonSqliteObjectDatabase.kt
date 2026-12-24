package dev.shibasis.reaktor.db.core

import app.cash.sqldelight.SuspendingTransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import dev.shibasis.reaktor.core.framework.Async
import dev.shibasis.reaktor.core.utils.logger
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.core.utils.warn
import dev.shibasis.reaktor.db.ObjectChange
import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.db.Origin
import dev.shibasis.reaktor.db.RawObject
import dev.shibasis.reaktor.db.StoredObject
import dev.shibasis.reaktor.db.UnreadableObjectException
import dev.shibasis.reaktor.db.VersionedObject
import dev.shibasis.reaktor.db.WriteBatch
import dev.shibasis.reaktor.io.serialization.BinarySerializer
import dev.shibasis.reaktor.io.serialization.ObjectSerializer
import dev.shibasis.reaktor.io.serialization.TextSerializer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlin.reflect.KClass

/** The table a [SqliteObjectDatabase] called [name] keeps its rows in. */
internal fun objectTableName(name: String): String =
    "object_db_${name.replace(Regex("[^A-Za-z0-9_]"), "_")}"

class SqliteObjectDatabase(
    driverFactory: () -> SqlDriver,
    name: String,
    objectSerializer: ObjectSerializer<*> = TextSerializer(),
    private val timestampProvider: TimestampProvider = DefaultTimestampProvider(),
    /** Opt in before the first write. Existing rows are not retroactively journaled. */
    private val journalStorePrefix: String? = null,
    private val dispatcher: CoroutineDispatcher? = Dispatchers.Async,
) : ObjectDatabase(objectSerializer), AutoCloseable {
    constructor(
        driver: SqlDriver,
        name: String,
        objectSerializer: ObjectSerializer<*> = TextSerializer(),
        timestampProvider: TimestampProvider = DefaultTimestampProvider(),
        journalStorePrefix: String? = null,
        dispatcher: CoroutineDispatcher? = null,
    ) : this({ driver }, name, objectSerializer, timestampProvider, journalStorePrefix, dispatcher) {
        // A supplied driver is already open and belongs to this handle even if it is never queried.
        check(driverHandle.value === driver)
    }

    private val driverHandle = lazy(driverFactory)
    private val driver by driverHandle
    private val tableName = objectTableName(name)
    private val sqlUpsert =
        "INSERT INTO $tableName (key, value, store_name, created_at, updated_at, version) " +
            "VALUES (?, ?, ?, ?, ?, ${firstVersionSql(tableName)}) " +
            "ON CONFLICT(store_name, key) DO UPDATE SET value = excluded.value, " +
            "updated_at = excluded.updated_at, version = version + 1"
    private val sqlUpsertReturning = "$sqlUpsert RETURNING created_at"
    private val sqlSelectOne =
        "SELECT key, value, store_name, created_at, updated_at FROM $tableName WHERE key = ? AND store_name = ?"
    private val sqlSelectCreatedAt =
        "SELECT created_at FROM $tableName WHERE key = ? AND store_name = ?"
    private val sqlSelectStore =
        "SELECT key, value, store_name, created_at, updated_at FROM $tableName WHERE store_name = ?"
    private val sqlSelectKeys =
        "SELECT key FROM $tableName WHERE store_name = ?"
    private val sqlSelectKeysUpdatedAfter =
        "SELECT key FROM $tableName WHERE store_name = ? AND updated_at > ?"
    private val sqlSelectKeysUpdatedBefore =
        "SELECT key FROM $tableName WHERE store_name = ? AND updated_at < ? ORDER BY updated_at ASC LIMIT ?"
    private val sqlSelectAll =
        "SELECT key, value, store_name, created_at, updated_at FROM $tableName"
    private val sqlRename =
        "UPDATE OR IGNORE $tableName SET key = ?, version = max(version + 1, ${firstVersionSql(tableName)}) " +
            "WHERE key = ? AND store_name = ?"
    private val sqlDeleteOne =
        "DELETE FROM $tableName WHERE key = ? AND store_name = ?"
    private val sqlDeleteStore =
        "DELETE FROM $tableName WHERE store_name = ?"
    private val sqlDeleteAll =
        "DELETE FROM $tableName"
    private val schema by lazy { ObjectTable(driver, tableName, objectSerializer.choose("TEXT", "BLOB")) }
    private val journal by lazy { journalStorePrefix?.let { RetainedChanges(driver, tableName, it) } }
    private val log = "SqliteObjectDatabase".logger()
    private val initializationMutex = Mutex()
    private var initialized = false
    private var readOnly = false
    private var versionColumn = true
    private var supportsReturning = false
    private val versions by lazy { VersionedRows(driver, tableName, objectSerializer, timestampProvider) }

    /** Releases the SQLite connections. Finish writes and close all handles before copying the file. */
    override fun close() {
        closeWatches()
        if (driverHandle.isInitialized()) driver.close()
    }

    suspend fun ready() = onDatabase {}

    private suspend fun initialize() = initializationMutex.withLock {
        if (initialized) return@withLock
        if (readOnly) {
            versionColumn = schema.hasVersion().await()
        } else {
            schema.open()
            supportsReturning = runCatchingCancellable {
                supportsReturningClause(querySqliteVersion().await())
            }.getOrDefault(false)
            journal?.let {
                requireText("journal")
                it.install()
            }
        }
        initialized = true
    }

    internal fun prepareSynchronousDriver() {
        check(journalStorePrefix == null)
        schema.openSynchronous()
        supportsReturning = runCatching {
            supportsReturningClause(querySqliteVersion().value)
        }.getOrDefault(false)
        initialized = true
    }

    private fun querySqliteVersion(): QueryResult<String?> =
        driver.executeQuery(null, "SELECT sqlite_version()", { cursor ->
            QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null)
        }, 0)

    private suspend inline fun <T> onDatabase(crossinline block: suspend () -> T): T =
        if (dispatcher == null) {
            initialize()
            block()
        } else {
            withContext(dispatcher) {
                initialize()
                block()
            }
        }

    override suspend fun readChanges(storeName: String, afterSequence: Long, limit: Int): List<ObjectChange> = onDatabase {
        requireNotNull(journal) { "Store was not opted into retained changes" }.read(storeName, afterSequence, limit)
    }

    override suspend fun pruneChanges(storeName: String, throughSequence: Long, olderThanMillis: Long): Unit = onDatabase {
        requireWritable()
        requireNotNull(journal) { "Store was not opted into retained changes" }
            .prune(storeName, throughSequence, olderThanMillis)
    }

    override suspend fun <T : Any> putRaw(
        storeName: String,
        key: String,
        value: T,
        serializer: KSerializer<T>,
    ): StoredObject<T> = onDatabase {
        requireWritable()
        val serialized = objectSerializer.serialize(serializer, value)
        val now = timestampProvider.getTimestamp()
        val sizeBytes = when (serialized) {
            is String -> serialized.length.toLong() * 2
            is ByteArray -> serialized.size.toLong()
            else -> 0L
        }

        val createdAt = if (supportsReturning) {
            driver.executeQuery(
                null,
                sqlUpsertReturning,
                { cursor ->
                    var created: Long? = null
                    while (cursor.next().value) {
                        if (created == null) created = cursor.long(0)
                    }
                    QueryResult.Value(created)
                },
                5,
            ) {
                bindString(0, key)
                when (serialized) {
                    is String -> bindString(1, serialized)
                    is ByteArray -> bindBytes(1, serialized)
                }
                bindString(2, storeName)
                bindLong(3, now)
                bindLong(4, now)
            }.await() ?: now
        } else {
            transacter.transactionWithResult {
                driver.execute(null, sqlUpsert, 5) {
                    bindString(0, key)
                    when (serialized) {
                        is String -> bindString(1, serialized)
                        is ByteArray -> bindBytes(1, serialized)
                    }
                    bindString(2, storeName)
                    bindLong(3, now)
                    bindLong(4, now)
                }.await()

                driver.executeQuery(
                    null,
                    sqlSelectCreatedAt,
                    { cursor -> QueryResult.Value(if (cursor.next().value) cursor.long(0) else null) },
                    2,
                ) {
                    bindString(0, key)
                    bindString(1, storeName)
                }.await() ?: now
            }
        }

        StoredObject(
            key = key,
            value = value,
            storeName = storeName,
            createdAt = createdAt,
            updatedAt = now,
            sizeBytes = sizeBytes,
        )
    }

    override suspend fun <T : Any> getVersioned(
        storeName: String,
        key: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
    ): VersionedObject<T>? = onDatabase {
        versions.load(storeName, key, serializer, versionColumn)
    }.also { compareRead(storeName, key) }

    override suspend fun <T : Any> replace(
        storeName: String,
        key: String,
        expectedVersion: Long?,
        value: T,
        serializer: KSerializer<T>,
    ): Boolean = withContext(NonCancellable) {
        val changed = onDatabase {
            requireWritable()
            versions.replace(storeName, key, expectedVersion, value, serializer)
        }
        if (changed) invalidate(storeName, key, Origin.Local)
        changed
    }

    override suspend fun commit(batch: WriteBatch): Boolean = withContext(NonCancellable) {
        requireText("batch")
        val committed = onDatabase {
            requireWritable()
            versions.commit(batch, transacter)
        }
        if (committed) batch.writes.forEach { invalidate(it.storeName, it.key, Origin.Local) }
        committed
    }

    override suspend fun <T : Any> compareAndSetRaw(
        storeName: String,
        key: String,
        expected: T?,
        value: T,
        serializer: KSerializer<T>,
    ): Boolean = onDatabase {
        requireWritable()
        versions.compareAndSet(storeName, key, expected, value, serializer)
    }

    private fun requireWritable() {
        check(!readOnly) { "This database was opened for read-only access" }
    }

    override suspend fun <T : Any> getRaw(
        storeName: String, key: String,
        type: KClass<T>, serializer: KSerializer<T>
    ): StoredObject<T>? = onDatabase {
        driver.executeQuery(
            null,
            sqlSelectOne,
            { cursor ->
                QueryResult.Value(if (cursor.next().value) objectSerializer.decodeRow(cursor, serializer) else null)
            },
            2
        ) {
            bindString(0, key)
            bindString(1, storeName)
        }.await()
    }

    override suspend fun <T : Any> getAllRaw(
        storeName: String, type: KClass<T>, serializer: KSerializer<T>
    ): List<StoredObject<T>> = onDatabase {
        driver.executeQuery(
            null,
            sqlSelectStore,
            { cursor ->
                val items = mutableListOf<StoredObject<T>>()
                while (cursor.next().value) {
                    try {
                        items.add(objectSerializer.decodeRow(cursor, serializer))
                    } catch (exception: UnreadableObjectException) {
                        // One row is not worth the other rows. The payload stays in the table,
                        // so a backup still carries it and a later write replaces it.
                        log.warn { "Skipping unreadable row in $tableName: ${exception.message}" }
                    }
                }
                QueryResult.Value(items)
            },
            1
        ) {
            bindString(0, storeName)
        }.await()
    }

    override suspend fun keysOrNull(storeName: String): List<String> = onDatabase {
        driver.executeQuery(
            null,
            sqlSelectKeys,
            { cursor ->
                val keys = mutableListOf<String>()
                while (cursor.next().value) {
                    keys.add(cursor.string(0))
                }
                QueryResult.Value(keys)
            },
            1,
        ) {
            bindString(0, storeName)
        }.await()
    }

    override suspend fun keysUpdatedAfterOrNull(storeName: String, afterMillis: Long): List<String> = onDatabase {
        driver.executeQuery(
            null,
            sqlSelectKeysUpdatedAfter,
            { cursor ->
                val keys = mutableListOf<String>()
                while (cursor.next().value) {
                    keys.add(cursor.string(0))
                }
                QueryResult.Value(keys)
            },
            2,
        ) {
            bindString(0, storeName)
            bindLong(1, afterMillis)
        }.await()
    }

    override suspend fun <T : Any> getRangeRaw(
        storeName: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
        range: KeyRange,
    ): List<StoredObject<T>> = onDatabase {
        if (range.limit == 0) return@onDatabase emptyList()
        // (store_name, key) is the primary key, so this walks the index for the range only.
        val limited = range.limit != Int.MAX_VALUE
        val sql = buildString {
            append("SELECT * FROM $tableName WHERE store_name = ?")
            if (range.from != null) append(" AND key >= ?")
            if (range.until != null) append(" AND key < ?")
            append(if (range.descending) " ORDER BY key DESC" else " ORDER BY key ASC")
            if (limited) append(" LIMIT ?")
        }
        val parameters = 1 + listOfNotNull(range.from, range.until).size + if (limited) 1 else 0
        driver.executeQuery(
            null,
            sql,
            { cursor ->
                val items = mutableListOf<StoredObject<T>>()
                while (cursor.next().value) {
                    try {
                        items.add(objectSerializer.decodeRow(cursor, serializer))
                    } catch (exception: UnreadableObjectException) {
                        log.warn { "Skipping unreadable row in $tableName: ${exception.message}" }
                    }
                }
                QueryResult.Value(items)
            },
            parameters,
        ) {
            var index = 0
            bindString(index++, storeName)
            range.from?.let { bindString(index++, it) }
            range.until?.let { bindString(index++, it) }
            if (limited) bindLong(index, range.limit.toLong())
        }.await()
    }

    override suspend fun <T : Any> getContainingRaw(
        storeName: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
        needle: String,
        range: KeyRange,
    ): List<StoredObject<T>> = onDatabase {
        if (objectSerializer !is TextSerializer) return@onDatabase super.getContainingRaw(storeName, type, serializer, needle, range)
        if (range.limit == 0) return@onDatabase emptyList()
        val pattern = "%" + needle.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        val limited = range.limit != Int.MAX_VALUE
        val sql = buildString {
            append("SELECT * FROM $tableName WHERE store_name = ? AND value LIKE ? ESCAPE '\\'")
            append(if (range.descending) " ORDER BY key DESC" else " ORDER BY key ASC")
            if (limited) append(" LIMIT ?")
        }
        driver.executeQuery(
            null,
            sql,
            { cursor ->
                val items = mutableListOf<StoredObject<T>>()
                while (cursor.next().value) {
                    try {
                        items.add(objectSerializer.decodeRow(cursor, serializer))
                    } catch (exception: UnreadableObjectException) {
                        log.warn { "Skipping unreadable row in $tableName: ${exception.message}" }
                    }
                }
                QueryResult.Value(items)
            },
            if (limited) 3 else 2,
        ) {
            bindString(0, storeName)
            bindString(1, pattern)
            if (limited) bindLong(2, range.limit.toLong())
        }.await()
    }

    override suspend fun exportOne(storeName: String, key: String): RawObject? = onDatabase {
        requireText("export")
        driver.executeQuery(null, sqlSelectOne, { cursor ->
            val row = if (cursor.next().value) {
                RawObject(cursor.string(0), cursor.string(2), cursor.string(1), cursor.long(3), cursor.long(4))
            } else null
            QueryResult.Value(row)
        }, 2) {
            bindString(0, key)
            bindString(1, storeName)
        }.await()
    }

    override suspend fun exportRaw(storeName: String?): List<RawObject> = onDatabase {
        requireText("export")
        val filtered = storeName != null
        val sql = if (filtered) sqlSelectStore else sqlSelectAll

        driver.executeQuery(
            null,
            sql,
            { cursor ->
                val items = mutableListOf<RawObject>()
                while (cursor.next().value) {
                    items.add(
                        RawObject(
                            key = cursor.string(0),
                            payload = cursor.string(1),
                            storeName = cursor.string(2),
                            createdAt = cursor.long(3),
                            updatedAt = cursor.long(4),
                        )
                    )
                }
                QueryResult.Value(items)
            },
            if (filtered) 1 else 0
        ) {
            if (storeName != null) bindString(0, storeName)
        }.await()
    }

    override suspend fun importRawInternal(items: List<RawObject>): Unit = onDatabase {
        requireWritable()
        requireText("import")
        // One transaction for the lot. Row by row, each insert is its own commit: a restore of five
        // years of a money app (30k rows) took 4 s on a laptop that way, and a phone syncs slower.
        // All or nothing, too: an import that fails halfway leaves what was there.
        transacter.transaction {
            items.forEach { item ->
                driver.execute(null, sqlUpsert, 5) {
                    bindString(0, item.key)
                    bindString(1, item.payload)
                    bindString(2, item.storeName)
                    bindLong(3, item.createdAt)
                    bindLong(4, item.updatedAt)
                }.await()
            }
        }
    }

    /** Suspending, so the same transaction works on the synchronous drivers and the web worker's. */
    private val transacter by lazy { object : SuspendingTransacterImpl(driver) {} }

    /** Raw payloads travel as strings, which a [BinarySerializer] cannot round-trip losslessly. */
    private fun requireText(action: String) {
        if (objectSerializer !is TextSerializer) {
            throw UnsupportedOperationException(
                "Raw $action needs a text serializer; $tableName is stored with " +
                    "${objectSerializer::class.simpleName}.",
            )
        }
    }

    override suspend fun renameRaw(storeName: String, key: String, newKey: String): Boolean = onDatabase {
        requireWritable()
        // OR IGNORE so a name already taken leaves the original row where it is, rather than
        // failing the rename in a way that loses track of which key still holds the payload.
        val affected = driver.execute(
            null,
            sqlRename,
            3,
        ) {
            bindString(0, newKey)
            bindString(1, key)
            bindString(2, storeName)
        }.await()
        affected > 0
    }

    companion object {
        /** Reads an existing SQLite file without applying schema migrations. The driver must be read-only. */
        fun readOnly(driver: SqlDriver, name: String): SqliteObjectDatabase =
            SqliteObjectDatabase(driver, name).also { it.readOnly = true }

        private fun supportsReturningClause(version: String?): Boolean {
            if (version.isNullOrBlank()) return false
            val parts = version.trim().split('.')
            val major = parts.getOrNull(0)?.toIntOrNull() ?: return false
            val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
            return major > 3 || (major == 3 && minor >= 35)
        }
    }

    override suspend fun deleteRaw(storeName: String, key: String): Unit = onDatabase {
        requireWritable()
        driver.execute(
            null,
            sqlDeleteOne,
            2
        ) {
            bindString(0, key)
            bindString(1, storeName)
        }.await()
    }

    override suspend fun deleteManyRaw(storeName: String, keys: Collection<String>): Unit = onDatabase {
        requireWritable()
        transacter.transaction {
            keys.forEach { key ->
                driver.execute(null, sqlDeleteOne, 2) {
                    bindString(0, key)
                    bindString(1, storeName)
                }.await()
            }
        }
    }

    override suspend fun deleteUpdatedBeforeRaw(
        storeName: String,
        cutoffMillis: Long,
        limit: Int,
    ): List<String> = onDatabase {
        requireWritable()
        transacter.transactionWithResult {
            val expired = driver.executeQuery(
                null,
                sqlSelectKeysUpdatedBefore,
                { cursor ->
                    val keys = mutableListOf<String>()
                    while (cursor.next().value) keys.add(cursor.string(0))
                    QueryResult.Value(keys)
                },
                3,
            ) {
                bindString(0, storeName)
                bindLong(1, cutoffMillis)
                bindLong(2, limit.toLong())
            }.await()
            expired.forEach { key ->
                driver.execute(null, sqlDeleteOne, 2) {
                    bindString(0, key)
                    bindString(1, storeName)
                }.await()
            }
            expired
        }
    }

    override suspend fun clearRaw(storeName: String): Unit = onDatabase {
        requireWritable()
        driver.execute(null, sqlDeleteStore, 1) {
            bindString(0, storeName)
        }.await()
    }

    override suspend fun clearRaw(): Unit = onDatabase {
        requireWritable()
        driver.execute(null, sqlDeleteAll, 0).await()
    }
}
