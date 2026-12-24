package dev.shibasis.reaktor.telemetry.spool

import dev.shibasis.reaktor.telemetry.export.SpanBatchTransport
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileSpoolRestartAndCapacityTest {

    @Test
    fun fileSpoolAndFileDedupSurviveOfflineMultiSegmentRolloverRestartAndCapacityCap() = runTest {
        val root = Files.createTempDirectory("reaktor-spool-restart-cap")
        val segmentsDir = root.resolve("segments")
        val dedupFile = root.resolve("dedup.digests")
        try {
            var now = 10_000L
            var online = false
            val delivered = mutableListOf<String>()
            val downstream = object : SpanBatchTransport {
                override suspend fun send(body: String): Boolean {
                    if (!online) return false
                    delivered += body
                    return true
                }
            }
            val policy = SpoolPolicy(
                maxSegmentBytes = 90L,
                maxTotalBytes = 180L,
                maxAgeMillis = 60_000L,
                initialBackoffMillis = 500L,
                maxBackoffMillis = 4_000L,
            )

            val writer = SpooledTransport(
                downstream = downstream,
                store = FileSpoolStore(segmentsDir, fsyncOnAppend = true),
                policy = policy,
                clockMillis = { now },
                dedupStore = FileDedupStore(dedupFile, fsyncOnWrite = true),
            )
            repeat(5) { idx ->
                assertTrue(writer.send("""{"idx":$idx,"pad":"${"x".repeat(25)}"}"""))
                now += 100L
            }
            assertTrue(writer.status.evictedSegments > 0L, "Oldest segments must evict past maxTotalBytes")
            assertTrue(writer.status.pendingBytes <= policy.maxTotalBytes)
            assertFalse(writer.close(), "Close while offline with spooled frames must return false")

            online = true
            val restartedStore = FileSpoolStore(segmentsDir, fsyncOnAppend = true)
            val restartedDedup = FileDedupStore(dedupFile, fsyncOnWrite = true)
            val recovered = SpooledTransport(
                downstream = downstream,
                store = restartedStore,
                policy = policy,
                clockMillis = { now + 5_000L },
                dedupStore = restartedDedup,
            )
            assertTrue(recovered.flush())
            assertTrue(delivered.isNotEmpty())
            assertEquals(0, restartedStore.listSegmentIds().size)
            val alreadyDelivered = delivered.first()

            val afterSecondRestart = SpooledTransport(
                downstream = downstream,
                store = FileSpoolStore(segmentsDir, fsyncOnAppend = true),
                policy = policy,
                clockMillis = { now + 6_000L },
                dedupStore = FileDedupStore(dedupFile, fsyncOnWrite = true),
            )
            val countBeforeReplay = delivered.size
            assertTrue(afterSecondRestart.send(alreadyDelivered))
            assertEquals(countBeforeReplay, delivered.size, "FileDedupStore must deduplicate across restart")
            assertEquals(1L, afterSecondRestart.status.deduplicatedBatches)
        } finally {
            if (Files.exists(root)) {
                Files.walk(root).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
            }
        }
    }
}
