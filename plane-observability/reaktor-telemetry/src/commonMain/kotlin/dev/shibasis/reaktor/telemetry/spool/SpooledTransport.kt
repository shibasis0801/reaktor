package dev.shibasis.reaktor.telemetry.spool

import dev.shibasis.reaktor.telemetry.export.ExportReadiness
import dev.shibasis.reaktor.telemetry.export.ReadinessReporting
import dev.shibasis.reaktor.telemetry.export.SpanBatchTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

data class SpoolPolicy(
    val maxSegmentBytes: Long = 1L * 1024 * 1024,
    val maxTotalBytes: Long = 16L * 1024 * 1024,
    val maxAgeMillis: Long = 24L * 60 * 60 * 1000,
    val initialBackoffMillis: Long = 1_000L,
    val maxBackoffMillis: Long = 5L * 60 * 1000,
    val maxDedupEntries: Int = 4_096,
) {
    init {
        require(maxSegmentBytes > 0) { "maxSegmentBytes must be positive" }
        require(maxTotalBytes >= maxSegmentBytes) { "maxTotalBytes must be >= maxSegmentBytes" }
        require(maxAgeMillis > 0) { "maxAgeMillis must be positive" }
        require(initialBackoffMillis > 0) { "initialBackoffMillis must be positive" }
        require(maxBackoffMillis >= initialBackoffMillis) { "maxBackoffMillis must be >= initialBackoffMillis" }
        require(maxDedupEntries > 0) { "maxDedupEntries must be positive" }
    }
}

data class SpoolStatus(
    val deliveredBatches: Long,
    val spooledBatches: Long,
    val deduplicatedBatches: Long,
    val expiredBatches: Long,
    val evictedSegments: Long,
    val corruptedTailBytesRecovered: Long,
    val pendingSegments: Int,
    val currentBackoffMillis: Long,
    val nextAttemptAtMillis: Long,
    val oversizedBatches: Long = 0L,
    val pendingBytes: Long = 0L,
    val withheldBatches: Long = 0L,
    val readiness: ExportReadiness = ExportReadiness.Ready,
)

data class DrainResult(
    val delivered: Int,
    val expired: Int,
    val deduplicated: Int,
    val remainingSegments: Int,
    val backedOff: Boolean,
    val withheld: Boolean = false,
)

/**
 * Durable [SpanBatchTransport] wrapper using append-only length+CRC32C framed segments,
 * size and age caps, exponential backoff capped at 5 minutes, readiness-aware withholding,
 * and batch-digest deduplication (optionally persisted across restarts via [dedupStore]).
 * A batch whose frame could never fit a segment or the spool is refused before it is written, and a
 * compaction replaces a segment atomically, so a crash mid-drain never loses frames still owed.
 */
