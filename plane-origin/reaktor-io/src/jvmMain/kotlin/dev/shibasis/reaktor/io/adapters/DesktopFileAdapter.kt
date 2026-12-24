package dev.shibasis.reaktor.io.adapters

import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.io.files.DurableFiles
import dev.shibasis.reaktor.io.files.Sync
import dev.shibasis.reaktor.io.files.resolveInside
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.Sink
import kotlinx.io.Source
import kotlinx.io.asSink
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import java.io.File
import java.nio.file.Files
import java.nio.file.Path as JPath

class DesktopFileAdapter(
    rootDirectory: String = File(System.getProperty("user.home"), ".reaktor").absolutePath,
    override val cacheDirectory: String = "$rootDirectory/cache",
    override val documentDirectory: String = "$rootDirectory/documents",
) : FileAdapter<Unit>(Unit) {
    init {
        ensureDirectory(cacheDirectory)
        ensureDirectory(documentDirectory)
    }

    /** Resolves [relative] strictly inside [directory], refusing lexical and symlink escapes. */
    fun resolveConfined(relative: String, directory: String = documentDirectory): JPath =
        resolveInside(JPath.of(directory), relative)

    override suspend fun exists(path: String): Boolean = withContext(Dispatchers.IO) {
        SystemFileSystem.exists(Path(path))
    }

    override suspend fun delete(path: String) = withContext(Dispatchers.IO) {
        val target = Path(path)
        if (SystemFileSystem.exists(target)) {
            SystemFileSystem.delete(target, false)
        }
    }

    override suspend fun bufferedSink(path: String, actions: Sink.() -> Unit) = withContext(Dispatchers.IO) {
        DurableFiles.replaceStream(JPath.of(path), Sync.FileAndDirectory) { output ->
            val sink = output.asSink().buffered()
            actions(sink)
            sink.flush()
        }
    }

    override suspend fun bufferedSource(path: String, actions: (source: Source) -> Unit) = withContext(Dispatchers.IO) {
        val target = Path(path)
        if (!SystemFileSystem.exists(target)) return@withContext
        SystemFileSystem.source(target).buffered().use(actions)
    }

    override suspend fun copy(sourcePath: String, destPath: String) = withContext(Dispatchers.IO) {
        val source = JPath.of(sourcePath)
        if (!Files.isRegularFile(source)) return@withContext
        DurableFiles.replaceStream(JPath.of(destPath), Sync.FileAndDirectory) { output ->
            Files.newInputStream(source).use { input -> input.copyTo(output, COPY_BUFFER_BYTES) }
        }
    }

    override suspend fun readBinaryFile(path: String): ByteArray? = withContext(Dispatchers.IO) {
        val target = Path(path)
        if (!SystemFileSystem.exists(target)) return@withContext null
        SystemFileSystem.source(target).buffered().use { it.readByteArray() }
    }

    override suspend fun writeBinaryFile(path: String, data: ByteArray) = withContext(Dispatchers.IO) {
        DurableFiles.replace(JPath.of(path), data, Sync.FileAndDirectory)
    }

    private companion object {
        const val COPY_BUFFER_BYTES = 64 * 1024
    }
}

fun Feature.desktopFiles(
    rootDirectory: String = File(System.getProperty("user.home"), ".reaktor").absolutePath,
    cacheDirectory: String = "$rootDirectory/cache",
    documentDirectory: String = "$rootDirectory/documents",
) {
    File = DesktopFileAdapter(
        rootDirectory = rootDirectory,
        cacheDirectory = cacheDirectory,
        documentDirectory = documentDirectory,
    )
}

private fun ensureDirectory(path: String) {
    val directory = Path(path)
    if (!SystemFileSystem.exists(directory)) {
        SystemFileSystem.createDirectories(directory, false)
    }
}
