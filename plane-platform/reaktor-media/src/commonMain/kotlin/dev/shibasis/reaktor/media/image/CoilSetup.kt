package dev.shibasis.reaktor.media.image

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Path

const val COIL_CACHE_DIR = "coil_image_cache"

object CoilCache {
    var diskCache: DiskCache? = null
        private set

    val cacheDirectory: Path?
        get() = diskCache?.directory

    suspend fun prime(url: String, bytes: ByteArray) {
        val disk = diskCache ?: return
        withContext(Dispatchers.Default) {
            val editor = disk.openEditor(url) ?: return@withContext
            runCatching {
                disk.fileSystem.write(editor.metadata) {}
                disk.fileSystem.write(editor.data) { write(bytes) }
                editor.commit()
            }.onFailure { runCatching { editor.abort() } }
        }
    }

    fun createDiskCache(cacheDirectory: Path): DiskCache = DiskCache.Builder()
        .directory(cacheDirectory / COIL_CACHE_DIR)
        .maxSizeBytes(256L * 1024 * 1024)
        .build()

    fun createImageLoader(
        context: PlatformContext,
        cacheDirectory: Path
    ): ImageLoader {
        val disk = createDiskCache(cacheDirectory)
        diskCache = disk

        return ImageLoader.Builder(context)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.25)
                    .build()
            }
            .diskCache(disk)
            .diskCachePolicy(CachePolicy.ENABLED)
            .memoryCachePolicy(CachePolicy.ENABLED)
            .build()
    }
}
