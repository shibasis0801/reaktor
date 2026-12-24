package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.db.StoredObject
import dev.shibasis.reaktor.io.serialization.TextSerializer
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlin.reflect.KClass

internal class WorkspaceTestDatabase(private val encode: TextSerializer = TextSerializer()) : ObjectDatabase(encode) {
    private val lock = Mutex()
    private val rows = mutableMapOf<String, MutableMap<String, String>>()
    var beforeCompareAndSet: suspend () -> Unit = {}
    var beforeWrite: suspend (String, String) -> Unit = { _, _ -> }
    var beforeDelete: suspend (String, String) -> Unit = { _, _ -> }

    private fun <T : Any> stored(store: String, key: String, payload: String, serializer: KSerializer<T>) =
        StoredObject(key, encode.deserialize(serializer, payload), store, 0, 0)

    suspend fun keys(store: String): Set<String> = lock.withLock { rows[store].orEmpty().keys.toSet() }

    override suspend fun <T : Any> putRaw(storeName: String, key: String, value: T, serializer: KSerializer<T>) =
        lock.withLock {
            val payload = encode.serialize(serializer, value)
            rows.getOrPut(storeName, ::mutableMapOf)[key] = payload
            stored(storeName, key, payload, serializer)
        }

    override suspend fun <T : Any> getRaw(storeName: String, key: String, type: KClass<T>, serializer: KSerializer<T>) =
        lock.withLock { rows[storeName]?.get(key)?.let { stored(storeName, key, it, serializer) } }

    override suspend fun <T : Any> getAllRaw(storeName: String, type: KClass<T>, serializer: KSerializer<T>) =
        lock.withLock {
            rows[storeName].orEmpty().map { (key, payload) -> stored(storeName, key, payload, serializer) }
        }

    override suspend fun <T : Any> compareAndSetRaw(
        storeName: String, key: String, expected: T?, value: T, serializer: KSerializer<T>,
    ): Boolean {
        beforeCompareAndSet()
        beforeWrite(storeName, key)
        return lock.withLock {
            val store = rows.getOrPut(storeName, ::mutableMapOf)
            val prior = store[key]?.let { encode.deserialize(serializer, it) }
            if (prior != expected) return@withLock false
            store[key] = encode.serialize(serializer, value)
            true
        }
    }

    override suspend fun deleteRaw(storeName: String, key: String) {
        beforeDelete(storeName, key)
        lock.withLock { rows[storeName]?.remove(key) }
    }

    override suspend fun clearRaw(storeName: String) {
        lock.withLock { rows.remove(storeName) }
    }

    override suspend fun clearRaw() = lock.withLock { rows.clear() }
}
