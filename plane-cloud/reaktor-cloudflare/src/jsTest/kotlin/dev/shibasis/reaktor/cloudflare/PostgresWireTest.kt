@file:OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)

package dev.shibasis.reaktor.cloudflare

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.async
import kotlinx.coroutines.await
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.js.Date
import kotlin.js.Promise
import kotlin.test.*

@JsModule("node:net") private external object WireNet {
    fun createServer(listener: (dynamic) -> Unit): dynamic
}

private val WireBuffer: dynamic = js("Buffer")

private fun int16(value: Int): dynamic {
    val bytes = WireBuffer.alloc(2)
    bytes.writeInt16BE(value, 0)
    return bytes
}

private fun int32(value: Int): dynamic {
    val bytes = WireBuffer.alloc(4)
    bytes.writeInt32BE(value, 0)
    return bytes
}

private fun text(value: String): dynamic = WireBuffer.from(value, "utf8")

private fun cstring(value: String): dynamic = text(value + "\u0000")

private fun frame(type: Char, vararg parts: dynamic): dynamic {
    val body = WireBuffer.concat(parts)
    return WireBuffer.concat(arrayOf(text(type.toString()), int32(body.length.unsafeCast<Int>() + 4), body))
}

private class FakePostgres(private val resolved: List<Int>) {
    val parses = mutableListOf<String>()
    val binds = mutableListOf<String>()
    val bound = mutableListOf<List<String?>>()
    val terminated = CompletableDeferred<Unit>()
    val holding = CompletableDeferred<Unit>()
    var trips = 0
    var failOn: String? = null
    var holdOn: String? = null
    private var parked: (() -> Unit)? = null
    private val server: dynamic = WireNet.createServer { socket: dynamic -> serve(socket) }

    suspend fun start(): String {
        val listening = CompletableDeferred<Unit>()
        server.listen(0, "127.0.0.1") { listening.complete(Unit) }
        listening.await()
        return "postgres://wire:wire@127.0.0.1:${server.address().port}/wire"
    }

    fun stop() {
        server.close()
    }

    fun release() {
        parked?.invoke()
        parked = null
    }

