package dev.shibasis.reaktor.cloudflare.storage

import dev.shibasis.reaktor.cloudflare.runtime.dynamicToJsonElement
import kotlinx.coroutines.await
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.js.Promise
import kotlin.js.jsTypeOf

private const val MAX_JS_SAFE_LONG = 9_007_199_254_740_991L
private const val MIN_JS_SAFE_LONG = -9_007_199_254_740_991L
private const val MAX_SOCKET_TAGS = 10
private const val MAX_SOCKET_TAG_LENGTH = 256

class DurableSqlResult internal constructor(
    val rows: List<JsonObject>,
    val rowsRead: Long,
    val rowsWritten: Long,
) {
    companion object {
        fun of(
            rows: List<JsonObject>,
            rowsRead: Long = 0L,
            rowsWritten: Long = 0L,
        ): DurableSqlResult = DurableSqlResult(rows, rowsRead, rowsWritten)
    }
}

interface DurableSql {
    fun execute(statement: String, vararg parameters: Any?): DurableSqlResult
    fun <T> transactionSync(block: DurableSql.() -> T): T
}

interface DurableAlarms {
    suspend fun schedule(atEpochMillis: Double)
    suspend fun clear()
}

interface DurableSockets {
    fun accept(socket: dynamic, tags: List<String>, attachment: JsonObject)
    fun open(tag: String? = null): List<dynamic>
}

fun durableSql(rawStorage: dynamic): DurableSql = CloudflareDurableSql(rawStorage)

fun durableAlarms(rawStorage: dynamic): DurableAlarms = CloudflareDurableAlarms(rawStorage)

fun durableSockets(rawState: dynamic): DurableSockets = CloudflareDurableSockets(rawState)

fun readSocketAttachment(socket: dynamic): JsonObject? {
    if (socket == null || jsTypeOf(socket.deserializeAttachment) != "function") return null
    val raw = socket.deserializeAttachment()
    if (raw == null || raw == undefined) return null
    return dynamicToJsonElement(raw) as? JsonObject
}

private class CloudflareDurableSql(private val rawStorage: dynamic) : DurableSql {
    override fun execute(statement: String, vararg parameters: Any?): DurableSqlResult {
        require(statement.isNotBlank()) { "SQL statement must not be blank" }
        val sql = rawStorage.sql ?: error("Durable Object SQLite storage is unavailable")
        val args = arrayOfNulls<dynamic>(parameters.size + 1)
        args[0] = statement
        for (index in parameters.indices) {
            args[index + 1] = normalizeSqlParameter(parameters[index])
        }
        val cursor = sql.exec.apply(sql, args)
        val rawRows = readCursorRows(cursor)
        val rows = rawRows.map { row ->
            dynamicToJsonElement(row) as? JsonObject ?: error("SQL row must deserialize to a JSON object")
        }
        val rowsRead = (cursor?.rowsRead as? Number)?.toLong() ?: 0L
        val rowsWritten = (cursor?.rowsWritten as? Number)?.toLong() ?: 0L
        return DurableSqlResult(rows = rows, rowsRead = rowsRead, rowsWritten = rowsWritten)
    }

    override fun <T> transactionSync(block: DurableSql.() -> T): T {
        if (jsTypeOf(rawStorage.transactionSync) != "function") {
            error("Durable Object storage.transactionSync is unavailable")
        }
        var outcome: T? = null
        rawStorage.transactionSync {
            outcome = block()
        }
        @Suppress("UNCHECKED_CAST")
        return outcome as T
    }
}

private class CloudflareDurableAlarms(private val rawStorage: dynamic) : DurableAlarms {
    override suspend fun schedule(atEpochMillis: Double) {
        require(atEpochMillis.isFinite() && atEpochMillis >= 0.0) {
            "Alarm timestamp must be a finite non-negative epoch millisecond"
        }
        rawStorage.setAlarm(atEpochMillis).unsafeCast<Promise<Any?>>().await()
    }

    override suspend fun clear() {
        rawStorage.deleteAlarm().unsafeCast<Promise<Any?>>().await()
    }
}

private class CloudflareDurableSockets(private val rawState: dynamic) : DurableSockets {
    override fun accept(socket: dynamic, tags: List<String>, attachment: JsonObject) {
        require(socket != null) { "WebSocket must not be null" }
        require(tags.size <= MAX_SOCKET_TAGS) { "At most $MAX_SOCKET_TAGS WebSocket tags are supported" }
        for (tag in tags) {
            require(tag.isNotBlank() && tag.length <= MAX_SOCKET_TAG_LENGTH) {
                "WebSocket tag must be non-blank and at most $MAX_SOCKET_TAG_LENGTH characters"
            }
        }
        if (tags.isEmpty()) {
            rawState.acceptWebSocket(socket)
        } else {
            rawState.acceptWebSocket(socket, tags.toTypedArray())
        }
        if (jsTypeOf(socket.serializeAttachment) == "function") {
            socket.serializeAttachment(JSON.parse<dynamic>(attachment.toString()))
        }
    }

    override fun open(tag: String?): List<dynamic> {
        val raw = if (tag == null) {
            rawState.getWebSockets()
        } else {
            require(tag.isNotBlank()) { "WebSocket tag filter must not be blank" }
            rawState.getWebSockets(tag)
        }
        if (raw == null || raw == undefined) return emptyList()
        return raw.unsafeCast<Array<dynamic>>().toList()
    }
}

private fun normalizeSqlParameter(value: Any?): dynamic = when (value) {
    null -> null
    is String, is Boolean, is Int, is Short, is Byte, is Float, is Double -> value
    is Long -> {
        require(value in MIN_JS_SAFE_LONG..MAX_JS_SAFE_LONG) {
            "SQL integer parameter $value exceeds JS safe integer bounds"
        }
        value.toDouble()
    }
    is JsonElement -> value.toString()
    else -> value
}

private fun readCursorRows(cursor: dynamic): List<dynamic> {
    if (cursor == null || cursor == undefined) return emptyList()
    if (jsTypeOf(cursor.toArray) == "function") {
        val array = cursor.toArray()
        return if (array == null || array == undefined) emptyList() else array.unsafeCast<Array<dynamic>>().toList()
    }
    if (js("Array.isArray(cursor)").unsafeCast<Boolean>()) {
        return cursor.unsafeCast<Array<dynamic>>().toList()
    }
    return emptyList()
}
