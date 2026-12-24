package dev.shibasis.reaktor.struct.memory.bounds

import dev.shibasis.reaktor.struct.memory.AndroidMappedBlock
import dev.shibasis.reaktor.struct.memory.DirectBlockView
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.wire.BlockBuilder
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DirectBlockLifetimeTest {
    @Test
    fun directSliceRejectsOverflowBeforeNativeDispatch() {
        val buffer = ByteBuffer.allocateDirect(40)
        buffer.position(8)
        buffer.limit(32)
        val view = DirectBlockView(buffer)
        buffer.clear()
        assertEquals(24, view.byteSize())
        view.setI32(0, 1)
        assertEquals(1, buffer.get(8).toInt())
        assertEquals(1, view.getI32(0))
        assertFailsWith<IllegalArgumentException> { view.countStr16Eq(0, Int.MAX_VALUE, 16, 0, 0, 0) }
        assertFailsWith<IllegalArgumentException> { view.readBytes(Int.MAX_VALUE, 2) }
        assertFailsWith<IllegalArgumentException> { view.readBytes(-1, 0) }
        view.setI32(0, 20)
        view.setI32(12, -1)
        assertFailsWith<IllegalArgumentException> { view.readStr16(0) }
    }

    @Test
    fun closingAMappingInvalidatesCapturedViewsAndStopsConcurrentReads() {
        val builder = BlockBuilder()
        builder.writeShapeTable()
        val (_, ref) = builder.allocArray(3, 4, 4)
        builder.setRootArray(SlotKind.I32, 0, ref)
        val file = File.createTempFile("struct-lifetime", ".bin")
        try {
            file.writeBytes(builder.finish())
            AndroidMappedBlock.openReadOnly(file).use { owner ->
                val view = owner.view
                val ready = CountDownLatch(1)
                val failure = AtomicReference<Throwable>()
                val reader = thread(isDaemon = true) {
                    try {
                        val expected = view.getI64(0)
                        ready.countDown()
                        while (!Thread.currentThread().isInterrupted) check(view.getI64(0) == expected)
                    } catch (error: Throwable) {
                        failure.set(error)
                    }
                }
                try {
                    assertTrue(ready.await(2, TimeUnit.SECONDS))
                    owner.close()
                    owner.close()
                    reader.join(2000)
                    assertFalse(reader.isAlive)
                    assertIs<IllegalStateException>(failure.get())
                    assertFailsWith<IllegalStateException> { view.getI64(0) }
                    assertFailsWith<IllegalStateException> { view.readBytes(0, 0) }
                } finally {
                    reader.interrupt()
                    reader.join(2000)
                }
            }
        } finally {
            file.delete()
        }
    }
}
