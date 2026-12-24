package dev.shibasis.reaktor.telemetry

import dev.shibasis.reaktor.telemetry.export.SpanBatchTransport
import dev.shibasis.reaktor.telemetry.spool.FileSpoolStore
import dev.shibasis.reaktor.telemetry.spool.SpoolFraming
import dev.shibasis.reaktor.telemetry.spool.SpooledTransport
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileSpoolCrashRecoveryTest {

    @Test
    fun fileSpoolRecoversCommittedBatchesAcrossProcessRestartWithTornTail() = runTest {
        val dir = Files.createTempDirectory("reaktor-spool-test")
        try {
            val offlineDownstream = object : SpanBatchTransport {
                override suspend fun send(body: String): Boolean = false
            }
            val store1 = FileSpoolStore(dir, fsyncOnAppend = true)
            val writer = SpooledTransport(offlineDownstream, store1)
            writer.send("""{"seq":1}""")
            writer.send("""{"seq":2}""")
            writer.send("""{"seq":3}""")

            val segId = store1.listSegmentIds().single()
            Files.write(
                store1.segmentPath(segId),
                byteArrayOf(0x52, 0x4B, 0x53, 0x50, 0x11, 0x22, 0x33),
                StandardOpenOption.APPEND,
            )

            val received = mutableListOf<String>()
            val onlineDownstream = object : SpanBatchTransport {
                override suspend fun send(body: String): Boolean {
                    received += body
                    return true
                }
            }
            val store2 = FileSpoolStore(dir, fsyncOnAppend = true)
            val reader = SpooledTransport(onlineDownstream, store2)
            assertEquals(7L, reader.status.corruptedTailBytesRecovered)
            assertTrue(reader.flush())
            assertEquals(listOf("""{"seq":1}""", """{"seq":2}""", """{"seq":3}"""), received)
            assertTrue(store2.listSegmentIds().isEmpty())
        } finally {
            deleteTemporaryTree(dir)
        }
    }

    @Test
    fun aCompactionRenamesASyncedCopyOverTheSegmentAndACopyACrashLeftBehindIsDiscarded() = runTest {
        val dir = Files.createTempDirectory("reaktor-spool-compaction")
        try {
            var deliverable = 0
            val received = mutableListOf<String>()
            val downstream = object : SpanBatchTransport {
                override suspend fun send(body: String): Boolean {
                    if (deliverable == 0) return false
                    deliverable--
                    received += body
                    return true
                }
            }
            val batches = (1..3).map { """{"seq":$it}""" }
            val store = FileSpoolStore(dir, fsyncOnAppend = true)
            val writer = SpooledTransport(downstream, store, clockMillis = { 1_000L })
            batches.forEach { assertTrue(writer.send(it)) }
            val segmentId = store.listSegmentIds().single()
            val segmentName = store.segmentPath(segmentId).fileName.toString()

            deliverable = 1
            assertEquals(1, writer.drain(force = true).delivered)

            assertEquals(listOf(segmentName), dir.toFile().list()?.toList())
            val compacted = SpoolFraming.decodeAll(store.read(segmentId))
            assertEquals(batches.drop(1), compacted.frames.map { it.body })
            assertEquals(0, compacted.corruptedTailBytes)

            val orphan = dir.resolve("$segmentName.partial")
            Files.write(orphan, byteArrayOf(0x52, 0x4B, 0x53, 0x50, 0x00))
            val reopened = FileSpoolStore(dir, fsyncOnAppend = true)
            assertFalse(Files.exists(orphan), "a copy the rename never published is not a segment")
            assertEquals(listOf(segmentId), reopened.listSegmentIds())

            deliverable = Int.MAX_VALUE
            assertTrue(SpooledTransport(downstream, reopened, clockMillis = { 1_000L }).flush())
            assertEquals(batches, received)
            assertTrue(reopened.listSegmentIds().isEmpty())
        } finally {
            deleteTemporaryTree(dir)
        }
    }

    @Test
    fun replaceLeavesExactlyTheNewBytesOrNoSegmentAndNeverATemporaryFile() {
        val dir = Files.createTempDirectory("reaktor-spool-replace")
        try {
            val store = FileSpoolStore(dir, fsyncOnAppend = true)
            store.append(7L, byteArrayOf(1, 2, 3))

            store.replace(7L, byteArrayOf(9, 8))
            assertContentEquals(byteArrayOf(9, 8), store.read(7L))
            assertEquals(listOf(store.segmentPath(7L).fileName.toString()), dir.toFile().list()?.toList())

            store.replace(7L, ByteArray(0))
            assertTrue(store.listSegmentIds().isEmpty())
            assertEquals(emptyList(), dir.toFile().list()?.toList())
        } finally {
            deleteTemporaryTree(dir)
        }
    }

    private fun deleteTemporaryTree(root: Path) {
        if (Files.exists(root)) {
            Files.walk(root).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }
}
