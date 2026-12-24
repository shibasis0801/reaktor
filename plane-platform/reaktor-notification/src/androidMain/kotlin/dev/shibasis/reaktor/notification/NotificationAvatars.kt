package dev.shibasis.reaktor.notification

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Typeface
import android.util.LruCache
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.math.min

internal class NotificationAvatars(context: Context) {
    private val memory = LruCache<String, Bitmap>(MemoryEntries)
    private val folder = File(context.cacheDir, "reaktor-notification-avatars")

    suspend fun of(person: NotificationPerson): Bitmap =
        person.photoUrl?.takeIf { it.startsWith("https://") }?.let { url -> photo(url) } ?: initial(person)

    private suspend fun photo(url: String): Bitmap? = memory.get(url) ?: withContext(Dispatchers.IO) {
        runCatchingCancellable { stored(url) ?: downloaded(url) }.getOrNull()
    }?.also { memory.put(url, it) }

    private fun file(url: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        val name = digest.joinToString("") { "%02x".format(it) } + ".png"
        return File(folder, name)
    }

    private fun stored(url: String): Bitmap? {
        val cached = file(url).takeIf { it.exists() } ?: return null
        return BitmapFactory.decodeFile(cached.path)?.also {
            cached.setLastModified(System.currentTimeMillis())
        }
    }

    private fun downloaded(url: String): Bitmap? {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = TimeoutMillis
        connection.readTimeout = TimeoutMillis
        return try {
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            if (connection.contentLength > MaxDownloadBytes) return null
            val bytes = connection.inputStream.use { readBounded(it) } ?: return null
            val source = decodeDownsampled(bytes) ?: return null
            val avatar = try {
                circle(source)
            } finally {
                source.recycle()
            }
            writeAtomically(file(url), avatar)
            avatar
        } finally {
            connection.disconnect()
        }
    }

    private fun readBounded(stream: InputStream): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            total += read
            if (total > MaxDownloadBytes) return null
            output.write(buffer, 0, read)
        }
        return if (total > 0) output.toByteArray() else null
    }

    private fun decodeDownsampled(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, AvatarPixels)
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun sampleSize(width: Int, height: Int, target: Int): Int {
        if (width <= 0 || height <= 0) return 1
        var sample = 1
        while (width / (sample * 2) >= target && height / (sample * 2) >= target) {
            sample *= 2
        }
        return sample
    }

    private fun writeAtomically(target: File, avatar: Bitmap) {
        folder.mkdirs()
        val temp = File(folder, "${target.name}.${System.nanoTime()}.tmp")
        try {
            temp.outputStream().use { avatar.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
        } catch (error: Throwable) {
            temp.delete()
            throw error
        }
        pruneCache()
    }

    private fun pruneCache() {
        val cached = folder.listFiles()?.filter { it.isFile && it.name.endsWith(".png") } ?: return
        if (cached.size <= MaxCachedFiles) return
        cached.sortedBy { it.lastModified() }
            .take(cached.size - MaxCachedFiles)
            .forEach { it.delete() }
    }

    private fun circle(source: Bitmap): Bitmap {
        val side = min(source.width, source.height)
        val size = min(side, AvatarPixels)
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        val left = (source.width - side) / 2
        val top = (source.height - side) / 2
        canvas.drawBitmap(source, Rect(left, top, left + side, top + side), Rect(0, 0, size, size), paint)
        return output
    }

    private fun initial(person: NotificationPerson): Bitmap {
        val output = Bitmap.createBitmap(AvatarPixels, AvatarPixels, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val center = AvatarPixels / 2f
        val colorIndex = (person.id.hashCode() and 0x7fffffff) % Palette.size
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Palette[colorIndex] }
        canvas.drawCircle(center, center, center, fill)
        val letter = person.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = AvatarPixels * 0.46f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText(letter, center, center - (ink.descent() + ink.ascent()) / 2, ink)
        return output
    }

    private companion object {
        const val MemoryEntries = 32
        const val TimeoutMillis = 2_000
        const val AvatarPixels = 192
        const val MaxCachedFiles = 64
        const val MaxDownloadBytes = 2 * 1024 * 1024
        val Palette = intArrayOf(
            0xFFC0504D.toInt(),
            0xFF4F81BD.toInt(),
            0xFF9BBB59.toInt(),
            0xFF8064A2.toInt(),
            0xFFF79646.toInt(),
            0xFF4BACC6.toInt(),
        )
    }
}
