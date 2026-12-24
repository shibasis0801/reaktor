package dev.shibasis.reaktor.cloudflare.storage

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DurableSqlTest {
    private fun execFakeSql(
        statement: String,
        rawArgs: Array<dynamic>,
        target: MutableMap<String, Pair<String, Double>>,
    ): dynamic {
        val cursor: dynamic = js("({})")
        when {
            statement.startsWith("INSERT") -> {
                target[rawArgs[0] as String] = (rawArgs[1] as String) to (rawArgs[2] as Number).toDouble()
                cursor.toArray = { emptyArray<dynamic>() }
                cursor.rowsRead = 0
                cursor.rowsWritten = 1
            }
            statement.startsWith("SELECT") -> {
                val rows = target.entries.map { (k, pair) ->
                    val row: dynamic = js("({})")
                    row.id = k
                    row.payload = pair.first
                    row.seq = pair.second
                    row
                }.toTypedArray()
                cursor.toArray = { rows }
                cursor.rowsRead = rows.size
                cursor.rowsWritten = 0
            }
            else -> {
                cursor.toArray = { emptyArray<dynamic>() }
                cursor.rowsRead = 0
                cursor.rowsWritten = 0
            }
        }
        return cursor
    }

    private fun fakeStorage(): Pair<dynamic, MutableList<Pair<String, List<Any?>>>> {
        val log = mutableListOf<Pair<String, List<Any?>>>()
        val committed = linkedMapOf<String, Pair<String, Double>>()
        var working = linkedMapOf<String, Pair<String, Double>>()
        var inTx = false
        val storage: dynamic = js("({})")
        val sql: dynamic = js("({})")
        val dispatch: (String, Array<dynamic>) -> dynamic = { statement, rawArgs ->
            log.add(statement to rawArgs.toList())
            execFakeSql(statement, rawArgs, if (inTx) working else committed)
        }
        val wrapExec: dynamic = js(
            "(function(cb) { return function(stmt) { return cb(stmt, Array.prototype.slice.call(arguments, 1)); }; })",
        )
        sql.exec = wrapExec(dispatch)
        storage.sql = sql
        storage.transactionSync = { block: () -> dynamic ->
            working = LinkedHashMap(committed)
            inTx = true
            try {
                val res = block()
                committed.clear()
                committed.putAll(working)
                res
            } finally {
                inTx = false
            }
        }
        return Pair(storage, log)
    }

    @Test
    fun durableSqlExecutesSynchronousTransactionsWithRollbackAndParameterBinding() {
        val (storage, log) = fakeStorage()
        val sql: DurableSql = durableSql(storage)

        val written = sql.transactionSync {
            val ins = execute("INSERT INTO journal (id, payload, seq) VALUES (?, ?, ?)", "op-1", "hello", 42L)
            assertEquals(1L, ins.rowsWritten)
            execute("SELECT id, payload, seq FROM journal")
        }
        assertEquals(1, written.rows.size)
        assertEquals("op-1", written.rows.single()["id"]?.jsonPrimitive?.content)
        assertEquals("hello", written.rows.single()["payload"]?.jsonPrimitive?.content)
        assertEquals(42, written.rows.single()["seq"]?.jsonPrimitive?.intOrNull)
        assertEquals(42.0, log.first().second[2])

        assertFailsWith<IllegalStateException> {
            sql.transactionSync {
                execute("INSERT INTO journal (id, payload, seq) VALUES (?, ?, ?)", "op-rollback", "bad", 99L)
                throw IllegalStateException("abort tx")
            }
        }
        val afterRollback = sql.execute("SELECT id, payload, seq FROM journal")
        assertEquals(listOf("op-1"), afterRollback.rows.map { it["id"]?.jsonPrimitive?.content })
        assertFailsWith<IllegalArgumentException> { sql.execute("   ") }
    }

    @Test
    fun durableAlarmsSchedulesAndClearsSafely() = runTest {
        var scheduledAt: Double? = null
        var cleared = false
        val storage: dynamic = js("({})")
        storage.setAlarm = { at: Double ->
            scheduledAt = at
            Promise.resolve(Unit)
        }
        storage.deleteAlarm = {
            cleared = true
            Promise.resolve(Unit)
        }
        val alarms = durableAlarms(storage)
        alarms.schedule(1_800_000_000_000.0)
        assertEquals(1_800_000_000_000.0, scheduledAt)
        alarms.clear()
        assertTrue(cleared)
        assertFailsWith<IllegalArgumentException> { alarms.schedule(-1.0) }
        assertFailsWith<IllegalArgumentException> { alarms.schedule(Double.NaN) }
    }

    @Test
    fun durableSocketsAcceptsTagsRoundTripsAttachmentAndFiltersByTag() {
        val accepted = mutableListOf<Pair<dynamic, List<String>>>()
        val state: dynamic = js("({})")
        state.acceptWebSocket = { ws: dynamic, tags: Array<String>? ->
            val tagList: List<String> = tags?.toList() ?: emptyList()
            accepted.add(Pair<dynamic, List<String>>(ws, tagList))
        }
        state.getWebSockets = { tag: String? ->
            accepted.filter { tag == null || tag in it.second }.map { it.first }.toTypedArray()
        }
        fun fakeSocket(): dynamic {
            var stored: dynamic = null
            val ws: dynamic = js("({})")
            ws.serializeAttachment = { value: dynamic -> stored = value }
            ws.deserializeAttachment = { stored }
            return ws
        }
        val sockets = durableSockets(state)
        val wsA = fakeSocket()
        val wsB = fakeSocket()
        val metaA = buildJsonObject {
            put("workspace", "ws-1")
            put("principal", "user-a")
        }
        val metaB = buildJsonObject { put("workspace", "ws-2") }
        sockets.accept(wsA, listOf("ws:ws-1", "feed"), metaA)
        sockets.accept(wsB, listOf("ws:ws-2"), metaB)

        assertEquals(2, sockets.open().size)
        assertEquals(listOf(wsA), sockets.open("ws:ws-1"))
        assertEquals(listOf(wsB), sockets.open("ws:ws-2"))
        assertEquals("user-a", readSocketAttachment(wsA)?.get("principal")?.jsonPrimitive?.content)
        assertNull(readSocketAttachment(js("({})")))
        assertFailsWith<IllegalArgumentException> {
            sockets.accept(wsA, listOf(" "), metaA)
        }
        assertFailsWith<IllegalArgumentException> {
            sockets.accept(wsA, (1..11).map { "t-$it" }, metaA)
        }
    }
}
