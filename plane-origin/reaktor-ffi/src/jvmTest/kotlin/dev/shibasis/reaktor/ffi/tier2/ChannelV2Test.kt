package dev.shibasis.reaktor.ffi.tier2

import dev.shibasis.reaktor.ffi.protocol.RffiProtocol
import dev.shibasis.reaktor.ffi.retirement.loadTestRuntime
import dev.shibasis.reaktor.ffi.tier2.ring.atomicInt
import dev.shibasis.reaktor.ffi.tier2.ring.wide
import dev.shibasis.reaktor.ffi.tier2.ring.word
import dev.shibasis.reaktor.service.contract.OutcomeUnknown
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ChannelV2Test {
    @Test
    fun mappingIsAnonymousAndRolesAreExclusiveUntilRelease() {
        ShmRingRegion.createAnonymous(16, 65536).use { client ->
            assertFalse(Files.exists(client.path))
            assertEquals(0x32485352, client.seg.get(word, 0))
            assertEquals(2, client.seg.get(word, 4))
            assertEquals(768L, client.ringReqOff)
            val wrong = client.identity.apply { this[0] = this[0].inc() }
            assertFailsWith<IllegalArgumentException> { client.attachAnonymous(wrong) }
            client.attachAnonymous(client.identity).use { peer ->
                assertEquals(0, peer.serveOnce { _, _, _, _, _ -> error("Empty ring") })
                assertEquals(-RffiProtocol.ERR_BACKPRESSURED, client.serveOnce { _, _, _, _, _ -> 0 })
                val (cancelled, view) = client.loanRequestSlice(1)
                assertEquals(-RffiProtocol.ERR_BACKPRESSURED, peer.echo(5))
                client.release(cancelled)
                assertFalse(view.scope().isAlive)
            }
            assertEquals(0, client.serveOnce { _, _, _, _, _ -> error("Empty ring") })
        }
    }

    @Test
    fun creatorClosePreservesAReplacementAtTheSameName() {
        val name = "shm_replace_${System.nanoTime()}"
        val original = ShmRingRegion.create(name, 16, 65536)
        val moved = original.path.resolveSibling(name + "_moved")
        try {
            Files.move(original.path, moved)
            ShmRingRegion.create(name, 16, 65536).use { replacement ->
                assertFailsWith<IllegalArgumentException> { ShmRingRegion.attach(name, original.identity).close() }
                original.close()
                ShmRingRegion.attach(name, replacement.identity).use {
                    assertContentEquals(replacement.identity, it.identity)
                }
            }
        } finally {
            original.close()
            Files.deleteIfExists(moved)
        }
    }

    @Test
    fun concurrentCallersSkipZeroAtWrapAndNeverCrossAnswers() = paired { client, server ->
        atomicInt.setRelease(client.seg, 44L, -1)
        serving(server) {
            Executors.newFixedThreadPool(4).use { executor ->
                val tasks = (1..64).map { value ->
                    executor.submit<Int> { client.echo(value) }
                }
                tasks.forEachIndexed { index, result -> assertEquals(index + 1, result.get(5, TimeUnit.SECONDS)) }
            }
        }
        assertEquals(64, client.seg.get(word, 44L))
        assertEquals(64L, client.seg.get(wide, 256L))
        assertEquals(64L, client.seg.get(wide, 320L))
        assertEquals(64L, client.seg.get(wide, 576L))
    }

    @Test
    fun generationsPinOnlyTheBorrowedResponseAndRevokeViews() = paired { client, server ->
        serving(server) {
            val (old, _) = client.loanRequestSlice(1)
            client.release(old)
            val (token, writable) = client.loanRequestSlice(1)
            assertTrue(token != old)
            writable.set(ValueLayout.JAVA_BYTE, 0L, 73)
            assertFailsWith<IllegalArgumentException> { client.submitAndBorrow(1, old, 1) }
            assertFailsWith<IllegalArgumentException> { client.submitAndBorrow(1, token, 2) }
            val answer = client.submitAndBorrow(1, token, 1, 0, 2.seconds)
            assertFalse(writable.scope().isAlive)
            assertTrue(answer.isReadOnly)
            assertEquals(73, answer.get(ValueLayout.JAVA_BYTE, 0L).toInt())
            assertEquals(0L, client.seg.get(wide, 576L))
            assertEquals(-RffiProtocol.ERR_BACKPRESSURED, client.echo(6))
            client.release(token)
            assertEquals(1L, client.seg.get(wide, 576L))
            assertFalse(answer.scope().isAlive)
            assertFailsWith<IllegalStateException> { answer.get(ValueLayout.JAVA_BYTE, 0L) }
            assertFailsWith<IllegalArgumentException> { client.release(token) }
            assertEquals(6, client.echo(6))
        }
    }

    @Test
    fun expiredWorkAndLateCompletionsCannotAnswerTheNextCaller() = paired { client, server ->
        assertEquals(-RffiProtocol.ERR_DEADLINE_PRE_SEND, client.echo(1, Duration.ZERO))
        assertEquals(0L, client.seg.get(wide, 256L))
        assertEquals(-RffiProtocol.ERR_TIMEOUT, client.echo(2, 20.milliseconds))
        assertEquals(1, server.serveOnce { _, _, _, _, _ -> error("Expired request was dispatched") })
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        Executors.newFixedThreadPool(2).use { executor ->
            val late = executor.submit<Int> {
                server.timeout = 2.seconds
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (server.serveOnce { _, input, _, output, _ ->
                        entered.countDown()
                        check(finish.await(3, TimeUnit.SECONDS))
                        output.copyFrom(input)
                        1
                    } == 0
                ) {
                    check(until - System.nanoTime() > 0L) { "Request was never published" }
                    server.waitForRequest()
                }
                1
            }
            try {
                val pending = executor.submit<Int> { client.echo(3, 250.milliseconds) }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                assertEquals(-RffiProtocol.ERR_TIMEOUT, pending.get(2, TimeUnit.SECONDS))
            } finally {
                finish.countDown()
            }
            assertEquals(1, late.get(2, TimeUnit.SECONDS))
        }
        assertEquals(0L, client.seg.get(wide, 512L))
        serving(server) { assertEquals(4, client.echo(4)) }
    }

    @Test
    fun anExpiredAnswerCannotWinAfterCallIdReuse() = paired { client, server ->
        val slot = client.ringRespOff
        client.seg.set(word, slot, 1)
        client.seg.set(word, slot + 4L, RffiProtocol.OK)
        client.seg.set(word, slot + 8L, RffiProtocol.KIND_ANSWER)
        client.seg.set(word, slot + 12L, 1)
        client.seg.set(wide, slot + 16L, 1L shl 32)
        client.seg.set(wide, slot + 24L, 1L)
        client.seg.set(ValueLayout.JAVA_BYTE, client.respArenaOff, 52)
        client.seg.set(wide, 520L, 8L)
        client.seg.set(wide, 512L, 1L)
        serving(server) { assertEquals(81, client.echo(81)) }
        assertEquals(2L, client.seg.get(wide, 576L))
    }

    @Test
    fun nativeAnonymousMappingAndBoundedGrowthAreScopedToOneCall() {
        val library = System.getProperty("rffi.native.lib") ?: System.getenv("RFFI_NATIVE_LIB") ?: return
        loadTestRuntime(Path.of(library)).use { runtime ->
            val count = AtomicInteger()
            val expected = ByteArray(131073) { it.toByte() }
            assertEquals(RffiProtocol.OK, runtime.registerUpcall(91) {
                count.incrementAndGet()
                expected
            })
            fun grow(limit: Int) = runtime.callSyncAlloc(91, ByteArray(0), 0, 0, 0, limit, "grow")
            assertContentEquals(expected, grow(expected.size))
            assertFailsWith<OutcomeUnknown> { grow(expected.size - 1) }
            assertEquals(2, count.get())
            val view = runtime.withAnonymousShm(16, 65536) { fd, client ->
                val wrong = client.identity.apply { this[0] = this[0].inc() }
                assertFailsWith<IllegalStateException> { runtime.withAttachedShm(fd, wrong) { fail("Attached") } }
                runtime.withAttachedShm(fd, client.identity) { server ->
                    serving(server) { assertEquals(79, client.echo(79)) }
                }
                client.seg
            }
            assertFalse(view.scope().isAlive)
        }
    }

    private fun ShmRingRegion.echo(value: Int, budget: Duration = 2.seconds): Int {
        val output = ByteArray(1)
        val result = callRaw(1, byteArrayOf(value.toByte()), 0, 1, output, 0, 1, 0, budget)
        return if (result == 1) output[0].toInt() else result
    }

    private fun paired(body: (ShmRingRegion, ShmRingRegion) -> Unit) {
        ShmRingRegion.createAnonymous(16, 65536).use { client ->
            client.attachAnonymous(client.identity).use { server -> body(client, server) }
        }
    }

    private fun serving(server: ShmRingRegion, body: () -> Unit) {
        val stop = AtomicBoolean()
        Executors.newSingleThreadExecutor().use { executor ->
            val worker = executor.submit {
                while (!stop.get()) {
                    val served = server.serveOnce(0) { _, input, length, output, _ ->
                        MemorySegment.copy(input, 0, output, 0, length.toLong())
                        length
                    }
                    check(served >= 0)
                    if (served == 0) server.waitForRequest()
                }
            }
            try {
                body()
            } finally {
                stop.set(true)
                worker.get(3, TimeUnit.SECONDS)
            }
        }
    }
}
