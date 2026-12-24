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
 * Atomic file-backed [SpoolDedupStore] storing delivered SHA-256 batch digests across process restarts.
 * Kept at a caller-chosen path (outside or alongside segment storage) so compaction renames stay atomic.
 */
class FileDedupStore(
    private val file: Path,
    private val fsyncOnWrite: Boolean = true,
) : SpoolDedupStore {

    override fun readDigests(): List<String> {
        if (!Files.isRegularFile(file)) return emptyList()
        return runCatching {
            Files.readAllLines(file)
                .map(String::trim)
                .filter(::isValidHexDigest)
        }.getOrDefault(emptyList())
    }

    override fun writeDigests(digests: List<String>) {
        val parent = file.parent
        if (parent != null) Files.createDirectories(parent)
        val payload = digests
            .asSequence()
            .filter(::isValidHexDigest)
            .joinToString(separator = "\n", postfix = if (digests.isEmpty()) "" else "\n")
            .encodeToByteArray()
        val partial = file.resolveSibling("${file.fileName}.partial")
        FileChannel.open(
            partial,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING,
        ).use { channel ->
            val buffer = ByteBuffer.wrap(payload)
            while (buffer.hasRemaining()) channel.write(buffer)
            if (fsyncOnWrite) channel.force(true)
        }
        try {
            Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING)
        }
        if (fsyncOnWrite && parent != null) syncDirectory(parent)
    }

    private fun isValidHexDigest(value: String): Boolean =
        value.length == 64 && value.all { ch -> ch in '0'..'9' || ch in 'a'..'f' }

    private fun syncDirectory(directory: Path) {
        try {
            FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
        } catch (_: IOException) {
            return
        }
    }
}
