package dev.shibasis.reaktor.media

import dev.shibasis.reaktor.io.picture.downscalePicture
import dev.shibasis.reaktor.io.picture.pictureHeader
import dev.shibasis.reaktor.media.gallery.MediaPick
import dev.shibasis.reaktor.media.gallery.PHOTO_EDGE
import dev.shibasis.reaktor.media.gallery.PHOTO_QUALITY
import dev.shibasis.reaktor.media.gallery.THUMBNAIL_EDGE
import dev.shibasis.reaktor.media.gallery.THUMBNAIL_QUALITY
import kotlinx.coroutines.await
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Int8Array
import kotlin.coroutines.resume
import kotlin.js.Promise
import kotlin.math.max
import kotlin.math.roundToInt

internal suspend fun pickFile(
    accept: String,
    fallbackMimeType: String,
    readLimit: Long = Long.MAX_VALUE,
    preparePhoto: Boolean = false,
    scope: dynamic = js("globalThis"),
): MediaPick? {
    val file = chooseFiles(accept, multiple = false, scope = scope).firstOrNull() ?: return null
    return readPickedFile(file, fallbackMimeType, readLimit, preparePhoto, scope)
}

internal suspend fun pickFiles(
    accept: String,
    multiple: Boolean,
    scope: dynamic = js("globalThis"),
): List<dynamic> = chooseFiles(accept, multiple = multiple, scope = scope)

internal suspend fun readPickedFile(
    file: dynamic,
    fallbackMimeType: String,
    readLimit: Long = Long.MAX_VALUE,
    preparePhoto: Boolean = false,
    scope: dynamic = js("globalThis"),
): MediaPick? {
    val name = (file.name as? String)?.takeIf { it.isNotBlank() }
    val rawMime = (file.type as? String)?.trim().orEmpty()
    val mimeType = rawMime.ifBlank { fallbackMimeType }
    val maximum = readLimit.coerceIn(0L, Int.MAX_VALUE.toLong())
    val fileSize = (file.size as? Number)?.toLong()
    if (fileSize != null && fileSize > maximum) {
        return MediaPick(
            bytes = ByteArray(0),
            mimeType = mimeType,
            suggestedName = name,
            size = fileSize,
        )
    }
    val bytes = readFileBytes(file, scope) ?: return null
    if (bytes.size.toLong() > maximum) {
        return MediaPick(
            bytes = ByteArray(0),
            mimeType = mimeType,
            suggestedName = name,
            size = bytes.size.toLong(),
        )
    }
    if (preparePhoto && mimeType.startsWith("image/")) {
        return prepareBrowserPhoto(bytes, mimeType, name)
    }
    val media = if (mimeType.startsWith("audio/") || mimeType.startsWith("video/")) {
        withTimeoutOrNull(5_000) { measureMedia(file, mimeType, scope) }
    } else null
    val header = if (mimeType.startsWith("image/")) pictureHeader(bytes) else null
    return MediaPick(
        bytes = bytes,
        mimeType = mimeType,
        suggestedName = name,
        durationMillis = media?.durationMillis,
        thumbnail = media?.thumbnail,
        width = media?.width ?: header?.width,
        height = media?.height ?: header?.height,
    )
}

internal suspend fun prepareBrowserPhoto(
    bytes: ByteArray,
    mimeType: String,
    name: String?,
): MediaPick {
    val header = pictureHeader(bytes)
    if (mimeType.equals("image/gif", ignoreCase = true)) {
        return MediaPick(
            bytes = bytes,
            mimeType = mimeType,
            suggestedName = name,
            width = header?.width,
            height = header?.height,
        )
    }
    val exceedsEdge = header != null && max(header.width, header.height) > PHOTO_EDGE
    if (exceedsEdge) {
        val scaled = runCatching { downscalePicture(bytes, PHOTO_EDGE, PHOTO_QUALITY) }.getOrNull()
        if (scaled != null && scaled.isNotEmpty()) {
            val scaledHeader = pictureHeader(scaled)
            val jpegName = name?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }?.plus(".jpg") ?: name
            return MediaPick(
                bytes = scaled,
                mimeType = "image/jpeg",
                suggestedName = jpegName,
                width = scaledHeader?.width,
                height = scaledHeader?.height,
            )
        }
    }
    return MediaPick(
        bytes = bytes,
        mimeType = mimeType,
        suggestedName = name,
        width = header?.width,
        height = header?.height,
    )
}

