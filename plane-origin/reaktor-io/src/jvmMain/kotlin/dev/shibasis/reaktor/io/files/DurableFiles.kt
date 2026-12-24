package dev.shibasis.reaktor.io.files

import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

/** How far a [DurableFiles.replace] pushes the bytes before it returns. */
enum class Sync {
    /** The rename is ordered, the bytes are not flushed. Cheapest, and loses data on power cut. */
    None,

    /** The temp file's bytes and metadata reach the device before the rename. */
    File,

    /** As [File], and the directory entry created by the rename reaches the device too. */
    FileAndDirectory,
}

/**
 * Replaces a file's contents so a reader sees either every old byte or every new byte.
 *
 * The temp file is created **in the target's own directory** — a temp file on another filesystem
 * turns the rename into a copy, which is exactly the window this exists to close. `force(true)`
 * flushes the data before the rename is ordered, and [Sync.FileAndDirectory] flushes the parent
 * directory after it, so the new name survives a power cut rather than pointing at nothing.
 *
 * The parent-directory flush is best effort: some platforms refuse to open a directory as a
 * channel, and a refusal there is not a reason to fail a write that already reached the device.
 */
object DurableFiles {
    private val OwnerOnly = PosixFilePermissions.fromString("rw-------")

    fun replace(
        path: Path,
        bytes: ByteArray,
        sync: Sync = Sync.FileAndDirectory,
        ownerOnly: Boolean = false,
    ) = replaceWith(path, sync, ownerOnly) { temporary, flush ->
        writeBytes(temporary, bytes, flush)
    }

    fun replace(
        path: Path,
        text: String,
        sync: Sync = Sync.FileAndDirectory,
        ownerOnly: Boolean = false,
    ) = replace(path, text.encodeToByteArray(), sync, ownerOnly)

    /** Streams bytes directly into a sibling temp file, fsyncs, and atomically replaces [path]. */
    fun replaceStream(
        path: Path,
        sync: Sync = Sync.FileAndDirectory,
        ownerOnly: Boolean = false,
        writer: (OutputStream) -> Unit,
    ) = replaceWith(path, sync, ownerOnly) { temporary, flush ->
        writeStream(temporary, flush, writer)
    }

    /** Confines [relative] inside [root] via [resolveInside], then atomically replaces the target. */
    fun replaceInside(
        root: Path,
        relative: String,
        bytes: ByteArray,
        sync: Sync = Sync.FileAndDirectory,
        ownerOnly: Boolean = false,
    ): Path {
        val target = resolveInside(root, relative)
        replace(target, bytes, sync, ownerOnly)
        return target
    }

    /** Confines [relative] inside [root] via [resolveInside], then atomically replaces the target. */
    fun replaceInside(
        root: Path,
        relative: String,
        text: String,
        sync: Sync = Sync.FileAndDirectory,
        ownerOnly: Boolean = false,
    ): Path = replaceInside(root, relative, text.encodeToByteArray(), sync, ownerOnly)

    /** Confines [relative] inside [root] via [resolveInside], then streams an atomic replacement. */
    fun replaceStreamInside(
        root: Path,
        relative: String,
        sync: Sync = Sync.FileAndDirectory,
        ownerOnly: Boolean = false,
        writer: (OutputStream) -> Unit,
    ): Path {
        val target = resolveInside(root, relative)
        replaceStream(target, sync, ownerOnly, writer)
        return target
    }

    private fun replaceWith(
        path: Path,
        sync: Sync,
        ownerOnly: Boolean,
        writeTemp: (Path, Boolean) -> Unit,
    ) {
        val target = path.toAbsolutePath().normalize()
        val parent = requireNotNull(target.parent) { "A file to replace needs a parent directory: $target" }
        Files.createDirectories(parent)
        val temporary = Files.createTempFile(parent, ".${target.fileName}.", ".tmp")
        var committed = false
        try {
            if (ownerOnly) runCatching { Files.setPosixFilePermissions(temporary, OwnerOnly) }
            writeTemp(temporary, sync != Sync.None)
            move(temporary, target)
            committed = true
            if (sync == Sync.FileAndDirectory) flushDirectory(parent)
        } catch (interrupted: ClosedByInterruptException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } catch (interrupted: InterruptedIOException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } finally {
            if (!committed) runCatching { Files.deleteIfExists(temporary) }
        }
    }

    private fun writeBytes(file: Path, bytes: ByteArray, flush: Boolean) {
        FileChannel.open(file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                channel.write(buffer)
            }
            if (flush) channel.force(true)
        }
    }

    private fun writeStream(file: Path, flush: Boolean, writer: (OutputStream) -> Unit) {
        FileChannel.open(file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
            val output = Channels.newOutputStream(channel)
            writer(output)
            output.flush()
            if (flush) channel.force(true)
        }
    }

    private fun move(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun flushDirectory(directory: Path) {
        runCatching {
            FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
        }
    }
}
