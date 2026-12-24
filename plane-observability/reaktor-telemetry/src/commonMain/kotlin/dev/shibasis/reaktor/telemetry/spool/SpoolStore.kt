package dev.shibasis.reaktor.telemetry.spool

/**
 * Append-only byte segment store backing [SpooledTransport].
 * Implementations persist segment files durably across process crashes.
 */
interface SpoolSegmentStore {
    fun listSegmentIds(): List<Long>
    fun append(segmentId: Long, frameBytes: ByteArray)
    fun read(segmentId: Long): ByteArray
    fun segmentSize(segmentId: Long): Long
    fun truncate(segmentId: Long, validBytes: Long)
    fun delete(segmentId: Long)

    /**
     * Replaces the segment with exactly [bytes], or deletes it when [bytes] is empty, so that a crash at any
     * point leaves either the old segment or the new one and never a segment missing frames it still owed.
     */
    fun replace(segmentId: Long, bytes: ByteArray)
}

/**
 * In-memory [SpoolSegmentStore] for multiplatform tests and crash-tail simulation.
 */
class MemorySpoolStore : SpoolSegmentStore {
    private val segments = linkedMapOf<Long, ByteArray>()

    override fun listSegmentIds(): List<Long> = segments.keys.sorted()

    override fun append(segmentId: Long, frameBytes: ByteArray) {
        val existing = segments[segmentId] ?: ByteArray(0)
        segments[segmentId] = existing + frameBytes
    }

    override fun read(segmentId: Long): ByteArray = segments[segmentId]?.copyOf() ?: ByteArray(0)

    override fun segmentSize(segmentId: Long): Long = (segments[segmentId]?.size ?: 0).toLong()

    override fun truncate(segmentId: Long, validBytes: Long) {
        val existing = segments[segmentId] ?: return
        val bounded = validBytes.coerceIn(0L, existing.size.toLong()).toInt()
        segments[segmentId] = existing.copyOf(bounded)
    }

    override fun delete(segmentId: Long) {
        segments.remove(segmentId)
    }

    override fun replace(segmentId: Long, bytes: ByteArray) {
        if (bytes.isEmpty()) segments.remove(segmentId) else segments[segmentId] = bytes.copyOf()
    }

    /** Test seam for simulating torn writes or bit flips on disk. */
    fun corruptTail(segmentId: Long, extraBytes: ByteArray) {
        append(segmentId, extraBytes)
    }
}

/**
 * Optional persistent store for delivered batch digests so restart replays cannot duplicate
 * batches that were already acknowledged downstream before the restart.
 */
interface SpoolDedupStore {
    fun readDigests(): List<String>
    fun writeDigests(digests: List<String>)
}

/** In-memory [SpoolDedupStore] for multiplatform restart and deduplication tests. */
class MemoryDedupStore : SpoolDedupStore {
    private var digests: List<String> = emptyList()

    override fun readDigests(): List<String> = digests

    override fun writeDigests(digests: List<String>) {
        this.digests = digests.toList()
    }
}
