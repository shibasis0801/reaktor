package dev.shibasis.reaktor.performance

import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import javax.management.NotificationEmitter
import javax.management.NotificationListener
import javax.management.openmbean.CompositeData
import kotlin.math.roundToLong

/**
 * Low-overhead JVM memory and GC sampler separating managed heap from direct/non-heap off-heap
 * memory and `mmap`-backed regions (`SharedBlock`, `RffiShmRing`), while capturing bounded GC
 * pause distributions via JMX notifications when `jdk.management` is present.
 *
 * Implements [AutoCloseable] so hosts can bind it to a `Graph.own(...)` or service scope.
 */
class JvmMemorySampler(
    private val maxPauseSamples: Int = 512,
) : AutoCloseable {
    init {
        require(maxPauseSamples > 0) { "maxPauseSamples must be positive" }
    }

    private val lock = Any()
    private val pauses = DoubleArray(maxPauseSamples)
    private var pauseWriteIdx = 0
    private var pauseCount = 0
    private var listenerRegistered = false
    private val registeredEmitters = mutableListOf<NotificationEmitter>()
    private var lastAllocatedBytes: Long? = null
    private var lastSampleNanos: Long = 0L

    private val gcListener = NotificationListener { notification, _ ->
        val durationMs = extractGcPauseDurationMs(notification.type, notification.userData) ?: return@NotificationListener
        recordObservedPause(durationMs)
    }

    fun start(): JvmMemorySampler {
        synchronized(lock) {
            if (listenerRegistered) return this
            for (bean in ManagementFactory.getGarbageCollectorMXBeans()) {
                val emitter = bean as? NotificationEmitter ?: continue
                runCatching {
                    emitter.addNotificationListener(gcListener, null, null)
                    registeredEmitters += emitter
                }
            }
            listenerRegistered = true
        }
        return this
    }

    fun sample(
        structLiveBytes: Long? = null,
        structCapacityBytes: Long? = null,
    ): ReaktorMemoryVitals {
        val memoryBean = ManagementFactory.getMemoryMXBean()
        val heap = memoryBean.heapMemoryUsage
        val nonHeapUsed = memoryBean.nonHeapMemoryUsage.used.coerceAtLeast(0L)

        var directBytes = 0L
        var mappedBytes = 0L
        for (pool in ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java)) {
            val used = pool.memoryUsed.coerceAtLeast(0L)
            when {
                pool.name == "direct" -> directBytes += used
                pool.name.startsWith("mapped") -> mappedBytes += used
            }
        }

        val gcBeans = ManagementFactory.getGarbageCollectorMXBeans()
        val totalGcCount = gcBeans.map { it.collectionCount }.filter { it >= 0 }.sum()
        val totalGcTimeMs = gcBeans.map { it.collectionTime }.filter { it >= 0 }.sum().toDouble()

        val pauseStats = synchronized(lock) {
            if (pauseCount == 0) {
                null
            } else {
                val copy = DoubleArray(pauseCount)
                for (i in 0 until pauseCount) copy[i] = pauses[i]
                copy.sort()
                val p95 = copy[((copy.size - 1) * 0.95).roundToLong().toInt().coerceIn(0, copy.lastIndex)]
                val p99 = copy[((copy.size - 1) * 0.99).roundToLong().toInt().coerceIn(0, copy.lastIndex)]
                Triple(p95.round1(), p99.round1(), copy.last().round1())
            }
        }

        val allocRate = sampleAllocationRateBytesPerSec()

        return ReaktorMemoryVitals(
            usedBytes = heap.used.coerceAtLeast(0L),
            totalBytes = heap.committed.coerceAtLeast(0L),
            maxBytes = heap.max.takeIf { it > 0L },
            offHeapUsedBytes = directBytes + nonHeapUsed,
            mappedBytes = mappedBytes,
            rssBytes = readLinuxRssBytes(),
            gcPauseCount = totalGcCount,
            gcPauseTotalMs = totalGcTimeMs.round1(),
            gcPauseP95Ms = pauseStats?.first,
            gcPauseP99Ms = pauseStats?.second,
            gcPauseMaxMs = pauseStats?.third,
            allocationRateBytesPerSec = allocRate?.round1(),
            structLiveBytes = structLiveBytes,
            structCapacityBytes = structCapacityBytes,
        )
    }

    override fun close() {
        synchronized(lock) {
            for (emitter in registeredEmitters) {
                runCatching { emitter.removeNotificationListener(gcListener) }
            }
            registeredEmitters.clear()
            listenerRegistered = false
        }
    }

    internal fun recordObservedPause(durationMs: Double) {
        if (durationMs < 0.0) return
        synchronized(lock) {
            pauses[pauseWriteIdx] = durationMs
            pauseWriteIdx = (pauseWriteIdx + 1) % maxPauseSamples
            if (pauseCount < maxPauseSamples) pauseCount++
        }
    }

    private fun sampleAllocationRateBytesPerSec(): Double? {
        val now = System.nanoTime()
        val totalAllocated = readTotalThreadAllocatedBytes() ?: return null
        synchronized(lock) {
            val prevBytes = lastAllocatedBytes
            val prevNanos = lastSampleNanos
            lastAllocatedBytes = totalAllocated
            lastSampleNanos = now
            if (prevBytes == null || now <= prevNanos) return null
            val deltaBytes = totalAllocated - prevBytes
            if (deltaBytes < 0L) return null
            val elapsedSec = (now - prevNanos) / 1_000_000_000.0
            if (elapsedSec <= 0.0) return null
            return deltaBytes / elapsedSec
        }
    }

    private fun Double.round1(): Double = (this * 10.0).roundToLong() / 10.0

    companion object {
        private fun extractGcPauseDurationMs(type: String?, userData: Any?): Double? {
            if (type != "com.sun.management.gc.notification") return null
            val composite = userData as? CompositeData ?: return null
            return runCatching {
                val gcInfo = composite.get("gcInfo") as? CompositeData ?: return@runCatching null
                val duration = gcInfo.get("duration") as? Number ?: return@runCatching null
                duration.toDouble().takeIf { it >= 0.0 }
            }.getOrNull()
        }

        private fun readTotalThreadAllocatedBytes(): Long? = runCatching {
            val bean = ManagementFactory.getThreadMXBean()
            val sunBean = bean as? com.sun.management.ThreadMXBean ?: return@runCatching null
            if (!sunBean.isThreadAllocatedMemorySupported || !sunBean.isThreadAllocatedMemoryEnabled) return@runCatching null
            val ids = bean.allThreadIds
            if (ids.isEmpty()) return@runCatching 0L
            sunBean.getThreadAllocatedBytes(ids).filter { it >= 0L }.sum()
        }.getOrNull()

        private fun readLinuxRssBytes(): Long? {
            val statm = Path.of("/proc/self/statm")
            if (!Files.isReadable(statm)) return null
            return runCatching {
                val parts = Files.readString(statm).trim().split(' ')
                if (parts.size < 2) return@runCatching null
                val residentPages = parts[1].toLong()
                residentPages * 4096L
            }.getOrNull()
        }
    }
}
