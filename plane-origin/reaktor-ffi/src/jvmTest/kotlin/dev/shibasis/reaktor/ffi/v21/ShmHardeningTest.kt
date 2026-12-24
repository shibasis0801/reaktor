package dev.shibasis.reaktor.ffi.v21

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.tier2.ShmIpcServiceDaemon
import dev.shibasis.reaktor.ffi.tier2.ShmRingRegion
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.RawBytesBinaryCodec
import dev.shibasis.reaktor.service.contract.Service
import dev.shibasis.reaktor.service.contract.Wire
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Comparator
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ShmHardeningTest {
    @Test
    fun aRingFileIsCreatedPrivatelyAndNeverReusedOrFollowed() {
        val name = "shm_private_${System.nanoTime()}"
        ShmRingRegion.create(name).use { region ->
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(region.path)))
            assertFailsWith<FileAlreadyExistsException> { ShmRingRegion.create(name) }
            val root = Files.createTempDirectory("rffi-link-")
            try {
                val link = root.resolve("link.bin")
                Files.createSymbolicLink(link, region.path)
                assertFailsWith<FileAlreadyExistsException> { ShmRingRegion.create(link.toString()) }
                assertFailsWith<IllegalArgumentException> { ShmRingRegion.attach(link.toString()) }
            } finally {
                Files.walk(root).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
            }
            Files.setPosixFilePermissions(region.path, PosixFilePermissions.fromString("rw-r-----"))
            assertFailsWith<IllegalArgumentException> { ShmRingRegion.attach(name) }
            Files.setPosixFilePermissions(region.path, PosixFilePermissions.fromString("rw-------"))
            ShmRingRegion.attach(name).use { assertEquals(region.ringEntries, it.ringEntries) }
        }
    }

    @Test
    fun anUnansweredCallTimesOutCleanlyAndItsLateAnswerIsSkipped() {
        val name = "shm_timeout_${System.nanoTime()}"
        ShmRingRegion.create(name, ringEntriesPow2 = 16).use { client ->
            val request = ByteArray(64) { (it * 3).toByte() }
            val response = ByteArray(64)
            fun call(timeout: Duration) =
                client.callRaw(
                    7, request, 0, request.size, response, 0, response.size, spinIters = 16, timeout = timeout,
                )
            repeat(client.ringEntries) { assertEquals(-RffiProtocol.ERR_TIMEOUT, call(20.milliseconds)) }
            assertEquals(-RffiProtocol.ERR_DEADLINE_PRE_SEND, call(20.milliseconds))
            ShmRingRegion.attach(name).use { server ->
                serving(server, { _, input, length, output, _ ->
                    MemorySegment.copy(input, 0L, output, 0L, length.toLong())
                    length
                }) {
                    assertEquals(request.size, call(10.seconds))
                    assertContentEquals(request, response)
                }
            }
        }
    }

    @Test
    fun aFailingHandlerAnswersWithAnErrorAndOnlyEverReadsAPrivateCopy() {
        val name = "shm_failing_${System.nanoTime()}"
        ShmRingRegion.create(name, ringEntriesPow2 = 16).use { client ->
            val seen = mutableListOf<String>()
            ShmRingRegion.attach(name).use { server ->
                serving(server, { op, input, _, output, _ ->
                    when (op) {
                        1 -> error("the handler failed")

                        2 -> output.set(ValueLayout.JAVA_BYTE, output.byteSize(), 0.toByte())

                        else -> {
                            client.seg.asSlice(client.reqArenaOff, client.arenaHalfBytes.toLong()).fill(0x7F)
                            assertFalse(input.isNative)
                            seen += input.toArray(ValueLayout.JAVA_BYTE).decodeToString()
                        }
                    }
                    0
                }) {
                    val hello = "hello".encodeToByteArray()
                    val response = ByteArray(16)
                    assertEquals(-RffiProtocol.ERR_REJECTED, client.callRaw(1, hello, 0, hello.size, response, 0, 16))
                    val tooSmall = client.callRaw(2, hello, 0, hello.size, response, 0, 16)
                    assertEquals(-RffiProtocol.ERR_BUFFER_TOO_SMALL, tooSmall)
                    assertEquals(0, client.callRaw(3, hello, 0, hello.size, response, 0, 16))
                }
            }
            assertEquals(listOf("hello"), seen)
        }
    }

    @Test
    fun theDaemonSurvivesAFailingCallAndAnAnswerLargerThanItsRoom() {
        val name = "shm_daemon_${System.nanoTime()}"
        val contract = FlakyServer()
        ShmIpcServiceDaemon(ShmRingRegion.create(name, 64, 2 * 1024 * 1024), contract).apply { start() }.use {
            ShmRingRegion.attach(name).use { client ->
                fun call(op: Int, body: ByteArray, room: ByteArray) =
                    client.callRaw(op, body, 0, body.size, room, 0, room.size, timeout = 10.seconds)
                val body = "ping".encodeToByteArray()
                val room = ByteArray(64)
                assertEquals(-RffiProtocol.ERR_REJECTED, call(contract.fail.opId.toInt(), body, room))
                assertEquals(-RffiProtocol.ERR_BUFFER_TOO_SMALL, call(contract.grow.opId.toInt(), body, room))
                assertEquals(body.size, call(contract.echo.opId.toInt(), body, room))
                assertContentEquals(body, room.copyOf(body.size))
            }
        }
    }

    private fun serving(
        server: ShmRingRegion,
        handler: (Int, MemorySegment, Int, MemorySegment, Int) -> Int,
        body: () -> Unit,
    ) {
        val stop = AtomicBoolean(false)
        val worker = thread(isDaemon = true) {
            while (!stop.get()) server.serveOnce(spinIters = 64, handler)
        }
        try {
            body()
        } finally {
            stop.set(true)
            worker.join()
        }
    }

    private open class Flaky : Service("rffi.shm.flaky") {
        override val wire: Wire get() = Wire.Binary
        open val echo by binaryCall(RawBytesBinaryCodec, RawBytesBinaryCodec, effect = Effect.ReadOnly)
        open val fail by binaryCall(RawBytesBinaryCodec, RawBytesBinaryCodec, effect = Effect.ReadOnly)
        open val grow by binaryCall(RawBytesBinaryCodec, RawBytesBinaryCodec, effect = Effect.ReadOnly)
    }

    private class FlakyServer : Flaky() {
        override val echo = super.echo.handleSync { it }
        override val fail = super.fail.handleSync { error("the service failed") }
        override val grow = super.grow.handleSync { ByteArray(2 * 1024 * 1024) }
    }
}
