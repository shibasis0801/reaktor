package dev.shibasis.reaktor.io.adapters

import kotlinx.io.Sink
import kotlinx.io.Source
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSSearchPathDirectory
import platform.Foundation.NSUserDomainMask

class DarwinFileAdapter : FileAdapter<Unit>(Unit) {
    override val cacheDirectory = directory(NSCachesDirectory)
    override val documentDirectory = directory(NSDocumentDirectory)

    override suspend fun exists(path: String): Boolean = SystemFileSystem.exists(Path(path))

    override suspend fun delete(path: String) {
        val target = Path(path)
        if (SystemFileSystem.exists(target)) {
            SystemFileSystem.delete(target, false)
        }
    }

    override suspend fun bufferedSink(path: String, actions: Sink.() -> Unit) {
        ensureParentDirectory(path)
        val target = Path(path)
        val temp = Path("$path.tmp")
        var committed = false
        try {
            SystemFileSystem.sink(temp).buffered().use { sink ->
                actions(sink)
                sink.flush()
            }
            SystemFileSystem.atomicMove(temp, target)
            committed = true
        } finally {
            if (!committed && SystemFileSystem.exists(temp)) {
                runCatching { SystemFileSystem.delete(temp, false) }
            }
        }
    }

    override suspend fun bufferedSource(path: String, actions: (source: Source) -> Unit) {
        val target = Path(path)
        if (!SystemFileSystem.exists(target)) return
        SystemFileSystem.source(target).buffered().use(actions)
    }

    override suspend fun copy(sourcePath: String, destPath: String) {
        val source = Path(sourcePath)
        if (!SystemFileSystem.exists(source)) return
        bufferedSink(destPath) {
            SystemFileSystem.source(source).buffered().use { input -> input.transferTo(this) }
        }
    }

    override suspend fun readBinaryFile(path: String): ByteArray? {
        val target = Path(path)
        if (!SystemFileSystem.exists(target)) return null
        return SystemFileSystem.source(target).buffered().use { it.readByteArray() }
    }

    override suspend fun writeBinaryFile(path: String, data: ByteArray) {
        bufferedSink(path) { write(data) }
    }
}

private fun directory(kind: NSSearchPathDirectory): String = checkNotNull(
    NSFileManager.defaultManager.URLForDirectory(
        directory = kind,
        inDomain = NSUserDomainMask,
        appropriateForURL = null,
        create = true,
        error = null,
    )?.path,
) { "No search path directory $kind" }
