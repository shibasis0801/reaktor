package dev.shibasis.reaktor.service.contract

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
data class FastPing(val seq: Int, val tag: String)

@Serializable
data class FastPong(val seq: Int, val reply: String)

private object PingBinaryCodec : BinaryCodec<FastPing> {
    override val schemaDigest: Long = 0x11223344_55667788L
    override fun encode(value: FastPing): ByteArray {
        val tagBytes = value.tag.encodeToByteArray()
        val out = ByteArray(8 + tagBytes.size)
        out[0] = (value.seq and 0xFF).toByte()
        out[1] = ((value.seq ushr 8) and 0xFF).toByte()
        out[2] = ((value.seq ushr 16) and 0xFF).toByte()
        out[3] = ((value.seq ushr 24) and 0xFF).toByte()
        out[4] = (tagBytes.size and 0xFF).toByte()
        out[5] = ((tagBytes.size ushr 8) and 0xFF).toByte()
        out[6] = ((tagBytes.size ushr 16) and 0xFF).toByte()
        out[7] = ((tagBytes.size ushr 24) and 0xFF).toByte()
        tagBytes.copyInto(out, 8)
        return out
    }

    override fun decode(bytes: ByteArray, offset: Int, length: Int): FastPing {
        val seq = (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
        val len = (bytes[offset + 4].toInt() and 0xFF) or
            ((bytes[offset + 5].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 6].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 7].toInt() and 0xFF) shl 24)
        return FastPing(seq, bytes.decodeToString(offset + 8, offset + 8 + len))
    }
}

private object PongBinaryCodec : BinaryCodec<FastPong> {
    override val schemaDigest: Long = 0x22334455_66778899L
    override fun encode(value: FastPong): ByteArray = PingBinaryCodec.encode(FastPing(value.seq, value.reply))
    override fun decode(bytes: ByteArray, offset: Int, length: Int): FastPong =
        PingBinaryCodec.decode(bytes, offset, length).let { FastPong(it.seq, it.tag) }
}

private open class FastEchoService : Service("test.fast.echo") {
    override val wire: Wire get() = Wire.Binary
    open val ping by binaryCall(PingBinaryCodec, PongBinaryCodec, effect = Effect.ReadOnly)
    open val asyncEcho by call<FastPing, FastPong>(effect = Effect.ReadOnly)
}

private class FastEchoServer : FastEchoService() {
    override val ping = super.ping.handleSync { req -> FastPong(req.seq + 1, "ok:${req.tag}") }
    override val asyncEcho = super.asyncEcho.handleFast { req -> FastPong(req.seq * 2, "fast:${req.tag}") }
}

class FastPathTest {
    @Test
    fun rungF0SyncAndDirectHandleExecuteZeroCoroutine() {
        val server = FastEchoServer()
        val link = LocalLink(server, fastPath = true)
        val client = FastEchoService() over link

        assertEquals(0, client.ping.slotIndex)
        assertEquals(1, client.asyncEcho.slotIndex)
        assertEquals(fnv1a32("test.fast.echo@1/ping"), client.ping.opId)
        assertEquals(client.ping.opId, server.operationById(client.ping.opId)?.opId)

        // Direct synchronous call (Rung F0)
        val resp = client.ping.callSync(FastPing(41, "hi"))
        assertEquals(FastPong(42, "ok:hi"), resp)

        // Compiled DirectCallHandle including raw binary bytes path
        val handle = link.directHandle(client.ping)
        assertNotNull(handle)
        assertTrue(handle.supportsRawBytes)
        assertEquals(FastPong(100, "ok:direct"), handle(FastPing(99, "direct")))

        val reqBytes = PingBinaryCodec.encode(FastPing(7, "raw"))
        val respBuf = ByteArray(128)
        val n = handle.invokeRaw(reqBytes, 0, reqBytes.size, respBuf, 0)
        assertEquals(FastPong(8, "ok:raw"), PongBinaryCodec.decode(respBuf, 0, n))
    }

    @Test
    fun rungF1FastSuspendingAndDynamicInterceptorInvalidation() = runTest {
        val server = FastEchoServer()
        val link = LocalLink(server, fastPath = true)
        val client = FastEchoService() over link

        assertEquals(FastPong(20, "fast:a"), client.asyncEcho(FastPing(10, "a")))
        assertEquals(FastPong(11, "ok:b"), client.ping(FastPing(10, "b")))

        // Installing an interceptor dynamically invalidates CompiledChain and blocks F0 callSync
        val seen = mutableListOf<String>()
        val uninstall = Interceptors.install(object : Interceptor {
            override suspend fun <In, R> intercept(exchange: Exchange<In, R>, next: Next<In, R>): R {
                seen += "${exchange.side}:${exchange.name}"
                return next(exchange)
            }
        })
        try {
            assertNull(link.directHandle(client.ping))
            assertFailsWith<UnsupportedOperationException> { client.ping.callSync(FastPing(1, "x")) }
            assertEquals(FastPong(2, "ok:x"), client.ping(FastPing(1, "x")))
            assertEquals(listOf("Client:ping", "Server:ping"), seen)
        } finally {
            uninstall()
        }

        // After uninstalling, F0 recovers immediately
        assertNotNull(link.directHandle(client.ping))
        assertEquals(FastPong(3, "ok:y"), client.ping.callSync(FastPing(2, "y")))
    }

    @Test
    fun creditWindowEnforcesStrictBounds() {
        val win = CreditWindow(maxItems = 2, maxBytes = 100)
        assertTrue(win.tryConsume(60))
        assertEquals(1, win.itemsRemaining)
        assertEquals(40, win.bytesRemaining)
        assertFalse(win.tryConsume(50)) // exceeds remaining bytes
        assertEquals(1, win.itemsRemaining) // rollback item credit on byte failure
        assertTrue(win.tryConsume(40))
        assertFalse(win.tryConsume(0)) // out of item credits
        win.grant(deltaItems = 10, deltaBytes = 1000)
        assertEquals(2, win.itemsRemaining) // clamped to maxItems
        assertEquals(100, win.bytesRemaining) // clamped to maxBytes
    }
}
