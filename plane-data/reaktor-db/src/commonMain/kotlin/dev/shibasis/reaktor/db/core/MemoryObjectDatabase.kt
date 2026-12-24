@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package dev.shibasis.reaktor.db.core

import dev.shibasis.reaktor.core.utils.logger
import dev.shibasis.reaktor.core.utils.warn
import dev.shibasis.reaktor.db.ObjectAddress
import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.db.Origin
import dev.shibasis.reaktor.db.RawObject
import dev.shibasis.reaktor.db.StoredObject
import dev.shibasis.reaktor.db.UnreadableObjectException
import dev.shibasis.reaktor.db.VersionedObject
import dev.shibasis.reaktor.db.WriteBatch
import dev.shibasis.reaktor.io.serialization.ObjectSerializer
import dev.shibasis.reaktor.io.serialization.TextSerializer
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlin.concurrent.atomics.AtomicReference
import kotlin.reflect.KClass

/**
 * An [ObjectDatabase] that keeps everything in memory and nothing anywhere else.
 *
 * Two jobs. In a test it is the store a node was written against, without a driver, a file or a
 * temporary directory — and unlike a map of live objects it **serializes on the way in and
 * deserializes on the way out**, so a model that cannot survive a round trip fails here rather than
 * on the first launch of a real build. That is most of the value: a fake that hands back the
 * instance it was given proves that the code stores things, which was never in doubt.
 *
 * In a shell it is the honest answer when there is nowhere to persist to — a preview, a kiosk, a
 * web build with storage refused. Everything above the port works; nothing survives the process,
 * which is a sentence the app can put on screen.
 *
 * Not a cache in front of another database. It answers only from what it holds.
 */