class SpooledTransport(
    private val downstream: SpanBatchTransport,
    private val store: SpoolSegmentStore,
    private val policy: SpoolPolicy = SpoolPolicy(),
    private val clockMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val dedupStore: SpoolDedupStore? = null,
) : SpanBatchTransport, ReadinessReporting {
    private val lock = Mutex()
    private val deliveredDigests = LinkedHashSet<String>()
    private val pendingDigests = LinkedHashSet<String>()
    private var activeSegmentId: Long = 1L
    private var deliveredBatches: Long = 0L
    private var spooledBatches: Long = 0L
    private var deduplicatedBatches: Long = 0L
    private var expiredBatches: Long = 0L
    private var evictedSegments: Long = 0L
    private var corruptedTailBytesRecovered: Long = 0L
    private var oversizedBatches: Long = 0L
    private var withheldBatches: Long = 0L
    private var currentBackoffMillis: Long = 0L
    private var nextAttemptAtMillis: Long = 0L

    init {
        dedupStore?.readDigests()?.takeLast(policy.maxDedupEntries)?.forEach(::rememberDelivered)
        recoverExistingSegments()
        enforceTotalSizeCap()
    }

    override val readiness: ExportReadiness
        get() = (downstream as? ReadinessReporting)?.readiness ?: ExportReadiness.Ready

    override val unavailableReason: String?
        get() = when (val current = readiness) {
            is ExportReadiness.NotConfigured -> current.reason
            ExportReadiness.Ready -> downstream.unavailableReason
        }

    val status: SpoolStatus
        get() {
            val ids = store.listSegmentIds()
            return SpoolStatus(
                deliveredBatches = deliveredBatches,
                spooledBatches = spooledBatches,
                deduplicatedBatches = deduplicatedBatches,
                expiredBatches = expiredBatches,
                evictedSegments = evictedSegments,
                corruptedTailBytesRecovered = corruptedTailBytesRecovered,
                pendingSegments = ids.size,
                currentBackoffMillis = currentBackoffMillis,
                nextAttemptAtMillis = nextAttemptAtMillis,
                oversizedBatches = oversizedBatches,
                pendingBytes = ids.sumOf(store::segmentSize),
                withheldBatches = withheldBatches,
                readiness = readiness,
            )
        }

    override suspend fun send(body: String): Boolean = lock.withLock {
        val now = clockMillis()
        val digest = BatchDigest.of(body)
        if (digest in deliveredDigests || digest in pendingDigests) {
            deduplicatedBatches++
            return@withLock true
        }
        val payload = body.encodeToByteArray()
        if (!SpoolFraming.fits(payload.size, minOf(policy.maxSegmentBytes, policy.maxTotalBytes))) {
            oversizedBatches++
            return@withLock false
        }
        appendFrame(SpoolFraming.encode(now, payload), digest)
        enforceTotalSizeCap()
        if (readiness is ExportReadiness.NotConfigured) {
            withheldBatches++
            return@withLock true
        }
        if (now >= nextAttemptAtMillis) drainLocked(now, force = false)
        true
    }

    suspend fun drain(force: Boolean = false): DrainResult = lock.withLock {
        drainLocked(clockMillis(), force)
    }

    override suspend fun flush(): Boolean = lock.withLock {
        val result = drainLocked(clockMillis(), force = true)
        val downstreamFlushed = try {
            downstream.flush()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        result.remainingSegments == 0 && downstreamFlushed
    }

    override suspend fun close(): Boolean = lock.withLock {
        val drained = drainLocked(clockMillis(), force = true)
        val downstreamClosed = try {
            downstream.close()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        drained.remainingSegments == 0 && downstreamClosed
    }

    private fun recoverExistingSegments() {
        val ids = store.listSegmentIds()
        if (ids.isEmpty()) return
        activeSegmentId = ids.last()
        for (segmentId in ids) {
            val decoded = SpoolFraming.decodeAll(store.read(segmentId))
            if (decoded.corruptedTailBytes > 0) {
                corruptedTailBytesRecovered += decoded.corruptedTailBytes
                store.truncate(segmentId, decoded.validByteLength.toLong())
            }
            if (decoded.frames.isEmpty()) {
                store.delete(segmentId)
            } else {
                decoded.frames.forEach { rememberPending(it.digest) }
            }
        }
    }

    private fun appendFrame(encoded: ByteArray, digest: String) {
        val currentSize = store.segmentSize(activeSegmentId)
        if (currentSize > 0L && currentSize + encoded.size > policy.maxSegmentBytes) {
            activeSegmentId++
        }
        store.append(activeSegmentId, encoded)
        rememberPending(digest)
        spooledBatches++
    }

    private fun enforceTotalSizeCap() {
        val ids = store.listSegmentIds().toMutableList()
        var total = ids.sumOf(store::segmentSize)
        while (total > policy.maxTotalBytes && ids.size > 1) {
            val oldest = ids.removeAt(0)
            SpoolFraming.decodeAll(store.read(oldest)).frames.forEach { pendingDigests.remove(it.digest) }
            total -= store.segmentSize(oldest)
            store.delete(oldest)
            evictedSegments++
        }
        if (total > policy.maxTotalBytes && ids.size == 1) {
            trimSingleSegment(ids.single())
        }
    }

    private fun trimSingleSegment(segmentId: Long) {
        val frames = SpoolFraming.decodeAll(store.read(segmentId)).frames.toMutableList()
        while (frames.isNotEmpty() && encodedTotalBytes(frames) > policy.maxTotalBytes) {
            pendingDigests.remove(frames.removeAt(0).digest)
        }
        rewriteSegment(segmentId, frames)
        evictedSegments++
    }

    private fun encodedTotalBytes(frames: List<SpooledFrame>): Long =
        frames.sumOf { SpoolFraming.encode(it.timestampMillis, it.body).size.toLong() }

    private suspend fun drainLocked(nowMillis: Long, force: Boolean): DrainResult {
        if (readiness is ExportReadiness.NotConfigured) {
            val expired = pruneExpiredSegments(nowMillis)
            return DrainResult(0, expired, 0, store.listSegmentIds().size, backedOff = false, withheld = true)
        }
        if (!force && nowMillis < nextAttemptAtMillis) {
            return DrainResult(0, 0, 0, store.listSegmentIds().size, backedOff = true)
        }
        var delivered = 0
        var expired = 0
        var deduplicated = 0
        for (segmentId in store.listSegmentIds()) {
            val outcome = drainSegment(segmentId, nowMillis)
            delivered += outcome.delivered
            expired += outcome.expired
            deduplicated += outcome.deduplicated
            if (outcome.failed) {
                if (delivered > 0) persistDeliveredDigests()
                recordFailureBackoff(nowMillis)
                return DrainResult(delivered, expired, deduplicated, store.listSegmentIds().size, backedOff = true)
            }
        }
        if (delivered > 0) persistDeliveredDigests()
        return DrainResult(delivered, expired, deduplicated, store.listSegmentIds().size, backedOff = false)
    }

    private fun pruneExpiredSegments(nowMillis: Long): Int {
        var expired = 0
        for (segmentId in store.listSegmentIds()) {
            val decoded = decodeAndHealSegment(segmentId)
            val kept = mutableListOf<SpooledFrame>()
            for (frame in decoded.frames) {
                if (nowMillis - frame.timestampMillis > policy.maxAgeMillis) {
                    expiredBatches++
                    expired++
                    pendingDigests.remove(frame.digest)
                } else {
                    kept += frame
                }
            }
            if (kept.size != decoded.frames.size) rewriteSegment(segmentId, kept)
        }
        return expired
    }

    private suspend fun drainSegment(segmentId: Long, nowMillis: Long): SegmentDrainOutcome {
        val decoded = decodeAndHealSegment(segmentId)
        var delivered = 0
        var expired = 0
        var deduplicated = 0
        val remaining = mutableListOf<SpooledFrame>()
        var failed = false
        for (frame in decoded.frames) {
            if (failed) {
                remaining += frame
                continue
            }
            when (processFrame(frame, nowMillis)) {
                FrameDisposition.EXPIRED -> expired++
                FrameDisposition.DEDUPLICATED -> deduplicated++
                FrameDisposition.DELIVERED -> delivered++
                FrameDisposition.DEFERRED -> {
                    failed = true
                    remaining += frame
                }
            }
        }
        if (remaining.isEmpty() || remaining.size != decoded.frames.size) rewriteSegment(segmentId, remaining)
        return SegmentDrainOutcome(delivered, expired, deduplicated, failed)
    }

    private fun decodeAndHealSegment(segmentId: Long): DecodedSegment {
        val decoded = SpoolFraming.decodeAll(store.read(segmentId))
        if (decoded.corruptedTailBytes > 0) {
            corruptedTailBytesRecovered += decoded.corruptedTailBytes
            store.truncate(segmentId, decoded.validByteLength.toLong())
        }
        return decoded
    }

    private suspend fun processFrame(frame: SpooledFrame, nowMillis: Long): FrameDisposition = when {
        nowMillis - frame.timestampMillis > policy.maxAgeMillis -> {
            expiredBatches++
            pendingDigests.remove(frame.digest)
            FrameDisposition.EXPIRED
        }

        frame.digest in deliveredDigests -> {
            deduplicatedBatches++
            pendingDigests.remove(frame.digest)
            FrameDisposition.DEDUPLICATED
        }

        deliverDownstream(frame.body) -> {
            deliveredBatches++
            pendingDigests.remove(frame.digest)
            rememberDelivered(frame.digest)
            resetBackoff()
            FrameDisposition.DELIVERED
        }

        else -> FrameDisposition.DEFERRED
    }

    private enum class FrameDisposition { EXPIRED, DEDUPLICATED, DELIVERED, DEFERRED }

    private suspend fun deliverDownstream(body: String): Boolean = try {
        downstream.send(body)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun rewriteSegment(segmentId: Long, remaining: List<SpooledFrame>) {
        val frames = remaining.map { SpoolFraming.encode(it.timestampMillis, it.body) }
        val bytes = ByteArray(frames.sumOf { it.size })
        var cursor = 0
        for (frame in frames) {
            frame.copyInto(bytes, cursor)
            cursor += frame.size
        }
        store.replace(segmentId, bytes)
    }

    private fun recordFailureBackoff(nowMillis: Long) {
        currentBackoffMillis = if (currentBackoffMillis == 0L) {
            policy.initialBackoffMillis
        } else {
            (currentBackoffMillis * 2L).coerceAtMost(policy.maxBackoffMillis)
        }
        nextAttemptAtMillis = nowMillis + currentBackoffMillis
    }

    private fun resetBackoff() {
        currentBackoffMillis = 0L
        nextAttemptAtMillis = 0L
    }

    private fun rememberDelivered(digest: String) {
        deliveredDigests.remove(digest)
        deliveredDigests.add(digest)
        while (deliveredDigests.size > policy.maxDedupEntries) {
            val iterator = deliveredDigests.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }

    private fun persistDeliveredDigests() {
        try {
            dedupStore?.writeDigests(deliveredDigests.toList())
        } catch (_: Exception) {
            return
        }
    }

    private fun rememberPending(digest: String) {
        pendingDigests.add(digest)
        while (pendingDigests.size > policy.maxDedupEntries * 2) {
            val iterator = pendingDigests.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }

    private data class SegmentDrainOutcome(
        val delivered: Int,
        val expired: Int,
        val deduplicated: Int,
        val failed: Boolean,
    )
}
