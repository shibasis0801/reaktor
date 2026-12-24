package dev.shibasis.reaktor.ffi.v21

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier3.NetRpcLink
import dev.shibasis.reaktor.ffi.tier3.NetRpcServer
import dev.shibasis.reaktor.ffi.tier3.RffiMultiplexedConnection
import dev.shibasis.reaktor.ffi.tier3.StreamRffiFrameChannel
import dev.shibasis.reaktor.service.contract.BinaryCodec
import dev.shibasis.reaktor.service.contract.ContractDrift
import dev.shibasis.reaktor.service.contract.CreditWindow
import dev.shibasis.reaktor.service.contract.RawBytesBinaryCodec
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.Wire
import dev.shibasis.reaktor.service.contract.over
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private object StreamIntCodec : BinaryCodec<Int> {
    override fun encode(value: Int): ByteArray = ByteArray(4).also { RffiProtocol.putI32LE(it, 0, value) }

    override fun decode(bytes: ByteArray, offset: Int, length: Int): Int = RffiProtocol.getI32LE(bytes, offset)
}

private open class CreditStreamService : Service("rffi.credit.stream") {
    override val wire: Wire get() = Wire.Binary
    open val chunks by binaryStreamCompiled(StreamIntCodec, RawBytesBinaryCodec, "Int", "Bytes")
    open val mixed by binaryStreamCompiled(StreamIntCodec, RawBytesBinaryCodec, "Int", "Bytes")
    open val flood by binaryStreamCompiled(StreamIntCodec, RawBytesBinaryCodec, "Int", "Bytes")
}

private class CreditStreamServerImpl : CreditStreamService() {
    val enteredCount = AtomicInteger(0)
    val emittedCount = AtomicInteger(0)
    val twoEmitted = CountDownLatch(2)
    val floodCancelled = CountDownLatch(1)

    override val chunks = super.chunks.handle { total ->
        flow {
            for (i in 0 until total) {
                enteredCount.incrementAndGet()
                val payload = ByteArray(1024) { ((i + it) and 0xFF).toByte() }
                RffiProtocol.putI32LE(payload, 0, i)
                emit(payload)
                emittedCount.incrementAndGet()
                twoEmitted.countDown()
            }
        }
    }

    override val mixed = super.mixed.handle { pairs ->
        flow {
            for (i in 0 until pairs) {
                emit(ByteArray(100) { (i * 2).toByte() })
                emit(ByteArray(4000) { (i * 2 + 1).toByte() })
            }
        }
    }

    override val flood = super.flood.handle { total ->
        flow {
            try {
                for (i in 0 until total) {
                    val payload = ByteArray(1024)
                    RffiProtocol.putI32LE(payload, 0, i)
                    emit(payload)
                }
            } finally {
                floodCancelled.countDown()
            }
        }
    }
}

class CreditBackpressureTest {
    @Test
    fun byteCreditWindowThrottlesFastProducerAndDeliversAllChunksInOrder() = runBlocking {
        val impl = CreditStreamServerImpl()
        NetRpcServer.tcp(impl, port = 0).start().use { server ->
            val window = CreditWindow(maxItems = 8, maxBytes = 2048)
            NetRpcLink("127.0.0.1", server.boundPort, creditWindow = window).use { link ->
                val client = CreditStreamService().over(link)
                val received = ArrayList<Int>()
                var checkedPause = false

                withTimeout(10_000L) {
                    client.chunks(16).collect { chunk ->
                        val seq = RffiProtocol.getI32LE(chunk, 0)
                        if (!checkedPause) {
                            checkedPause = true
                            assertTrue(impl.twoEmitted.await(5, TimeUnit.SECONDS))
                            assertEquals(
                                2,
                                impl.emittedCount.get(),
                                "Byte credit window (2048 B) must cap in-flight chunks to 2",
                            )
                            assertTrue(
                                impl.enteredCount.get() <= 3,
                                "Producer must stall on item #3 while holding item #0, got ${impl.enteredCount.get()}",
                            )
                        }
                        assertEquals(1024, chunk.size)
                        received.add(seq)
                    }
                }

                assertEquals((0 until 16).toList(), received)
                assertEquals(16, impl.emittedCount.get())
            }
        }
    }

    @Test
    fun mixedSmallAndLargePayloadsReplenishByteCreditsWithoutDeadlock() = runBlocking {
        val impl = CreditStreamServerImpl()
        NetRpcServer.tcp(impl, port = 0).start().use { server ->
            val window = CreditWindow(maxItems = 4, maxBytes = 4096)
            NetRpcLink("127.0.0.1", server.boundPort, creditWindow = window).use { link ->
                val client = CreditStreamService().over(link)
                val sizes = withTimeout(10_000L) {
                    client.mixed(5).toList().map { it.size }
                }
                assertEquals(listOf(100, 4000, 100, 4000, 100, 4000, 100, 4000, 100, 4000), sizes)
            }
        }
    }

    @Test
    fun earlyCancellationUnblocksCreditStalledServerProducer() = runBlocking {
        val impl = CreditStreamServerImpl()
        NetRpcServer.tcp(impl, port = 0).start().use { server ->
            val window = CreditWindow(maxItems = 2, maxBytes = 2048)
            NetRpcLink("127.0.0.1", server.boundPort, creditWindow = window).use { link ->
                val client = CreditStreamService().over(link)
                val firstThree = withTimeout(10_000L) {
                    client.flood(1_000).take(3).toList().map { RffiProtocol.getI32LE(it, 0) }
                }
                assertEquals(listOf(0, 1, 2), firstThree)
                assertTrue(
                    impl.floodCancelled.await(5, TimeUnit.SECONDS),
                    "KIND_CANCEL must unblock credit-stalled server producer promptly",
                )
            }
        }
    }

    @Test
    fun peerOversendingPastGrantedCreditsFailsStreamWithContractDriftAndCancels() = runBlocking {
        val c2sIn = PipedInputStream(65_536)
        val c2sOut = PipedOutputStream(c2sIn)
        val s2cIn = PipedInputStream(65_536)
        val s2cOut = PipedOutputStream(s2cIn)
        val sawCancel = CountDownLatch(1)

        val rogueServer = RffiMultiplexedConnection(
            StreamRffiFrameChannel(c2sIn, s2cOut),
            name = "rogue-credit-srv",
        ) { frame, peer ->
            when (frame.kind) {
                RffiProtocol.KIND_OPEN -> {
                    peer.sendStreamItem(frame.correlationId, ByteArray(512) { 0x42 })
                }
                RffiProtocol.KIND_CANCEL -> sawCancel.countDown()
            }
        }
        val client = RffiMultiplexedConnection(
            StreamRffiFrameChannel(s2cIn, c2sOut),
            name = "credit-cli",
        )
        try {
            val failure = withTimeout(10_000L) {
                assertFailsWith<ContractDrift> {
                    client.openStreamFlow(
                        opId = 99,
                        initialCredits = 2,
                        maxBytes = 256,
                    ).toList()
                }
            }
            assertTrue(failure.message?.isNotEmpty() == true)
            assertTrue(
                sawCancel.await(5, TimeUnit.SECONDS),
                "Client must send KIND_CANCEL when peer violates credit window",
            )
            assertEquals(0, client.inFlightCount)
        } finally {
            client.close()
            rogueServer.close()
        }
    }
}