class MemoryObjectDatabase(
    objectSerializer: ObjectSerializer<*> = TextSerializer(),
    private val timestampProvider: TimestampProvider = DefaultTimestampProvider(),
) : ObjectDatabase(objectSerializer) {

    private data class Row(
        val payload: Any,
        val storeName: String,
        val key: String,
        val createdAt: Long,
        val updatedAt: Long,
        val version: Long = 0,
    )

    private val mutation = Mutex()
    private val rows = AtomicReference(persistentHashMapOf<ObjectAddress, Row>())

    /** The highest version a removed row held, guarded by [mutation]; a new row starts above it. */
    private var retired = -1L
    private val log = "MemoryObjectDatabase".logger()

    /** How many rows a store holds, without deserializing any of them. */
    fun size(storeName: String): Int = rows.load().keys.count { it.storeName == storeName }

    override suspend fun keysOrNull(storeName: String): List<String> {
        val keys = mutableListOf<String>()
        rows.load().forEach { (address, _) -> if (address.storeName == storeName) keys.add(address.key) }
        return keys
    }

    override suspend fun keysUpdatedAfterOrNull(storeName: String, afterMillis: Long): List<String> {
        val keys = mutableListOf<String>()
        rows.load().forEach { (address, row) ->
            if (address.storeName == storeName && row.updatedAt > afterMillis) keys.add(address.key)
        }
        return keys
    }

    override suspend fun <T : Any> putRaw(
        storeName: String,
        key: String,
        value: T,
        serializer: KSerializer<T>,
    ): StoredObject<T> = mutation.withLock {
        val address = ObjectAddress(storeName, key)
        val before = rows.load()
        val row = replacement(address, before[address], objectSerializer.serialize(serializer, value) as Any)
        val stored = decode(row, serializer)
        rows.store(before.put(address, row))
        stored
    }

    override suspend fun <T : Any> getVersioned(
        storeName: String,
        key: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
    ): VersionedObject<T>? = rows.load()[ObjectAddress(storeName, key)]?.let {
        VersionedObject(decode(it, serializer), it.version)
    }.also { compareRead(storeName, key) }

    override suspend fun <T : Any> replace(
        storeName: String,
        key: String,
        expectedVersion: Long?,
        value: T,
        serializer: KSerializer<T>,
    ): Boolean = withContext(NonCancellable) {
        val encoded = objectSerializer.serialize(serializer, value) as Any
        val changed = mutation.withLock { replaceRow(ObjectAddress(storeName, key), expectedVersion, encoded) }
        if (changed) invalidate(storeName, key, Origin.Local)
        changed
    }

    override suspend fun commit(batch: WriteBatch): Boolean = withContext(NonCancellable) {
        val committed = mutation.withLock {
            val before = rows.load()
            val next = before.builder()
            for (write in batch.writes) {
                val address = ObjectAddress(write.storeName, write.key)
                val previous = before[address]
                if (previous?.version != write.expectedVersion) return@withLock false
                next[address] = replacement(address, previous, write.payload)
            }
            rows.store(next.build())
            true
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
    ): Boolean = mutation.withLock {
        val address = ObjectAddress(storeName, key)
        val before = rows.load()[address]
        if (before?.let { decode(it, serializer).value } != expected) {
            false
        } else {
            replaceRow(address, before?.version, objectSerializer.serialize(serializer, value) as Any)
        }
    }

    private fun replaceRow(address: ObjectAddress, expected: Long?, payload: Any): Boolean {
        val current = rows.load()
        val before = current[address]
        if (before?.version != expected) return false
        rows.store(current.put(address, replacement(address, before, payload)))
        return true
    }

    private fun replacement(address: ObjectAddress, before: Row?, payload: Any): Row {
        val now = timestampProvider.getTimestamp()
        return Row(payload, address.storeName, address.key, before?.createdAt ?: now, now, nextVersion(before))
    }

    private fun nextVersion(before: Row?): Long = before?.let { versionAfter(it.version) } ?: (retired + 1)

    private fun retire(removed: Iterable<Row>) {
        removed.forEach { retired = maxOf(retired, it.version) }
    }

    override suspend fun <T : Any> getRaw(
        storeName: String,
        key: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
    ): StoredObject<T>? = rows.load()[ObjectAddress(storeName, key)]?.let { decode(it, serializer) }

    override suspend fun <T : Any> getAllRaw(
        storeName: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
    ): List<StoredObject<T>> {
        val matching = mutableListOf<Row>()
        rows.load().forEach { (_, row) -> if (row.storeName == storeName) matching.add(row) }
        matching.sortBy { it.createdAt }
        val result = ArrayList<StoredObject<T>>(matching.size)
        for (row in matching) {
            try {
                result.add(decode(row, serializer))
            } catch (exception: UnreadableObjectException) {
                // One row is not worth the other rows, and it stays where it is: a later write
                // replaces it, and an export still carries it.
                log.warn { "Skipping unreadable row in $storeName: ${exception.message}" }
            }
        }
        return result
    }

    override suspend fun deleteRaw(storeName: String, key: String) {
        mutation.withLock {
            val before = rows.load()
            val address = ObjectAddress(storeName, key)
            retire(listOfNotNull(before[address]))
            rows.store(before.remove(address))
        }
    }

    override suspend fun deleteUpdatedBeforeRaw(
        storeName: String,
        cutoffMillis: Long,
        limit: Int,
    ): List<String> = mutation.withLock {
        val before = rows.load()
        val expired = before.entries
            .filter { (address, row) -> address.storeName == storeName && row.updatedAt < cutoffMillis }
            .sortedBy { it.value.updatedAt }
            .take(limit)
        if (expired.isEmpty()) return@withLock emptyList()
        retire(expired.map { it.value })
        val next = before.builder()
        expired.forEach { next.remove(it.key) }
        rows.store(next.build())
        expired.map { it.key.key }
    }

    override suspend fun clearRaw(storeName: String) {
        mutation.withLock {
            val before = rows.load()
            val next = before.builder()
            val removed = before.filterKeys { it.storeName == storeName }
            retire(removed.values)
            removed.keys.forEach(next::remove)
            rows.store(next.build())
        }
    }

    override suspend fun clearRaw() {
        mutation.withLock {
            retire(rows.load().values)
            rows.store(persistentHashMapOf())
        }
    }

    override suspend fun exportRaw(storeName: String?): List<RawObject> {
        val matching = mutableListOf<Row>()
        rows.load().forEach { (_, row) -> if (storeName == null || row.storeName == storeName) matching.add(row) }
        matching.sortBy { it.createdAt }
        val result = ArrayList<RawObject>(matching.size)
        for (row in matching) {
            result.add(
                RawObject(
                    key = row.key,
                    payload = row.payload as? String
                        ?: error("A binary store cannot be exported as text"),
                    storeName = row.storeName,
                    createdAt = row.createdAt,
                    updatedAt = row.updatedAt,
                )
            )
        }
        return result
    }

    override suspend fun importRawInternal(items: List<RawObject>) = mutation.withLock {
        val next = rows.load().builder()
        items.forEach { item ->
            val address = ObjectAddress(item.storeName, item.key)
            next[address] = Row(
                payload = item.payload,
                storeName = item.storeName,
                key = item.key,
                createdAt = item.createdAt,
                updatedAt = item.updatedAt,
                version = nextVersion(next[address]),
            )
        }
        rows.store(next.build())
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> decode(row: Row, serializer: KSerializer<T>): StoredObject<T> {
        val value = try {
            when (val payload = row.payload) {
                is String -> (objectSerializer as ObjectSerializer<String>).deserialize(serializer, payload)
                is ByteArray -> (objectSerializer as ObjectSerializer<ByteArray>).deserialize(serializer, payload)
                else -> error("Unsupported payload ${payload::class}")
            }
        } catch (exception: SerializationException) {
            // The same distinction the SQL-backed store makes: a row this build cannot read is a
            // different thing from a row that is not there, and only the caller knows which of the
            // two it can carry on from.
            throw UnreadableObjectException(row.storeName, row.key, exception)
        }

        return StoredObject(
            key = row.key,
            value = value,
            storeName = row.storeName,
            createdAt = row.createdAt,
            updatedAt = row.updatedAt,
            sizeBytes = when (val payload = row.payload) {
                is String -> payload.length.toLong() * 2
                is ByteArray -> payload.size.toLong()
                else -> 0L
            },
        )
    }
}
