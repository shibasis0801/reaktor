package dev.shibasis.reaktor.conductor.workspace.service

import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPOutputStream
import kotlin.io.path.name

internal class KernelLogRotation(
    private val log: Path,
    private val limitBytes: Long = 16L shl 20,
    private val period: Duration = Duration.ofDays(1),
    private val keep: Int = 7,
    private val now: () -> Instant = Instant::now,
) {
    private val prefix = log.name.removeSuffix(".log") + "-"

    fun rotate(): Path? {
        if (!Files.isRegularFile(log)) return null
        val size = Files.size(log)
        if (size == 0L || size < limitBytes && Duration.between(lastRotation(), now()) < period) return null
        val archive = log.resolveSibling(prefix + Stamp.format(now().atOffset(ZoneOffset.UTC)) + Suffix)
        FileChannel.open(log, READ, WRITE).use { channel ->
            GZIPOutputStream(Files.newOutputStream(archive, CREATE_NEW)).use { Channels.newInputStream(channel).copyTo(it) }
            channel.truncate(0)
        }
        archives().dropLast(keep).forEach(Files::deleteIfExists)
        return archive
    }

    fun archives(): List<Path> = Files.list(log.parent).use { paths ->
        paths.filter { it.name.startsWith(prefix) && it.name.endsWith(Suffix) }.sorted().toList()
    }

    private fun lastRotation(): Instant = archives().lastOrNull()?.let { Files.getLastModifiedTime(it).toInstant() }
        ?: Files.readAttributes(log, BasicFileAttributes::class.java).creationTime().toInstant()

    private companion object {
        const val Suffix = ".log.gz"
        val Stamp: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}
