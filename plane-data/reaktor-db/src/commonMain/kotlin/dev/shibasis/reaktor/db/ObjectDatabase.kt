package dev.shibasis.reaktor.db

import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.core.structs.ConcurrentHashMap
import dev.shibasis.reaktor.db.core.ObjectStore
import dev.shibasis.reaktor.db.core.ObjectStoreConfig
import dev.shibasis.reaktor.io.serialization.ObjectSerializer
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlin.reflect.KClass

data class StoredObject<T : Any>(
    val key: String,
    val value: T,
    val storeName: String,
    val createdAt: Long,
    val updatedAt: Long,
    val sizeBytes: Long = 0
)

/**
 * A stored object with its payload left encoded, so a whole store can be copied without knowing
 * the types it holds — the shape backup and migration need, since one store usually mixes types
 * that no single [KSerializer] covers.
 */
@Serializable
data class RawObject(
    val key: String,
    val storeName: String,
    val payload: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/** A committed storage change. Sequence is monotonic within this database authority. */
@Serializable
data class ObjectChange(
    val sequence: Long,
    val storeName: String,
    val key: String,
    val payload: String?,
    val atMillis: Long,
)

data class ObjectAddress(
    val storeName: String,
    val key: String,
)

data class ObjectStateKey(
    val key: String,
    val type: KClass<*>,
)

enum class Origin {
    Local,
    External,
    Sync,
    Migration,
}

sealed class DatabaseEvent {
    data class Put<T : Any>(
        val storeName: String,
        val key: String,
        val stored: StoredObject<T>,
        val origin: Origin = Origin.Local,
    ) : DatabaseEvent()

    data class Invalidated(
        val storeName: String,
        val key: String,
        val origin: Origin = Origin.External,
    ) : DatabaseEvent()

    data class Get(val storeName: String, val key: String) : DatabaseEvent()
    data class Delete(
        val storeName: String,
        val key: String,
        val origin: Origin = Origin.Local,
    ) : DatabaseEvent()

    data class Clear(
        val storeName: String,
        val origin: Origin = Origin.Local,
    ) : DatabaseEvent()

    data class GetAll(val storeName: String) : DatabaseEvent()
    data object ClearAll : DatabaseEvent()
}

/**
 * A payload is stored under [storeName]/[key], but the serializer the current build uses cannot
 * read it — a required field appeared, an enum lost a name, a write landed half-finished.
 *
 * Distinct from a missing object on purpose. "Nothing is stored here" invites a caller to start
 * from a default and write it back; doing that over a payload that is merely unreadable destroys
 * data the user still has, and does it silently. Anything catching this must leave the bytes
 * alone — see `ObjectState.load`, which sets them aside instead.
 */
class UnreadableObjectException(
    val storeName: String,
    val key: String,
    override val cause: Throwable,
) : IllegalStateException("Cannot read stored object $storeName/$key: ${cause.message}")

abstract class ObjectDatabase(
    val objectSerializer: ObjectSerializer<*>
) {
    private val telemetry = WatchRing<DatabaseEvent>(budgetBytes = WATCH_BYTES, weight = ::eventBytes)
    private val watchRing = WatchRing<DatabaseEvent>(budgetBytes = WATCH_BYTES, weight = ::eventBytes)

    /** Reads and mutations from subscription time. Overflow and shutdown are explicit [WatchInterrupted] failures. */
    val events: Flow<DatabaseEvent> = flow {
        telemetry.watch().collect { page ->
            when (page) {
                is WatchPage.Events -> page.records.forEach { emit(it.value) }
                is WatchPage.Compacted -> throw WatchInterrupted(page)
                is WatchPage.Unavailable -> throw WatchInterrupted(page)
            }
        }
    }

    val watchRevision: Long get() = watchRing.sequence
    val watchCursor: WatchCursor get() = watchRing.cursor

    /**
     * Numeric offsets are instance-local. A legacy collector restarting at a closed head must stop
     * instead of repeatedly refreshing a snapshot. Use [watchCursor] for an explicit terminal page.
     */
    fun watch(after: Long): Flow<WatchPage<DatabaseEvent>> = flow {
        if (watchRing.isClosed && after == watchRevision) {
            throw WatchInterrupted(WatchPage.Unavailable(watchCursor, WatchPage.Reason.Closed))
        }
        emitAll(watchRing.watch(after))
    }

    fun watch(after: WatchCursor = watchCursor, limit: Int = 256) = watchRing.watch(after, limit)

    /** A concurrent write that already committed must still return its storage result. */
    fun closeWatches() {
        watchRing.close()
        telemetry.close()
    }

    open suspend fun <T : Any> getVersioned(
        storeName: String,
        key: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
    ): VersionedObject<T>? = throw UnsupportedOperationException("This database has no versioned objects")

    open suspend fun <T : Any> replace(
        storeName: String,
        key: String,
        expectedVersion: Long?,
        value: T,
        serializer: KSerializer<T>,
    ): Boolean = throw UnsupportedOperationException("This database has no versioned writes")

    open suspend fun commit(batch: WriteBatch): Boolean =
        throw UnsupportedOperationException("This database has no atomic write batches")

    internal val migration = MutableStateFlow<(suspend (DatabaseEvent) -> Unit)?>(null)

    internal suspend fun compareRead(storeName: String, key: String) {
        migration.value?.invoke(DatabaseEvent.Get(storeName, key))
    }

    private val stores = ConcurrentHashMap<String, ObjectStore>()

    fun store(
        storeName: String,
        configure: ObjectStoreConfig.() -> Unit = {},
    ): ObjectStore = stores.getOrPut(storeName) {
        ObjectStore(
            database = this,
            storeName = storeName,
            config = ObjectStoreConfig().apply(configure),
        )
    }

    suspend fun <T : Any> put(
        storeName: String,
        key: String,
        value: T,
        serializer: KSerializer<T>,
        origin: Origin = Origin.Local,
    ): StoredObject<T> {
        val stored = putRaw(storeName, key, value, serializer)
        publish(DatabaseEvent.Put(storeName, key, stored, origin))
        return stored
    }

    suspend fun <T : Any> get(
        storeName: String,
        key: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
    ): StoredObject<T>? {
        val stored = getRaw(storeName, key, type, serializer)
        publish(DatabaseEvent.Get(storeName, key))
        return stored
    }

    suspend fun <T : Any> compareAndSet(
        storeName: String,
        key: String,
        expected: T?,
        value: T,
        serializer: KSerializer<T>,
    ): Boolean = withContext(NonCancellable) {
        val changed = compareAndSetRaw(storeName, key, expected, value, serializer)
        if (changed) invalidate(storeName, key, Origin.Local)
        changed
    }

    protected open suspend fun <T : Any> compareAndSetRaw(
        storeName: String,
        key: String,
        expected: T?,
        value: T,
        serializer: KSerializer<T>,
    ): Boolean = throw UnsupportedOperationException("This database does not support conditional writes")

    suspend fun <T : Any> getAll(
        storeName: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
    ): List<StoredObject<T>> {
        val values = getAllRaw(storeName, type, serializer)
        publish(DatabaseEvent.GetAll(storeName))
        return values
    }

    /**
     * The objects of [storeName] whose keys sort at or after [from] and before [until], in key
     * order (or reverse key order when [descending]), at most [limit] of them.
     *
     * This is how a store of years of rows is read a page or a period at a time: give its keys a
     * prefix that sorts the way it should be read, such as a zero-padded timestamp, and a month is
     * one range and "the next fifty older" is another. Keys compare as their UTF-8 bytes, which is
     * the same as text order for ASCII keys.
     *
     * Every database answers it; one that cannot read a range natively reads the whole store and
     * filters, and the SQLite one reads only the range, through its primary key.
     */
    suspend fun <T : Any> getRange(
        storeName: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
        from: String? = null,
        until: String? = null,
        limit: Int = Int.MAX_VALUE,
        descending: Boolean = false,
    ): List<StoredObject<T>> {
        require(limit >= 0) { "limit must not be negative" }
        val values = getRangeRaw(storeName, type, serializer, KeyRange(from, until, limit, descending))
        publish(DatabaseEvent.GetAll(storeName))
        return values
    }

    /**
     * Like [getRange], keeping only objects whose stored text contains [needle], ignoring case.
     *
     * A filter before decoding, not a search engine: the stored form is matched, so a needle can
     * hit a field name or another field's value, and the caller checks the decoded object. What it
     * buys is not decoding the rest: on SQLite the text is matched by `LIKE` inside the query, so a
     * scan of years of rows decodes only the few that might match. SQLite folds case for ASCII only;
     * other letters match as written. Full-text search with ranking is a different tool.
     */
    suspend fun <T : Any> getContaining(
        storeName: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
        needle: String,
        limit: Int = Int.MAX_VALUE,
        descending: Boolean = false,
    ): List<StoredObject<T>> {
        require(limit >= 0) { "limit must not be negative" }
        if (needle.isEmpty()) return getRange(storeName, type, serializer, limit = limit, descending = descending)
        val values = getContainingRaw(storeName, type, serializer, needle, KeyRange(null, null, limit, descending))
        publish(DatabaseEvent.GetAll(storeName))
        return values
    }

    protected open suspend fun <T : Any> getContainingRaw(
        storeName: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
        needle: String,
        range: KeyRange,
    ): List<StoredObject<T>> {
        val all = getRangeRaw(storeName, type, serializer, range.copy(limit = Int.MAX_VALUE))
        return all.filter { stored ->
            val text = when (val encoded = (objectSerializer as dev.shibasis.reaktor.io.serialization.ObjectSerializer<Any?>).serialize(serializer, stored.value)) {
                is String -> encoded
                is ByteArray -> encoded.decodeToString()
                else -> encoded.toString()
            }
            text.contains(needle, ignoreCase = true)
        }.take(range.limit)
    }

    /** A key range as [getRange] takes it. */
    protected data class KeyRange(val from: String?, val until: String?, val limit: Int, val descending: Boolean) {
        fun contains(key: String) =
            (from == null || utf8Compare(key, from) >= 0) && (until == null || utf8Compare(key, until) < 0)
    }

    protected open suspend fun <T : Any> getRangeRaw(
        storeName: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
        range: KeyRange,
    ): List<StoredObject<T>> {
        val inRange = getAllRaw(storeName, type, serializer).filter { range.contains(it.key) }
        val ordered = inRange.sortedWith { a, b -> utf8Compare(a.key, b.key) }
        return (if (range.descending) ordered.asReversed() else ordered).take(range.limit)
    }

    suspend fun delete(
        storeName: String,
        key: String,
        origin: Origin = Origin.Local,
    ) {
        deleteRaw(storeName, key)
        publish(DatabaseEvent.Delete(storeName, key, origin))
    }

    /**
     * Deletes [keys] from [storeName] as one change: in a single transaction where the backend has
     * them, so undoing an import of thousands of rows takes a moment, not one commit per row.
     */
    suspend fun deleteAll(
        storeName: String,
        keys: Collection<String>,
        origin: Origin = Origin.Local,
    ) {
        if (keys.isEmpty()) return
        deleteManyRaw(storeName, keys)
        keys.forEach { publish(DatabaseEvent.Delete(storeName, it, origin)) }
    }

    /** One by one unless the backend can do better. */
    protected open suspend fun deleteManyRaw(storeName: String, keys: Collection<String>) {
        keys.forEach { deleteRaw(storeName, it) }
    }

    /**
     * Sweeps stored objects in [storeName] whose `updatedAt < cutoffMillis`, up to [limit] rows,
     * without decoding payloads. Returns the number of deleted rows.
     */
    suspend fun deleteUpdatedBefore(
        storeName: String,
        cutoffMillis: Long,
        limit: Int = Int.MAX_VALUE,
        origin: Origin = Origin.Local,
    ): Int {
        require(limit >= 0) { "limit must not be negative" }
        if (limit == 0) return 0
        val deleted = deleteUpdatedBeforeRaw(storeName, cutoffMillis, limit)
        deleted.forEach { publish(DatabaseEvent.Delete(storeName, it, origin)) }
        return deleted.size
    }

    protected open suspend fun deleteUpdatedBeforeRaw(
        storeName: String,
        cutoffMillis: Long,
        limit: Int,
    ): List<String> = throw UnsupportedOperationException(
        "${this::class.simpleName} does not support retention sweeps.",
    )

    suspend fun clear(
        storeName: String,
        origin: Origin = Origin.Local,
    ) {
        clearRaw(storeName)
        publish(DatabaseEvent.Clear(storeName, origin))
    }

    suspend fun clear(origin: Origin = Origin.Local) {
        clearRaw()
        publish(DatabaseEvent.ClearAll)
    }

    suspend fun invalidate(
        storeName: String,
        key: String,
        origin: Origin = Origin.External,
    ) {
        publish(DatabaseEvent.Invalidated(storeName, key, origin))
    }

    /**
     * Every stored object with its payload untouched — what a backup, an export, or a migration
     * needs. Pass [storeName] to limit it to a single store.
     *
     * Only meaningful for text-backed databases: a binary payload has no lossless string form,
     * so those implementations reject it rather than corrupt the data.
     */
    open suspend fun exportRaw(storeName: String? = null): List<RawObject> =
        throw UnsupportedOperationException(
            "${this::class.simpleName} does not support raw export.",
        )

    /** A lossless point read for a watched-store migration. Does not recursively publish a read event. */
    open suspend fun exportOne(storeName: String, key: String): RawObject? =
        exportRaw(storeName).singleOrNull { it.key == key }

    /** Retained changes, in commit order. Unsupported backends must reject, never return a live Flow. */
    open suspend fun readChanges(storeName: String, afterSequence: Long, limit: Int): List<ObjectChange> =
        throw UnsupportedOperationException("This database does not expose a retained change journal")

    open suspend fun pruneChanges(storeName: String, throughSequence: Long, olderThanMillis: Long): Unit =
        throw UnsupportedOperationException("This database does not expose a retained change journal")

    /**
     * Lists keys stored under [storeName] without reading or decoding payloads, or null if this
     * backend does not provide an index-only key scan.
     */
    open suspend fun keysOrNull(storeName: String): List<String>? = null

    /**
     * Lists keys stored under [storeName] whose `updatedAt > afterMillis` without decoding
     * payloads, or null if this backend does not provide a timestamp-filtered key scan.
     */
    open suspend fun keysUpdatedAfterOrNull(storeName: String, afterMillis: Long): List<String>? = null

    /**
     * Writes [items] back verbatim, replacing whatever sits at those keys.
     *
     * Open [ObjectState]s are invalidated afterwards so they reload instead of serving what they
     * cached before the import — without this a restore looks like a no-op until the app restarts.
     */
    suspend fun importRaw(
        items: List<RawObject>,
        origin: Origin = Origin.Migration,
    ) {
        if (items.isEmpty()) return
        importRawInternal(items)
        items.forEach { invalidate(it.storeName, it.key, origin) }
    }

    protected open suspend fun importRawInternal(items: List<RawObject>): Unit =
        throw UnsupportedOperationException(
            "${this::class.simpleName} does not support raw import.",
        )

    private suspend fun publish(event: DatabaseEvent) {
        if (event !is DatabaseEvent.Get && event !is DatabaseEvent.GetAll) watchRing.tryAppend(event)
        when (event) {
            is DatabaseEvent.Put<*> ->
                stores[event.storeName]?.onDatabaseEvent(event)

            is DatabaseEvent.Invalidated ->
                stores[event.storeName]?.onDatabaseEvent(event)

            is DatabaseEvent.Delete ->
                stores[event.storeName]?.onDatabaseEvent(event)

            is DatabaseEvent.Clear ->
                stores[event.storeName]?.onDatabaseEvent(event)

            DatabaseEvent.ClearAll ->
                stores.values().forEach { it.onDatabaseEvent(event) }

            is DatabaseEvent.Get,
            is DatabaseEvent.GetAll -> {
                // Read events are telemetry only.
            }
        }

        telemetry.tryAppend(event)
        migration.value?.invoke(event)
    }

    /**
     * Moves the payload at [key] out of the way under a generated key, and reports where it went.
     *
     * For a document this build cannot read. Deleting it would destroy data the user may still
     * recover from a backup or a later build; leaving it in place means every read fails the same
     * way forever and the app never starts working again. Setting it aside does neither: the key
     * reads as absent so the caller can start fresh, and the original bytes stay in the store,
     * where an export still carries them.
     *
     * Returns null when the database cannot move rows, which leaves the payload untouched.
     */
    internal suspend fun quarantine(storeName: String, key: String): String? {
        // A key set aside once can be set aside again, and the earlier copy is somebody's data
        // too — so look for a free name rather than writing over it. Bounded, because a key that
        // has gone unreadable this many times is not going to be fixed by a longer search.
        val quarantineKey = (0 until QUARANTINE_ATTEMPTS)
            .map { attempt -> "$key$QUARANTINE_SUFFIX" + if (attempt == 0) "" else ".$attempt" }
            .firstOrNull { candidate -> renameRaw(storeName, key, candidate) }
            ?: return null
        // Deliberately no invalidate: this runs inside the caller's per-key lock, and an
        // invalidation would send every open state for the key straight back through it.
        // The one caller drops its cached copy itself, which is the same outcome without
        // the deadlock.
        migration.value?.let { notify ->
            notify(DatabaseEvent.Invalidated(storeName, key))
            notify(DatabaseEvent.Invalidated(storeName, quarantineKey))
        }
        return quarantineKey
    }

    /**
     * Renames a stored payload without decoding it, reporting whether a row actually moved.
     *
     * Defaults to doing nothing, so a database that cannot express this keeps working — it simply
     * has no way to set an unreadable document aside.
     */
    protected open suspend fun renameRaw(storeName: String, key: String, newKey: String): Boolean =
        false

    protected abstract suspend fun <T : Any> putRaw(
        storeName: String,
        key: String,
        value: T,
        serializer: KSerializer<T>,
    ): StoredObject<T>

    protected abstract suspend fun <T : Any> getRaw(
        storeName: String,
        key: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
    ): StoredObject<T>?

    protected abstract suspend fun <T : Any> getAllRaw(
        storeName: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
    ): List<StoredObject<T>>

    protected abstract suspend fun deleteRaw(storeName: String, key: String)

    protected abstract suspend fun clearRaw(storeName: String)

    protected abstract suspend fun clearRaw()
}

/**
 * Compares two keys as SQLite's default collation does, by their UTF-8 bytes. That differs from
 * [String.compareTo] (UTF-16 units) only for characters past U+FFFF against U+E000–U+FFFF.
 */
internal fun utf8Compare(a: String, b: String): Int {
    val x = a.encodeToByteArray()
    val y = b.encodeToByteArray()
    for (i in 0 until minOf(x.size, y.size)) {
        val difference = (x[i].toInt() and 0xFF) - (y[i].toInt() and 0xFF)
        if (difference != 0) return difference
    }
    return x.size - y.size
}

/** Marks a key holding bytes this build could not read. Kept stable so a later build can find them. */
private const val QUARANTINE_SUFFIX = "#unreadable"

/** How many times one key may be set aside before the payload is left where it is. */
private const val QUARANTINE_ATTEMPTS = 10

var Feature.Database by CreateSlot<ObjectDatabase>()

private const val WATCH_BYTES = 16L * 1024 * 1024

private fun eventBytes(event: DatabaseEvent): Long {
    fun address(store: String, key: String = "") = 64L + 2L * store.length + 2L * key.length
    return when (event) {
        is DatabaseEvent.Put<*> -> {
            val overhead = address(event.storeName, event.key)
            overhead + event.stored.sizeBytes.coerceIn(0, Long.MAX_VALUE - overhead)
        }
        is DatabaseEvent.Invalidated -> address(event.storeName, event.key)
        is DatabaseEvent.Get -> address(event.storeName, event.key)
        is DatabaseEvent.Delete -> address(event.storeName, event.key)
        is DatabaseEvent.Clear -> address(event.storeName)
        is DatabaseEvent.GetAll -> address(event.storeName)
        DatabaseEvent.ClearAll -> 64L
    }
}
