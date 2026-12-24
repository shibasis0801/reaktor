package dev.shibasis.reaktor.io.adapters

import dev.shibasis.reaktor.core.framework.Adapter
import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature
import kotlinx.io.Buffer
import kotlinx.io.Sink
import kotlinx.io.Source
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.js.JsExport

@JsExport
abstract class FileAdapter<Controller>(controller: Controller) : Adapter<Controller>(controller) {
    abstract val cacheDirectory: String
    abstract val documentDirectory: String

    /**
     * Resolves a relative [fileName] strictly inside [directory], refusing NUL bytes, absolute paths,
     * drive prefixes, and parent-directory (`..`) escapes.
     */
    fun resolvePath(fileName: String, directory: String = documentDirectory): String {
        val relative = sanitizeRelativePath(fileName)
        val base = directory.trimEnd('/', '\\')
        return if (base.isEmpty()) relative else "$base/$relative"
    }

    open suspend fun bufferedSink(path: String, actions: Sink.() -> Unit) {
        val sink = Buffer()
        actions(sink)
        writeBinaryFile(path, sink.readByteArray())
    }

    open suspend fun bufferedSource(path: String, actions: (source: Source) -> Unit) {
        val bytes = readBinaryFile(path) ?: return
        val source = Buffer()
        source.write(bytes)
        actions(source)
    }

    abstract suspend fun exists(path: String): Boolean

    abstract suspend fun delete(path: String)

    open suspend fun copy(sourcePath: String, destPath: String) {
        val contents = readBinaryFile(sourcePath) ?: return
        writeBinaryFile(destPath, contents)
    }

    abstract suspend fun readBinaryFile(path: String): ByteArray?

    open suspend fun readTextFile(path: String): String? = readBinaryFile(path)?.decodeToString()

    open suspend fun writeTextFile(path: String, data: String) {
        writeBinaryFile(path, data.encodeToByteArray())
    }

    protected fun ensureParentDirectory(path: String) {
        Path(path).parent?.let { SystemFileSystem.createDirectories(it) }
    }

    abstract suspend fun writeBinaryFile(path: String, data: ByteArray)

    companion object {
        internal fun sanitizeRelativePath(fileName: String): String {
            require(fileName.isNotBlank()) { "Relative file path must not be blank" }
            require('\u0000' !in fileName) { "File path cannot contain NUL bytes" }
            require(!fileName.startsWith('/') && !fileName.startsWith('\\')) {
                "Absolute path '$fileName' is not allowed inside a confined directory"
            }
            val normalized = fileName.replace('\\', '/')
            val segments = normalized.split('/').filter { it.isNotEmpty() && it != "." }
            require(segments.isNotEmpty()) { "Relative file path '$fileName' resolves to the root directory" }
            require(segments.none { it == ".." || (it.length >= 2 && it[1] == ':') }) {
                "Path '$fileName' escapes its confined directory"
            }
            return segments.joinToString("/")
        }
    }
}

var Feature.File by CreateSlot<FileAdapter<*>>()
