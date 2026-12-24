package dev.shibasis.reaktor.work.store

import dev.shibasis.reaktor.db.ObjectDatabase
import kotlinx.serialization.KSerializer
import kotlin.reflect.KClass

internal sealed interface RowStamp<out T> {
    data class Version(val number: Long?) : RowStamp<Nothing>
    data class Content<T>(val expected: T?) : RowStamp<T>
}

internal data class StampedRow<T>(val value: T?, val stamp: RowStamp<T>)

internal suspend fun <T : Any> ObjectDatabase.readStamped(
    store: String,
    key: String,
    type: KClass<T>,
    codec: KSerializer<T>,
): StampedRow<T> = try {
    val row = getVersioned(store, key, type, codec)
    StampedRow(row?.value, RowStamp.Version(row?.version))
} catch (_: UnsupportedOperationException) {
    val value = get(store, key, type, codec)?.value
    StampedRow(value, RowStamp.Content(value))
}

internal suspend fun <T : Any> ObjectDatabase.insertRow(
    store: String,
    key: String,
    value: T,
    codec: KSerializer<T>,
): Boolean = try {
    replace(store, key, null, value, codec)
} catch (_: UnsupportedOperationException) {
    compareAndSet(store, key, null, value, codec)
}

internal suspend fun <T : Any> ObjectDatabase.writeStamped(
    store: String,
    key: String,
    stamp: RowStamp<T>,
    value: T,
    codec: KSerializer<T>,
): Boolean = when (stamp) {
    is RowStamp.Version -> replace(store, key, stamp.number, value, codec)
    is RowStamp.Content -> compareAndSet(store, key, stamp.expected, value, codec)
}
