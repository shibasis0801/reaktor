package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.service.KernelLogRotation
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class KernelLogRotationTest {
    private val start = Instant.parse("2026-11-30T08:00:00Z")

    private fun folder(): Path = Files.createTempDirectory("kernel-log-rotation")

    private fun unpack(archive: Path) = GZIPInputStream(Files.newInputStream(archive)).use { it.readBytes().decodeToString() }

    @Test
    fun aLargeLogMovesIntoAnArchiveAndTheAppendingWriterContinuesAtTheStart() {
        val log = folder().resolve("kernel.log")
        FileChannel.open(log, CREATE, WRITE, APPEND).use { writer ->
            writer.write(java.nio.ByteBuffer.wrap("first run\n".toByteArray()))
            val archive = assertNotNull(KernelLogRotation(log, limitBytes = 8, now = { start }).rotate())
            writer.write(java.nio.ByteBuffer.wrap("after\n".toByteArray()))
            assertEquals("first run\n", unpack(archive))
            assertEquals("kernel-20261130-080000.log.gz", archive.fileName.toString())
        }
        assertEquals("after\n", Files.readString(log))
    }

    @Test
    fun aSmallRecentLogStaysAndAnEmptyLogNeverRotates() {
        val log = folder().resolve("kernel.log")
        Files.writeString(log, "short\n")
        val rotation = KernelLogRotation(log, limitBytes = 1024, now = { Instant.now() })
        assertNull(rotation.rotate())
        Files.writeString(log, "")
        assertNull(KernelLogRotation(log, limitBytes = 0, now = { Instant.now() }).rotate())
        assertEquals(emptyList(), rotation.archives())
    }

    @Test
    fun aLogRotatesOncePerPeriodCountedFromTheNewestArchive() {
        val log = folder().resolve("kernel.log")
        var clock = start
        val rotation = KernelLogRotation(log, limitBytes = 1024, period = Duration.ofDays(1), now = { clock })
        Files.writeString(log, "day one\n")
        Files.setLastModifiedTime(log, FileTime.from(start.minus(Duration.ofDays(2))))
        val first = assertNotNull(rotation.rotate())
        Files.setLastModifiedTime(first, FileTime.from(clock))
        Files.writeString(log, "day two\n")
        clock = start.plus(Duration.ofHours(23))
        assertNull(rotation.rotate())
        clock = start.plus(Duration.ofHours(25))
        assertNotNull(rotation.rotate())
        assertEquals(2, rotation.archives().size)
    }

    @Test
    fun onlyTheNewestArchivesAreKept() {
        val log = folder().resolve("kernel.log")
        var clock = start
        val rotation = KernelLogRotation(log, limitBytes = 1, keep = 3, now = { clock })
        repeat(5) { index ->
            Files.writeString(log, "run $index\n")
            rotation.rotate()
            clock = clock.plusSeconds(60)
        }
        assertEquals(listOf("run 2\n", "run 3\n", "run 4\n"), rotation.archives().map(::unpack))
    }
}