    private fun serve(socket: dynamic) {
        var pending: dynamic = WireBuffer.alloc(0)
        var started = false
        var held = false
        var declared = emptyList<Int>()
        var values = emptyList<String?>()
        val replies = mutableListOf<dynamic>()
        fun send() {
            socket.write(WireBuffer.concat(replies.toTypedArray()))
            replies.clear()
        }
        fun flush() {
            trips++
            if (held) parked = { held = false; send() } else send()
        }
        socket.on("error") { _: dynamic -> }
        socket.on("data") { chunk: dynamic ->
            pending = WireBuffer.concat(arrayOf(pending, chunk))
            while (true) {
                if (!started) {
                    if (pending.length.unsafeCast<Int>() < 4) break
                    val size = pending.readUInt32BE(0).unsafeCast<Int>()
                    if (pending.length.unsafeCast<Int>() < size) break
                    pending = pending.subarray(size)
                    started = true
                    socket.write(WireBuffer.concat(arrayOf(frame('R', int32(0)), frame('K', int32(7), int32(11)), frame('Z', text("I")))))
                    continue
                }
                if (pending.length.unsafeCast<Int>() < 5) break
                val size = pending.readUInt32BE(1).unsafeCast<Int>() + 1
                if (pending.length.unsafeCast<Int>() < size) break
                val type = Char(pending[0].unsafeCast<Int>())
                val body: dynamic = pending.subarray(5, size)
                pending = pending.subarray(size)
                when (type) {
                    'P' -> {
                        parses += body.toString("hex").unsafeCast<String>()
                        val name = body.indexOf(0).unsafeCast<Int>()
                        val query = body.indexOf(0, name + 1).unsafeCast<Int>()
                        declared = List(body.readInt16BE(query + 1).unsafeCast<Int>()) { body.readUInt32BE(query + 3 + it * 4).unsafeCast<Int>() }
                        replies.add(frame('1'))
                    }
                    'D' -> {
                        if (Char(body[0].unsafeCast<Int>()) == 'S') {
                            val types = declared.mapIndexed { index, declaredType -> int32(if (declaredType == 0) resolved.getOrElse(index) { 25 } else declaredType) }
                            replies.add(frame('t', int16(declared.size), *types.toTypedArray()))
                        }
                        replies.add(frame('T', int16(1), cstring("v"), int32(0), int16(0), int32(25), int16(-1), int32(-1), int16(0)))
                    }
                    'B' -> {
                        binds += body.toString("hex").unsafeCast<String>()
                        var at = body.indexOf(0).unsafeCast<Int>() + 1
                        at = body.indexOf(0, at).unsafeCast<Int>() + 1
                        at += 2 + body.readInt16BE(at).unsafeCast<Int>() * 2
                        val count = body.readInt16BE(at).unsafeCast<Int>()
                        at += 2
                        values = List(count) {
                            val length = body.readInt32BE(at).unsafeCast<Int>()
                            at += 4
                            if (length < 0) null else body.toString("utf8", at, at + length).unsafeCast<String>().also { at += length }
                        }
                        bound.add(values)
                        replies.add(frame('2'))
                    }
                    'E' -> {
                        val value = values.firstOrNull()
                        if (value != null && value == holdOn) {
                            held = true
                            holding.complete(Unit)
                        }
                        if (value != null && value == failOn) {
                            replies.add(frame('E', text("S"), cstring("ERROR"), text("C"), cstring("22P02"), text("M"), cstring("invalid input"), WireBuffer.alloc(1)))
                        } else {
                            val cell = if (value == null) int32(-1) else WireBuffer.concat(arrayOf(int32(WireBuffer.byteLength(value, "utf8").unsafeCast<Int>()), text(value)))
                            replies.add(frame('D', int16(1), cell))
                            replies.add(frame('C', cstring("SELECT 1")))
                        }
                    }
                    'S' -> {
                        replies.add(frame('Z', text("I")))
                        flush()
                    }
                    'H' -> flush()
                    'C' -> replies.add(frame('3'))
                    'Q' -> {
                        replies.add(frame('C', cstring("SELECT 0")))
                        replies.add(frame('Z', text("I")))
                        flush()
                    }
                    'X' -> {
                        terminated.complete(Unit)
                        socket.end()
                    }
                }
            }
        }
    }
}

class PostgresWireTest {
    private val binding = postgres("wire")

    private suspend fun <T> FakePostgres.session(execution: Any? = null, block: suspend PostgresDatabase.() -> T): T {
        val env: dynamic = js("({wire:{}})")
        env.wire.connectionString = start()
        try {
            return cloudflareContext(env, execution).postgres(binding, block = block)
        } finally {
            stop()
        }
    }

    private suspend fun FakePostgres.roundTrips(block: suspend () -> Unit): Int {
        val before = trips
        block()
        return trips - before
    }

    @Test
    fun aDescribedStatementTakesOneRoundTripWithTheSameBytes() = GlobalScope.promise {
        val server = FakePostgres(listOf(1184, 16, 25, 25, 1009))
        val injection = "x'); DROP TABLE chats; --"
        val trips = server.session {
            List(3) {
                server.roundTrips {
                    val row = rawRows(
                        "SELECT %V AS at, %V AS flag, %V AS plain, %V AS absent, %V AS list, %V AS big, %V AS date, %V AS yes",
                        "2026-11-25T10:00:00.123456+05:30", "true", injection, null, arrayOf("a", "b"), 9007199254740993L, Date(0.0), true,
                    ).single()
                    assertEquals("2026-11-25T04:30:00.123Z", row.string("v"))
                }
            }
        }
        assertEquals(listOf(2, 1, 1), trips)
        assertEquals(1, server.parses.distinct().size)
        assertEquals(1, server.binds.distinct().size)
        assertEquals(
            listOf("2026-11-25T04:30:00.123Z", "f", injection, null, "a,b", "9007199254740993", "1970-01-01T00:00:00.000Z", "t"),
            server.bound.last(),
        )
        val payload = text(injection).toString("hex").unsafeCast<String>()
        assertTrue(server.parses.none { it.contains(payload) })
    }

