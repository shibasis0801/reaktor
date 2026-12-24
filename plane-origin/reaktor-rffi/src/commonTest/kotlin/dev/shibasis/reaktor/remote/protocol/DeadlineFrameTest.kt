package dev.shibasis.reaktor.remote.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DeadlineFrameTest {
    @Test
    fun deadlineIsLittleEndianAndContentNeverAliasesInputOrHeader() {
        val bytes = byteArrayOf(42)
        val frame = RffiFrame.ask(2, 3, bytes, 0x0102030405060708L)
        bytes.fill(0)
        frame.content.fill(0)
        assertContentEquals(byteArrayOf(8, 7, 6, 5, 4, 3, 2, 1, 42), frame.payload)
        assertContentEquals(byteArrayOf(42), frame.content)
        assertEquals(0x0102030405060708L, frame.deadlineMillis)
        assertEquals(RffiProtocol.FLAG_HAS_DEADLINE, frame.header.flags)
        val untimed = RffiFrame.ask(3, 3, frame.content)
        assertNull(untimed.deadlineMillis)
        assertContentEquals(frame.content, untimed.payload)
    }
}