private fun defined(value: dynamic): dynamic = if (value != null && value != undefined) value else null

private suspend fun chooseFiles(
    accept: String,
    multiple: Boolean,
    scope: dynamic,
): List<dynamic> {
    val doc = defined(scope.document) ?: return emptyList()
    val parent = doc.body ?: doc.documentElement ?: return emptyList()
    return suspendCancellableCoroutine { cont ->
        val input: dynamic = doc.createElement("input")
        input.type = "file"
        if (accept.isNotEmpty()) input.accept = accept
        if (multiple) input.multiple = true
        input.style.display = "none"
        parent.appendChild(input)

        var resolved = false
        var focusTimer: dynamic = null
        val win = defined(scope.window) ?: scope
        val setTimeoutFn = scope.setTimeout
        val clearTimeoutFn = scope.clearTimeout
        val supportsNativeCancel = js("(function (el) { return 'oncancel' in el; })")(input).unsafeCast<Boolean>()

        lateinit var onFocus: (dynamic) -> Unit

        fun cleanup() {
            if (focusTimer != null && jsTypeOf(clearTimeoutFn) == "function") {
                runCatching { clearTimeoutFn(focusTimer) }
            }
            focusTimer = null
            if (!supportsNativeCancel && jsTypeOf(win.removeEventListener) == "function") {
                runCatching { win.removeEventListener("focus", onFocus) }
            }
            runCatching { input.remove() }
        }

        fun resolve(result: List<dynamic>) {
            if (!resolved) {
                resolved = true
                cleanup()
                if (cont.isActive) cont.resume(result)
            }
        }

        fun collectSelected(): List<dynamic> {
            val files = input.files ?: return emptyList()
            val length = (files.length as? Int) ?: 0
            return (0 until length).mapNotNull { index ->
                val item = if (jsTypeOf(files.item) == "function") files.item(index) else files[index]
                defined(item)
            }
        }

        onFocus = { _: dynamic ->
            if (!resolved) {
                if (jsTypeOf(setTimeoutFn) == "function") {
                    if (focusTimer != null && jsTypeOf(clearTimeoutFn) == "function") {
                        runCatching { clearTimeoutFn(focusTimer) }
                    }
                    focusTimer = setTimeoutFn({
                        if (!resolved) resolve(collectSelected())
                    }, 1_000)
                } else {
                    resolve(collectSelected())
                }
            }
        }

        input.onchange = { _: dynamic -> resolve(collectSelected()) }
        input.oncancel = { _: dynamic -> resolve(emptyList()) }
        if (!supportsNativeCancel && jsTypeOf(win.addEventListener) == "function") {
            runCatching { win.addEventListener("focus", onFocus) }
        }
        cont.invokeOnCancellation { resolve(emptyList()) }
        try {
            input.click()
        } catch (_: Throwable) {
            resolve(emptyList())
        }
    }
}

internal suspend fun readFileBytes(file: dynamic, scope: dynamic = js("globalThis")): ByteArray? {
    if (file != null && jsTypeOf(file.arrayBuffer) == "function") {
        val direct = runCatching {
            val buffer = file.arrayBuffer().unsafeCast<Promise<ArrayBuffer>>().await()
            Int8Array(buffer).unsafeCast<ByteArray>()
        }.getOrNull()
        if (direct != null) return direct
    }
    val readerCtor = scope.FileReader ?: js("typeof FileReader !== 'undefined' ? FileReader : null") ?: return null
    return suspendCancellableCoroutine { cont ->
        val reader: dynamic = js("(function (Ctor) { return new Ctor(); })")(readerCtor)
        var done = false
        fun finish(bytes: ByteArray?) {
            if (!done) {
                done = true
                if (cont.isActive) cont.resume(bytes)
            }
        }
        reader.onload = { _: dynamic ->
            val bytes = runCatching { Int8Array(reader.result as ArrayBuffer).unsafeCast<ByteArray>() }.getOrNull()
            finish(bytes)
        }
        reader.onerror = { _: dynamic -> finish(null) }
        reader.onabort = { _: dynamic -> finish(null) }
        cont.invokeOnCancellation {
            runCatching { reader.abort() }
            finish(null)
        }
        try {
            reader.readAsArrayBuffer(file)
        } catch (_: Throwable) {
            finish(null)
        }
    }
}