    @Test
    fun jsonParametersKeepTheDescribeRoundTrip() = GlobalScope.promise {
        val server = FakePostgres(listOf(3802))
        val trips = server.session {
            List(3) {
                server.roundTrips {
                    assertEquals("\"{\\\"a\\\":1}\"", rawRows("SELECT %V::jsonb AS wire_json", """{"a":1}""").single().string("v"))
                }
            }
        }
        assertEquals(listOf(2, 2, 2), trips)
        assertEquals(1, server.binds.distinct().size)
    }

    @Test
    fun declaredTypesKeepTheirOwnDescriptions() = GlobalScope.promise {
        val server = FakePostgres(listOf(25))
        val trips = server.session {
            listOf<Any>("x", "x", true, true).map { value -> server.roundTrips { rawRows("SELECT %V AS wire_declared", value) } }
        }
        assertEquals(listOf(2, 1, 2, 1), trips)
        assertEquals(listOf("x", "x", "t", "t"), server.bound.map { it.single() })
    }

    @Test
    fun aFailedExecutionDescribesTheStatementAgain() = GlobalScope.promise {
        val server = FakePostgres(listOf(25)).apply { failOn = "bad" }
        val outcomes = server.session {
            listOf("good", "good", "bad", "good", "good").map { value ->
                var failed = false
                val trips = server.roundTrips { failed = runCatching { rawRows("SELECT %V AS wire_failure", value) }.isFailure }
                trips to failed
            }
        }
        assertEquals(listOf(2 to false, 1 to false, 1 to true, 2 to false, 1 to false), outcomes)
    }

    @Test
    fun transactionsUseTheDescribedStatements() = GlobalScope.promise {
        val server = FakePostgres(listOf(2950))
        val id = "0f8fad5b-d9cb-469f-a165-70867728950e"
        val trips = server.session {
            rawRows("SELECT %V AS wire_transaction", id)
            transaction { server.roundTrips { assertEquals(id, rawRows("SELECT %V AS wire_transaction", id).single().string("v")) } }
        }
        assertEquals(1, trips)
    }

    @Test
    fun aCancelledQueryLeavesTheConnectionInStep() = GlobalScope.promise {
        val server = FakePostgres(listOf(25)).apply { holdOn = "held" }
        val after = server.session {
            rawRows("SELECT %V AS wire_cancel", "warm")
            rawRows("SELECT %V AS wire_cancel", "warm")
            val cancelled = launch { rawRows("SELECT %V AS wire_cancel", "held") }
            withTimeout(1000) { server.holding.await() }
            cancelled.cancelAndJoin()
            val next = async { rawRows("SELECT %V AS wire_cancel", "after").single().string("v") }
            yield()
            server.release()
            withTimeout(1000) { next.await() }
        }
        assertEquals("after", after)
    }

    @Test
    fun closingIsHandedToWaitUntil() = GlobalScope.promise {
        val server = FakePostgres(listOf(25))
        val waited = mutableListOf<Promise<Any?>>()
        val execution: dynamic = js("({})")
        execution.waitUntil = { promise: Promise<Any?> -> waited += promise }
        server.session(execution) { rawRows("SELECT %V AS wire_close", "x") }
        assertFalse(server.terminated.isCompleted)
        assertEquals(1, waited.size)
        waited.single().await()
        withTimeout(1000) { server.terminated.await() }
    }

    @Test
    fun aFailedCloseIsCaughtInsideWaitUntil() = GlobalScope.promise {
        val client: dynamic = js("({})")
        client.end = { Promise.reject(Throwable("close failed")) }
        val waited = mutableListOf<Promise<Any?>>()
        val execution: dynamic = js("({})")
        execution.waitUntil = { promise: Promise<Any?> -> waited += promise }
        PostgresDatabase(client).release(cloudflareContext(js("({})"), execution))
        assertEquals(1, waited.size)
        waited.single().await()
    }

    @Test
    fun closingIsAwaitedWithoutAnExecutionContext() = GlobalScope.promise {
        val ending = CompletableDeferred<Unit>()
        val client: dynamic = js("({})")
        client.end = { GlobalScope.promise { ending.await() } }
        val released = async { PostgresDatabase(client).release(cloudflareContext(js("({})"))) }
        yield()
        assertFalse(released.isCompleted)
        ending.complete(Unit)
        withTimeout(1000) { released.await() }
    }
}
