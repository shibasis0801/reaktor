package dev.shibasis.reaktor.db.core

import dev.shibasis.reaktor.core.structs.ConcurrentHashMap
import dev.shibasis.reaktor.core.utils.logger
import dev.shibasis.reaktor.core.utils.warn
import dev.shibasis.reaktor.db.DatabaseEvent
import dev.shibasis.reaktor.db.ObjectAddress
import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.db.ObjectStateKey
import dev.shibasis.reaktor.db.Origin
import dev.shibasis.reaktor.db.StoredObject
import dev.shibasis.reaktor.db.UnreadableObjectException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import kotlin.reflect.KClass

class ObjectStoreConfig {
    var cache: ObjectCache = LruObjectCache()
    var retention: RetentionPolicy = KeepForever
    var lockStripes: Int = 64
}

class KeyedGate<K>(
    stripes: Int = 64,
) {
    private val locks = Array(stripes.coerceAtLeast(1)) {
        Mutex()
    }

    suspend fun <R> withKey(
        key: K,
        block: suspend () -> R,
    ): R {
        val index = (key.hashCode() and Int.MAX_VALUE) % locks.size
        return locks[index].withLock {
            block()
        }
    }
}

class ObjectStore internal constructor(
    val database: ObjectDatabase,
    val storeName: String,
    config: ObjectStoreConfig,
) {
    val cache: ObjectCache = config.cache
    val retention: RetentionPolicy = config.retention

    private val states = ConcurrentHashMap<ObjectStateKey, ObjectState<*>>()
    private val statesByKey = ConcurrentHashMap<String, ObjectState<*>>()
    private val stateTypesByKey = ConcurrentHashMap<String, KClass<*>>()
    private val gate = KeyedGate<String>(config.lockStripes)

    inline fun <reified T : Any> serializer(): KSerializer<T> {
        return database.objectSerializer.serializersModule.serializer()
    }

    inline fun <reified T : Any> state(key: String): ObjectState<T> =
        state(key, T::class, serializer())

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> state(
        key: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
    ): ObjectState<T> {
        val previousType = stateTypesByKey.putIfAbsent(key, type)

        require(previousType == null || previousType == type) {
            "Object '$storeName/$key' is already opened as ${previousType?.simpleName}, " +
                "cannot open as ${type.simpleName}."
        }

        val stateKey = ObjectStateKey(key, type)

        val state = states.getOrPut(stateKey) {
            ObjectState(
                store = this,
                key = key,
                type = type,
                serializer = serializer,
            )
        } as ObjectState<T>
        statesByKey.putIfAbsent(key, state)
        return state
    }

    suspend inline fun <reified T : Any> read(key: String): StoredObject<T>? =
        readDirect(key, T::class, serializer())

    suspend inline fun <reified T : Any> write(
        key: String,
        value: T,
    ): StoredObject<T> =
        writeDirect(key, value, T::class, serializer())

    suspend inline fun <reified T : Any> update(
        key: String,
        noinline transform: (T) -> T,
    ): StoredObject<T> =
        updateDirect(key, T::class, serializer(), transform)

    @PublishedApi
    internal suspend fun <T : Any> readDirect(
        key: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
    ): StoredObject<T>? {
        if (statesByKey[key] != null) {
            return state(key, type, serializer).load()
        }
        cache.get(ObjectAddress(storeName, key), type)
            ?.takeIf { retention.isValid(it) }
            ?.let { return it }

        return serial(key) {
            val loaded = readDirectLocked(key, type, serializer)
            if (loaded != null) {
                statesByKey[key]?.applyDatabaseEvent(DatabaseEvent.Put(storeName, key, loaded, Origin.Local))
            }
            loaded
        }
    }

    @PublishedApi
    internal suspend fun <T : Any> writeDirect(
        key: String,
        value: T,
        type: KClass<T>,
        serializer: KSerializer<T>,
    ): StoredObject<T> {
        val previousType = stateTypesByKey[key]
        require(previousType == null || previousType == type) {
            "Object '$storeName/$key' is already opened as ${previousType?.simpleName}, " +
                "cannot open as ${type.simpleName}."
        }
        return serial(key) {
            database.put(
                storeName = storeName,
                key = key,
                value = value,
                serializer = serializer,
            )
        }
    }

    @PublishedApi
    internal suspend fun <T : Any> updateDirect(
        key: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
        transform: (T) -> T,
    ): StoredObject<T> {
        if (statesByKey[key] != null) {
            return state(key, type, serializer).update(transform)
        }
        return serial(key) {
            val current = readDirectLocked(key, type, serializer)
                ?: error("Cannot update missing object: $storeName/$key")
            val next = transform(current.value)
            database.put(
                storeName = storeName,
                key = key,
                value = next,
                serializer = serializer,
            )
        }
    }

    private suspend fun <T : Any> readDirectLocked(
        key: String,
        type: KClass<T>,
        serializer: KSerializer<T>,
    ): StoredObject<T>? {
        cache.get(ObjectAddress(storeName, key), type)
            ?.takeIf { retention.isValid(it) }
            ?.let { return it }

        val loaded = try {
            database.get(
                storeName = storeName,
                key = key,
                type = type,
                serializer = serializer,
            )
        } catch (exception: UnreadableObjectException) {
            val quarantined = database.quarantine(storeName, key)
            log.warn {
                if (quarantined != null) {
                    "Set aside unreadable $storeName/$key as $quarantined: ${exception.cause?.message}"
                } else {
                    "Cannot read $storeName/$key and cannot set it aside: ${exception.cause?.message}"
                }
            }
            null
        }

        if (loaded == null) {
            cache.remove(ObjectAddress(storeName, key))
            return null
        }

        if (!retention.isValid(loaded)) {
            cache.remove(ObjectAddress(storeName, key))
            database.delete(storeName, key)
            return null
        }

        cache.put(loaded)
        return loaded
    }

    suspend inline fun <reified T : Any> put(
        key: String,
        value: T,
    ): StoredObject<T> =
        write(key, value)

    suspend inline fun <reified T : Any> get(key: String): StoredObject<T>? =
        read(key)

    suspend inline fun <reified T : Any> getAll(): List<StoredObject<T>> {
        val values = database.getAll(
            storeName = storeName,
            type = T::class,
            serializer = serializer(),
        )
        val cacheEntries = values.size <= BULK_SCAN_CACHE_THRESHOLD
        return values.filter { stored ->
            if (retention.isValid(stored)) {
                applyLoaded(stored, cacheEntries)
                true
            } else {
                database.delete(storeName, stored.key)
                false
            }
        }
    }

    /** [ObjectDatabase.getRange] for this store, with the store's retention applied as [getAll] does. */
    suspend inline fun <reified T : Any> getRange(
        from: String? = null,
        until: String? = null,
        limit: Int = Int.MAX_VALUE,
        descending: Boolean = false,
    ): List<StoredObject<T>> {
        val values = database.getRange(storeName, T::class, serializer(), from, until, limit, descending)
        val cacheEntries = values.size <= BULK_SCAN_CACHE_THRESHOLD
        return values.filter { stored ->
            if (retention.isValid(stored)) {
                applyLoaded(stored, cacheEntries)
                true
            } else {
                database.delete(storeName, stored.key)
                false
            }
        }
    }

    /** [ObjectDatabase.getContaining] for this store, with the store's retention applied. */
    suspend inline fun <reified T : Any> getContaining(
        needle: String,
        limit: Int = Int.MAX_VALUE,
        descending: Boolean = false,
    ): List<StoredObject<T>> {
        val values = database.getContaining(storeName, T::class, serializer(), needle, limit, descending)
        val cacheEntries = values.size <= BULK_SCAN_CACHE_THRESHOLD
        return values.filter { stored ->
            if (retention.isValid(stored)) {
                applyLoaded(stored, cacheEntries)
                true
            } else {
                database.delete(storeName, stored.key)
                false
            }
        }
    }

    suspend fun delete(key: String) {
        database.delete(storeName, key)
    }

    suspend fun clear() {
        database.clear(storeName)
    }

    internal suspend fun <R> serial(
        key: String,
        block: suspend () -> R,
    ): R = gate.withKey(key, block)

    @PublishedApi
    internal suspend fun applyLoaded(stored: StoredObject<*>, cacheEntry: Boolean = true) {
        if (cacheEntry) cache.put(stored)
        statesByKey[stored.key]?.applyDatabaseEvent(DatabaseEvent.Put(storeName, stored.key, stored, Origin.Local))
    }

    @PublishedApi
    internal companion object {
        const val BULK_SCAN_CACHE_THRESHOLD = 256
        val log = "ObjectStore".logger()
    }

    internal suspend fun onDatabaseEvent(event: DatabaseEvent) {
        when (event) {
            is DatabaseEvent.Put<*> -> {
                cache.put(event.stored)
                statesByKey[event.key]?.applyDatabaseEvent(event)
            }

            is DatabaseEvent.Invalidated -> {
                cache.remove(ObjectAddress(storeName, event.key))
                statesByKey[event.key]?.applyDatabaseEvent(event)
            }

            is DatabaseEvent.Delete -> {
                cache.remove(ObjectAddress(storeName, event.key))
                statesByKey[event.key]?.applyDatabaseEvent(event)
            }

            is DatabaseEvent.Clear -> {
                cache.clear(storeName)
                states.values().forEach {
                    it.applyDatabaseEvent(event)
                }
            }

            DatabaseEvent.ClearAll -> {
                cache.clear()
                states.values().forEach {
                    it.applyDatabaseEvent(event)
                }
            }

            is DatabaseEvent.Get,
            is DatabaseEvent.GetAll -> {
                // Read events are telemetry only.
            }
        }
    }
}

/** Actively sweeps expired rows without decoding payloads when this store uses a time-based [RetentionPolicy]. */
suspend fun ObjectStore.sweepExpired(limit: Int = Int.MAX_VALUE): Int {
    val cutoff = retention.expiredBeforeMillis() ?: return 0
    return database.deleteUpdatedBefore(storeName, cutoff, limit)
}