private class Measured(
    val durationMillis: Long?,
    val width: Int?,
    val height: Int?,
    val thumbnail: ByteArray?,
)

private suspend fun measureMedia(file: dynamic, mimeType: String, scope: dynamic): Measured? {
    val doc = defined(scope.document) ?: return null
    val urls = defined(scope.URL) ?: return null
    if (jsTypeOf(urls.createObjectURL) != "function") return null
    val isVideo = mimeType.startsWith("video/")
    val element: dynamic = doc.createElement(if (isVideo) "video" else "audio")
    val address = runCatching { urls.createObjectURL(file) as? String }.getOrNull() ?: return null
    return try {
        val metadata = suspendCancellableCoroutine<Measured?> { cont ->
            var done = false
            fun finish(result: Measured?) {
                if (!done) {
                    done = true
                    element.onloadedmetadata = null
                    element.onloadeddata = null
                    element.onerror = null
                    if (cont.isActive) cont.resume(result)
                }
            }
            element.preload = if (isVideo) "auto" else "metadata"
            if (isVideo) {
                element.muted = true
                runCatching { element.setAttribute("playsinline", "") }
            }
            val readMetadata = {
                val seconds = element.duration as? Double
                val width = (element.videoWidth as? Int)?.takeIf { it > 0 }
                val height = (element.videoHeight as? Int)?.takeIf { it > 0 }
                Measured(
                    durationMillis = seconds?.takeIf { it.isFinite() && it > 0 }?.let { (it * 1000).toLong() },
                    width = width,
                    height = height,
                    thumbnail = null,
                )
            }
            if (isVideo) {
                element.onloadeddata = { _: dynamic -> finish(readMetadata()) }
                element.onloadedmetadata = { _: dynamic ->
                    val readyState = (element.readyState as? Int) ?: 0
                    if (readyState >= 2) finish(readMetadata())
                }
            } else {
                element.onloadedmetadata = { _: dynamic -> finish(readMetadata()) }
            }
            element.onerror = { _: dynamic -> finish(null) }
            cont.invokeOnCancellation { finish(null) }
            element.src = address
        }
        val thumb = if (isVideo && metadata != null && metadata.width != null && metadata.height != null) {
            captureVideoFrameThumbnail(element, metadata.width, metadata.height, scope)
        } else null
        metadata?.let { Measured(it.durationMillis, it.width, it.height, thumb) }
    } finally {
        element.onloadedmetadata = null
        element.onloadeddata = null
        element.onerror = null
        runCatching {
            element.removeAttribute("src")
            element.load?.call(element)
        }
        runCatching { urls.revokeObjectURL(address) }
    }
}

private suspend fun captureVideoFrameThumbnail(
    video: dynamic,
    width: Int,
    height: Int,
    scope: dynamic,
): ByteArray? = runCatching {
    val doc = defined(scope.document) ?: return null
    val scale = minOf(1.0, THUMBNAIL_EDGE.toDouble() / max(width, height))
    val targetWidth = (width * scale).roundToInt().coerceAtLeast(1)
    val targetHeight = (height * scale).roundToInt().coerceAtLeast(1)
    val canvas: dynamic = doc.createElement("canvas")
    canvas.width = targetWidth
    canvas.height = targetHeight
    val ctx = canvas.getContext("2d") ?: return null
    ctx.drawImage(video, 0, 0, targetWidth, targetHeight)
    canvasToJpegBytes(canvas, THUMBNAIL_QUALITY, scope)
}.getOrNull()

internal suspend fun canvasToJpegBytes(
    canvas: dynamic,
    quality: Int,
    scope: dynamic = js("globalThis"),
): ByteArray? {
    if (canvas == null || jsTypeOf(canvas.toBlob) != "function") return null
    val blob = suspendCancellableCoroutine<dynamic> { cont ->
        var done = false
        fun finish(value: dynamic) {
            if (!done) {
                done = true
                if (cont.isActive) cont.resume(value)
            }
        }
        cont.invokeOnCancellation { finish(null) }
        try {
            canvas.toBlob({ result: dynamic -> finish(result) }, "image/jpeg", quality.coerceIn(1, 100) / 100.0)
        } catch (_: Throwable) {
            finish(null)
        }
    } ?: return null
    return readFileBytes(blob, scope)
}
