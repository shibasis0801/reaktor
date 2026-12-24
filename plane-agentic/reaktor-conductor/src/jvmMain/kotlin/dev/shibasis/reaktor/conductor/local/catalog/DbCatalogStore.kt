package dev.shibasis.reaktor.conductor.local.catalog

import dev.shibasis.reaktor.db.DatabaseEvent
import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.db.core.ExpireAfter
import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import dev.shibasis.reaktor.db.core.SqliteObjectDatabase
import dev.shibasis.reaktor.db.core.TimestampProvider
import dev.shibasis.reaktor.db.core.createCachingSqliteDriver
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * `reaktor-db`-backed cache for runtime-probed [CatalogSnapshot] records with TTL retention.
 */
class DbCatalogStore(
    val database: ObjectDatabase,
    ttl: Duration = DEFAULT_TTL,
    now: () -> Long = System::currentTimeMillis,
) : CatalogCacheStore {
    val objects = database.store(STORE_NAME) {
        retention = ExpireAfter(ttl, now)
    }

    val changes: Flow<DatabaseEvent>
        get() = database.events.filter(::isCatalogEvent)

    override suspend fun read(key: String): CatalogSnapshot? =
        objects.read<CatalogSnapshot>(key)?.value

    override suspend fun write(key: String, snapshot: CatalogSnapshot) {
        objects.write(key, snapshot)
    }

    override suspend fun readAll(): List<CatalogSnapshot> =
        objects.getAll<CatalogSnapshot>().map { it.value }

    override suspend fun delete(key: String) {
        objects.delete(key)
    }

    override suspend fun clear() {
        objects.clear()
    }

    private fun isCatalogEvent(event: DatabaseEvent): Boolean = when (event) {
        is DatabaseEvent.Put<*> -> event.storeName == STORE_NAME
        is DatabaseEvent.Invalidated -> event.storeName == STORE_NAME
        is DatabaseEvent.Delete -> event.storeName == STORE_NAME
        is DatabaseEvent.Clear -> event.storeName == STORE_NAME
        DatabaseEvent.ClearAll -> true
        else -> false
    }

    companion object {
        const val STORE_NAME = "conductor.model_catalog"
        val DEFAULT_TTL: Duration = 5.minutes

        fun inMemory(
            ttl: Duration = DEFAULT_TTL,
            now: () -> Long = System::currentTimeMillis,
        ): DbCatalogStore = DbCatalogStore(
            database = MemoryObjectDatabase(timestampProvider = timestampProvider(now)),
            ttl = ttl,
            now = now,
        )

        fun sqlite(
            databaseFile: Path,
            ttl: Duration = DEFAULT_TTL,
            now: () -> Long = System::currentTimeMillis,
        ): SqliteCatalogHandle {
            databaseFile.parent?.let(Files::createDirectories)
            val driver = createCachingSqliteDriver("jdbc:sqlite:${databaseFile.toAbsolutePath()}")
            val db = SqliteObjectDatabase(
                driver = driver,
                name = "model_catalog",
                timestampProvider = timestampProvider(now),
                journalStorePrefix = "conductor.",
            )
            return SqliteCatalogHandle(
                store = DbCatalogStore(db, ttl, now),
                closeDriver = {
                    db.closeWatches()
                    driver.close()
                },
            )
        }

        private fun timestampProvider(now: () -> Long): TimestampProvider = object : TimestampProvider {
            override fun getTimestamp(): Long = now()
        }
    }
}

/** AutoCloseable handle owning a SQLite-backed [DbCatalogStore]. */
class SqliteCatalogHandle internal constructor(
    val store: DbCatalogStore,
    private val closeDriver: () -> Unit,
) : AutoCloseable {
    override fun close() {
        closeDriver()
    }
}
