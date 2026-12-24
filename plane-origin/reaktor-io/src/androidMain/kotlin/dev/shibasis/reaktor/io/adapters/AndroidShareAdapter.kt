package dev.shibasis.reaktor.io.adapters

import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/**
 * Shares through a [FileProvider] declared by this module, so apps get file sharing without
 * having to declare a provider of their own.
 */
class AndroidShareAdapter(activity: Activity) : ShareAdapter<Activity>(activity) {

    /**
     * Writes [payload] where the provider can serve it from, and returns the address to hand out.
     *
     * The name is made safe first. It is joined to a directory inside the app's own sandbox, and a
     * name with `..` in it would be written wherever it pointed — the app's database included.
     */
    private suspend fun stage(context: Context, payload: SharePayload): Uri? = withContext(Dispatchers.IO) {
        runCatching {
            // Staged in a dedicated cache folder that the provider's paths file exposes;
            // everything else in the sandbox stays unreachable.
            val root = File(context.cacheDir, SHARE_DIRECTORY).apply { mkdirs() }
            sweepStale(root)
            val directory = File(root, UUID.randomUUID().toString()).apply { mkdirs() }
            val file = File(directory, safeFileName(payload.fileName))
            file.writeBytes(payload.bytes)
            FileProvider.getUriForFile(context, authority(context.packageName), file)
        }.getOrNull()
    }

    /**
     * Opens [payload] in an app that views that kind of file.
     *
     * Falls back to the share sheet when nothing on the device claims the type: being offered
     * somewhere to send a file is still better than being told it cannot be shown.
     */
    override suspend fun openFile(payload: SharePayload): Boolean {
        val context = controller ?: return false
        val uri = stage(context, payload) ?: return false

        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, payload.mimeType)
            clipData = ClipData.newRawUri(payload.fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        return launch(context, view) || shareFile(payload)
    }

    override suspend fun shareFile(payload: SharePayload): Boolean {
        val context = controller ?: return false
        val uri = stage(context, payload) ?: return false

        val send = Intent(Intent.ACTION_SEND).apply {
            type = payload.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, payload.fileName)
            // The read grant follows clipData, not EXTRA_STREAM: without this the share sheet and
            // the app the user picks are both denied access to the file they were handed.
            clipData = ClipData.newRawUri(payload.fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        return launch(context, Intent.createChooser(send, payload.title ?: payload.fileName))
    }

    override suspend fun shareText(text: String, title: String?, subject: String?): Boolean {
        val context = controller ?: return false

        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            subject?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
        }

        return launch(context, Intent.createChooser(send, title))
    }

    override suspend fun saveFile(payload: SharePayload): Boolean {
        val context = controller ?: return false
        val name = safeFileName(payload.fileName)
        val mime = normalizedMimeType(payload.mimeType)
        val destination = mediaDestinationFor(mime)
        return withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveThroughMediaStore(context, name, mime, destination, payload.bytes)
            } else {
                saveToLegacyStorage(context, name, mime, destination, payload.bytes)
            }
        }
    }

    private fun saveThroughMediaStore(
        context: Context,
        name: String,
        mime: String,
        destination: MediaDestination,
        bytes: ByteArray,
    ): Boolean {
        val collection = when (destination) {
            MediaDestination.Images -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            MediaDestination.Video -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            MediaDestination.Downloads -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDirectoryFor(destination))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = runCatching { resolver.insert(collection, values) }.getOrNull() ?: return false
        return try {
            val stream = resolver.openOutputStream(uri) ?: error("Unable to open output stream")
            stream.use {
                it.write(bytes)
                it.flush()
            }
            val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, published, null, null)
            true
        } catch (failure: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            if (failure is CancellationException) throw failure
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun saveToLegacyStorage(
        context: Context,
        name: String,
        mime: String,
        destination: MediaDestination,
        bytes: ByteArray,
    ): Boolean {
        val folderType = relativeDirectoryFor(destination)
        return try {
            val directory = Environment.getExternalStoragePublicDirectory(folderType)
                ?: context.getExternalFilesDir(folderType)
                ?: return false
            if (!directory.exists() && !directory.mkdirs()) return false
            val target = unusedFile(directory, name)
            target.writeBytes(bytes)
            if (destination != MediaDestination.Downloads) {
                runCatching {
                    MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mime), null)
                }
            }
            true
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            false
        }
    }

    override fun clearStagedFiles() {
        controller?.let(::clearStagedFiles)
    }

    private suspend fun launch(context: Context, intent: Intent): Boolean = withContext(Dispatchers.Main) {
        runCatching { context.startActivity(intent) }.isSuccess
    }

    companion object {
        private const val SHARE_DIRECTORY = "reaktor-share"
        private const val STALE_AGE_MS = 24L * 60 * 60 * 1000

        fun authority(packageName: String) = "$packageName.reaktorfileprovider"

        fun clearStagedFiles(context: Context) {
            runCatching { deleteStagedTree(File(context.cacheDir, SHARE_DIRECTORY), within = context.cacheDir) }
        }

        private fun sweepStale(root: File) {
            val cutoff = System.currentTimeMillis() - STALE_AGE_MS
            root.listFiles()?.forEach { entry ->
                if (entry.lastModified() in 1 until cutoff) runCatching { deleteStagedTree(entry, within = root) }
            }
        }

        private fun deleteStagedTree(target: File, within: File) {
            val allowed = within.canonicalFile.toPath()
            require(allowed.parent != null) { "Refusing to delete inside filesystem root $allowed" }
            val targetPath = target.toPath().toAbsolutePath().normalize()
            if (!Files.exists(targetPath, NOFOLLOW_LINKS)) return
            if (Files.isSymbolicLink(targetPath)) {
                val parent = targetPath.parent?.toFile()?.canonicalFile?.toPath()
                require(parent != null && parent.startsWith(allowed)) {
                    "Refusing to delete link $targetPath outside $allowed"
                }
                Files.deleteIfExists(targetPath)
                return
            }
            val actual = target.canonicalFile.toPath()
            require(actual != allowed && actual.startsWith(allowed)) {
                "Refusing to delete $actual outside $allowed"
            }
            Files.walkFileTree(actual, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(directory: Path, error: IOException?): FileVisitResult {
                    if (error != null) throw error
                    Files.deleteIfExists(directory)
                    return FileVisitResult.CONTINUE
                }
            })
        }

        internal fun relativeDirectoryFor(destination: MediaDestination): String = when (destination) {
            MediaDestination.Images -> Environment.DIRECTORY_PICTURES ?: "Pictures"
            MediaDestination.Video -> Environment.DIRECTORY_MOVIES ?: "Movies"
            MediaDestination.Downloads -> Environment.DIRECTORY_DOWNLOADS ?: "Download"
        }

        internal fun unusedFile(directory: File, name: String): File {
            val first = File(directory, name)
            if (!first.exists()) return first
            val stem = name.substringBeforeLast('.', name)
            val extension = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
            var count = 2
            while (true) {
                val candidate = File(directory, "$stem ($count)$extension")
                if (!candidate.exists()) return candidate
                count++
            }
        }
    }
}
