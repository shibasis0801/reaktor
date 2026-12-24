package dev.shibasis.reaktor.media

import dev.shibasis.reaktor.core.framework.Async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.uuid.Uuid

internal fun String?.temporaryVideoExtension(): String =
    this?.lowercase()?.takeIf { it.isTemporaryMediaExtension() } ?: "mp4"

private fun String.isTemporaryMediaExtension(): Boolean =
    length in 1..12 && all { it in 'a'..'z' || it in '0'..'9' }

internal const val TemporaryMediaSubdirectory = "reaktor-private-media"

suspend fun sweepTemporaryMediaDirectory(cacheDirectory: String): Int {
    if (cacheDirectory.isBlank()) return 0
    val directory = Path(cacheDirectory, TemporaryMediaSubdirectory)
    return withContext(Dispatchers.Async) {
        if (!SystemFileSystem.exists(directory)) return@withContext 0
        val entries = runCatching { SystemFileSystem.list(directory) }.getOrElse { return@withContext 0 }
        var removed = 0
        for (entry in entries) {
            val metadata = runCatching { SystemFileSystem.metadataOrNull(entry) }.getOrNull()
            if (metadata?.isRegularFile == true) {
                if (runCatching { SystemFileSystem.delete(entry, mustExist = false); true }.getOrDefault(false)) {
                    removed++
                }
            }
        }
        removed
    }
}

suspend fun <T> withTemporaryMediaFile(
    cacheDirectory: String,
    extension: String,
    use: suspend (String) -> T,
): T {
    require(cacheDirectory.isNotBlank())
    require(extension.isTemporaryMediaExtension())
    val directory = Path(cacheDirectory, TemporaryMediaSubdirectory)
    val file = Path(directory, "${Uuid.random()}.$extension")
    var failure: Throwable? = null
    try {
        withContext(Dispatchers.Async) { SystemFileSystem.createDirectories(directory) }
        return use(file.toString())
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        try {
            withContext(NonCancellable + Dispatchers.Async) {
                SystemFileSystem.delete(file, mustExist = false)
            }
        } catch (cleanup: Throwable) {
            if (failure == null) throw cleanup
            failure.addSuppressed(cleanup)
        }
    }
}
