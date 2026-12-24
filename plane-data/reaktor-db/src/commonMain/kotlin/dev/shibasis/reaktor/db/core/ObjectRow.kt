package dev.shibasis.reaktor.db.core

import app.cash.sqldelight.db.SqlCursor
import dev.shibasis.reaktor.db.StoredObject
import dev.shibasis.reaktor.db.UnreadableObjectException
import dev.shibasis.reaktor.io.serialization.BinarySerializer
import dev.shibasis.reaktor.io.serialization.ObjectSerializer
import dev.shibasis.reaktor.io.serialization.TextSerializer
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException

/** A failed decode identifies the row while leaving its bytes available for recovery. */
internal fun <T : Any> ObjectSerializer<*>.decodeRow(cursor: SqlCursor, serializer: KSerializer<T>): StoredObject<T> {
    val key = cursor.string(0)
    val store = cursor.string(2)
    val (value, sizeBytes) = try {
        when (this) {
            is BinarySerializer -> {
                val bytes = checkNotNull(cursor.getBytes(1)) { "Column 1 is null" }
                deserialize(serializer, bytes) to bytes.size.toLong()
            }

            is TextSerializer -> {
                val text = cursor.string(1)
                deserialize(serializer, text) to (text.length.toLong() * 2)
            }
        }
    } catch (exception: SerializationException) {
        throw UnreadableObjectException(store, key, exception)
    }
    return StoredObject(key, value, store, cursor.long(3), cursor.long(4), sizeBytes)
}

internal fun SqlCursor.string(index: Int): String = checkNotNull(getString(index)) { "Column $index is null" }

internal fun SqlCursor.long(index: Int): Long = checkNotNull(getLong(index)) { "Column $index is null" }
