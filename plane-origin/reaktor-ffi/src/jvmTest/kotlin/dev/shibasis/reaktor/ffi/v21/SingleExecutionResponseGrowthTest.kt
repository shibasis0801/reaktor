package dev.shibasis.reaktor.ffi.v21

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier1.InProcessFfiLink
import dev.shibasis.reaktor.ffi.tier1.LocalBinaryRuntime
import dev.shibasis.reaktor.ffi.retirement.loadTestRuntime
import dev.shibasis.reaktor.ffi.tier3.NetRpcLink
import dev.shibasis.reaktor.service.contract.BinaryCodec
import dev.shibasis.reaktor.service.contract.CallFailure
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.OutcomeUnknown
import dev.shibasis.reaktor.service.contract.RawBytesBinaryCodec
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.Unavailable
import dev.shibasis.reaktor.service.contract.Wire
import dev.shibasis.reaktor.service.contract.over
import java.nio.file.Path
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

private object IntCodec : BinaryCodec<Int> {
    override fun encode(value: Int): ByteArray = ByteArray(4).also { RffiProtocol.putI32LE(it, 0, value) }

    override fun decode(bytes: ByteArray, offset: Int, length: Int): Int = RffiProtocol.getI32LE(bytes, offset)
}

private open class SingleExecService : Service("rffi.single.exec") {
    override val wire: Wire get() = Wire.Binary
    open val grow by binaryCall(IntCodec, RawBytesBinaryCodec, effect = Effect.LocalEphemeral)
    open val legacyOverflow by binaryCall(IntCodec, RawBytesBinaryCodec, effect = Effect.LocalEphemeral)
}

class SingleExecutionResponseGrowthTest {
    @Test
    fun inProcessGrowingResponseExecutesHandlerExactlyOnceAcrossSizeBoundaries() = runBlocking {
        val runtime = LocalBinaryRuntime()
        val contract = SingleExecService()
        val growExecutions = AtomicInteger(0)
        val legacyExecutions = AtomicInteger(0)

        runtime.registerAlloc(contract.grow.opId.toInt()) { req ->
            growExecutions.incrementAndGet()
            val targetSize = RffiProtocol.getI32LE(req, 0)
            ByteArray(targetSize) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        }
        runtime.register(contract.legacyOverflow.opId.toInt()) { req, reqOff, _, resp, respOff, respCap ->
            legacyExecutions.incrementAndGet()
            val targetSize = RffiProtocol.getI32LE(req, reqOff)
            if (targetSize > respCap) {
                -RffiProtocol.ERR_BUFFER_TOO_SMALL
            } else {
                for (i in 0 until targetSize) resp[respOff + i] = 0x5A
                targetSize
            }
        }

        val initialCap = 64
        val maxCap = 256 * 1024
        val link = InProcessFfiLink(runtime, initialSlabCap = initialCap, maxResponseCap = maxCap)
        val client = SingleExecService().over(link)

        for (size in intArrayOf(63, 64, 65, 257, 131_072, maxCap)) {
            growExecutions.set(0)
            val result = client.grow(size)
            assertEquals(1, growExecutions.get(), "Handler ran more than once for growing size=$size")
            assertEquals(size, result.size)
            assertEquals(7.toByte(), result[0])
            assertEquals((((size - 1) * 31 + 7) and 0xFF).toByte(), result[size - 1])
        }

        growExecutions.set(0)
        val maxExceeded = assertFailsWith<CallFailure> { client.grow(maxCap + 1) }
        assertTrue(maxExceeded is OutcomeUnknown, "Expected OutcomeUnknown, got $maxExceeded")
        assertEquals(1, growExecutions.get(), "Overflow past maxCap must never re-execute handler")

        legacyExecutions.set(0)
        val legacyTooBig = assertFailsWith<CallFailure> { client.legacyOverflow(4096) }
        assertTrue(legacyTooBig is Unavailable, "Expected Unavailable, got $legacyTooBig")
        assertEquals(1, legacyExecutions.get(), "Legacy ERR_BUFFER_TOO_SMALL must never re-execute handler")
    }

    @Test
    fun panamaUpcallAndNativeTcpGrowingResponseExecuteExactlyOnceWhenNativeLibIsPresent() = runBlocking {
        val library = System.getProperty("rffi.native.lib") ?: System.getenv("RFFI_NATIVE_LIB") ?: return@runBlocking
        val contract = SingleExecService()
        val executions = AtomicInteger(0)
        val targetSize = 200_000

        loadTestRuntime(Path.of(library), registerBuiltins = false).use { runtime ->
            val opId = contract.grow.opId.toInt()
            val status = runtime.registerUpcall(opId) { req ->
                executions.incrementAndGet()
                val size = RffiProtocol.getI32LE(req, 0)
                ByteArray(size) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
            }
            assertEquals(RffiProtocol.OK, status)

            val link = InProcessFfiLink(runtime, initialSlabCap = 64)
            val inProcClient = SingleExecService().over(link)
            executions.set(0)
            val inProcResp = inProcClient.grow(targetSize)
            assertEquals(1, executions.get(), "Panama in-process upcall must execute once on oversized growth")
            assertEquals(targetSize, inProcResp.size)
            assertEquals(3.toByte(), inProcResp[0])
            assertEquals((((targetSize - 1) * 17 + 3) and 0xFF).toByte(), inProcResp[targetSize - 1])

            val fixedReq = IntCodec.encode(targetSize)
            val tinyResp = ByteArray(32)
            executions.set(0)
            val fixedRc = runtime.callSyncLen(opId, fixedReq, 0, fixedReq.size, tinyResp, 0, tinyResp.size)
            assertEquals(-RffiProtocol.ERR_OUTCOME_UNKNOWN, fixedRc)
            assertEquals(1, executions.get())

            val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val (server, port) = runtime.startNativeNetServer(port = 0, authenticationKey = key)
            try {
                NetRpcLink.overAuthenticatedTcp("127.0.0.1", port, key).use { netLink ->
                    val netClient = SingleExecService().over(netLink)
                    executions.set(0)
                    val netResp = netClient.grow(targetSize)
                    assertEquals(1, executions.get(), "Native TCP upcall must execute once on oversized growth")
                    assertContentEquals(inProcResp, netResp)
                }
            } finally {
                runtime.stopNativeNetServer(server)
            }
        }
    }
}
