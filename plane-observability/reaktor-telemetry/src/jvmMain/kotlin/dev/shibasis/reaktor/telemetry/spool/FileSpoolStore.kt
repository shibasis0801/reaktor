package dev.shibasis.reaktor.telemetry.spool

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * Disk-backed [SpoolSegmentStore] using append-only `segment-<id>.rksp` files synced via
 * [FileChannel.force] so telemetry batches survive abrupt process termination. A compaction writes and syncs
 * a temporary file, then renames it over the segment atomically; a temporary file a crash left behind is
 * never read as a segment and is cleared on open.
 */
class FileSpoolStore(
    private val directory: Path,
    private val fsyncOnAppend: Boolean = true,
) : SpoolSegmentStore {
    init {
        Files.createDirectories(directory)
        Files.list(directory).use { stream ->
            stream.filter { it.fileName.toString().endsWith(SUFFIX + PARTIAL) }.forEach(Files::deleteIfExists)
        }
    }

    override fun listSegmentIds(): List<Long> {
        if (!Files.isDirectory(directory)) return emptyList()
        Files.list(directory).use { stream ->
            return stream.toList()
                .mapNotNull { parseSegmentId(it.fileName.toString()) }
                .sorted()
        }
    }

    override fun append(segmentId: Long, frameBytes: ByteArray) {
        val path = segmentPath(segmentId)
        FileChannel.open(
            path,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND,
        ).use { channel ->
            val buffer = ByteBuffer.wrap(frameBytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            if (fsyncOnAppend) channel.force(false)
        }
    }

    override fun read(segmentId: Long): ByteArray {
        val path = segmentPath(segmentId)
        return if (Files.exists(path)) Files.readAllBytes(path) else ByteArray(0)
    }

    override fun segmentSize(segmentId: Long): Long {
        val path = segmentPath(segmentId)
        return if (Files.exists(path)) Files.size(path) else 0L
    }

    override fun truncate(segmentId: Long, validBytes: Long) {
        val path = segmentPath(segmentId)
        if (!Files.exists(path)) return
        FileChannel.open(path, StandardOpenOption.WRITE).use { channel ->
            channel.truncate(validBytes.coerceAtLeast(0L))
            if (fsyncOnAppend) channel.force(false)
        }
    }

    override fun delete(segmentId: Long) {
        Files.deleteIfExists(segmentPath(segmentId))
    }

    override fun replace(segmentId: Long, bytes: ByteArray) {
        val target = segmentPath(segmentId)
        if (bytes.isEmpty()) {
            Files.deleteIfExists(target)
        } else {
            val partial = directory.resolve("$PREFIX$segmentId$SUFFIX$PARTIAL")
            FileChannel.open(
                partial,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                if (fsyncOnAppend) channel.force(true)
            }
            moveAtomically(partial, target)
        }
        if (fsyncOnAppend) syncDirectory()
    }

    private fun moveAtomically(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Makes the rename or removal itself durable; a platform that cannot open a directory keeps its own order. */
    private fun syncDirectory() {
        try {
            FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
        } catch (_: IOException) {
            return
        }
    }

    fun segmentPath(segmentId: Long): Path = directory.resolve("$PREFIX$segmentId$SUFFIX")

    private fun parseSegmentId(fileName: String): Long? {
        if (!fileName.startsWith(PREFIX) || !fileName.endsWith(SUFFIX)) return null
        return fileName.removePrefix(PREFIX).removeSuffix(SUFFIX).toLongOrNull()
    }

    private companion object {
        const val PREFIX = "segment-"
        const val SUFFIX = ".rksp"
        const val PARTIAL = ".partial"
    }
}
