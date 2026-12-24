package dev.shibasis.reaktor.media.camera

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.HtmlElementView
import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.media.canvasToJpegBytes
import dev.shibasis.reaktor.media.gallery.MediaPick
import dev.shibasis.reaktor.media.gallery.PHOTO_EDGE
import dev.shibasis.reaktor.media.gallery.PHOTO_QUALITY
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.w3c.dom.HTMLVideoElement
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.Promise
import kotlin.math.max
import kotlin.math.roundToInt

class WebCameraAdapter internal constructor(
    private val scope: dynamic,
) : CameraAdapter<Unit>(Unit) {
    constructor() : this(js("globalThis"))

    private val lock = Mutex()
    private var stream: dynamic = null
    private var videoElement: dynamic = null
    private var generation = 0
    private var pendingFacing: CameraFacing? = null
    private var pendingStart: CompletableDeferred<CameraStart>? = null

    override suspend fun start(facing: CameraFacing): CameraStart {
        if (!isSupported(scope)) return CameraStart.CameraFailure
        val mediaDevices = scope.navigator?.mediaDevices ?: return CameraStart.CameraFailure
        var existing: CompletableDeferred<CameraStart>? = null
        var created: CompletableDeferred<CameraStart>? = null
        var ticket = 0
        val alreadyRunning = lock.withLock {
            if (stream != null && this.facing.value == facing) {
                attachToPreview(videoElement, stream, facing)
                return@withLock true
            }
            val inFlight = pendingStart
            if (inFlight != null && pendingFacing == facing) {
                existing = inFlight
                return@withLock false
            }
            pendingStart?.complete(CameraStart.CameraFailure)
            releaseStream()
            ticket = ++generation
            val deferred = CompletableDeferred<CameraStart>()
            pendingFacing = facing
            pendingStart = deferred
            created = deferred
            false
        }
        if (alreadyRunning) return CameraStart.Success
        existing?.let { return it.await() }

        val deferred = created!!
        var outcome: CameraStart = CameraStart.CameraFailure
        try {
            val acquired = acquireStream(mediaDevices, facing)
            outcome = when (acquired) {
                is StreamResult.PermissionDenied -> CameraStart.PermissionFailure
                is StreamResult.Failed -> CameraStart.CameraFailure
                is StreamResult.Ready -> lock.withLock {
                    if (ticket != generation) {
                        stopTracks(acquired.stream)
                        CameraStart.CameraFailure
                    } else {
                        stream = acquired.stream
                        setFacing(facing)
                        attachToPreview(videoElement, acquired.stream, facing)
                        CameraStart.Success
                    }
                }
            }
        } finally {
            lock.withLock {
                if (pendingStart === deferred) {
                    pendingStart = null
                    pendingFacing = null
                }
            }
            deferred.complete(outcome)
        }
        return outcome
    }

    override suspend fun capturePhoto(): MediaPick? {
        val activeVideo = lock.withLock {
            if (stream == null) return null
            videoElement
        } ?: return null
        val width = (activeVideo.videoWidth as? Int) ?: 0
        val height = (activeVideo.videoHeight as? Int) ?: 0
        if (width <= 0 || height <= 0) return null
        val doc = scope.document
        if (doc == null || doc == undefined) return null
        val scale = minOf(1.0, PHOTO_EDGE.toDouble() / max(width, height))
        val targetWidth = (width * scale).roundToInt().coerceAtLeast(1)
        val targetHeight = (height * scale).roundToInt().coerceAtLeast(1)
        val canvas: dynamic = doc.createElement("canvas")
        canvas.width = targetWidth
        canvas.height = targetHeight
        val context = canvas.getContext("2d") ?: return null
        context.drawImage(activeVideo, 0, 0, targetWidth, targetHeight)
        val bytes = canvasToJpegBytes(canvas, PHOTO_QUALITY, scope) ?: return null
        if (bytes.isEmpty()) return null
        return MediaPick(
            bytes = bytes,
            mimeType = JPEG,
            suggestedName = "photo.jpg",
            width = targetWidth,
            height = targetHeight,
        )
    }

    override suspend fun stop() {
        lock.withLock {
            generation++
            pendingStart?.complete(CameraStart.CameraFailure)
            pendingStart = null
            pendingFacing = null
            releaseStream()
        }
    }

    internal fun attachPreviewForTest(video: dynamic) {
        videoElement = video
        val active = stream
        if (active != null && active != undefined) attachToPreview(video, active, facing.value)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    override fun Render(modifier: Modifier) {
        val currentFacing by facing.collectAsState()
        LaunchedEffect(Unit) { start(currentFacing) }
        DisposableEffect(Unit) {
            onDispose { videoElement = null }
        }
        HtmlElementView(
            factory = {
                val doc = scope.document
                val video = (doc.createElement("video") as HTMLVideoElement).apply {
                    autoplay = true
                    muted = true
                    setAttribute("playsinline", "")
                    style.width = "100%"
                    style.height = "100%"
                    style.backgroundColor = "black"
                    style.setProperty("object-fit", "cover")
                }
                videoElement = video
                val active = stream
                if (active != null && active != undefined) attachToPreview(video, active, currentFacing)
                video
            },
            modifier = modifier,
            update = { video ->
                videoElement = video
                applyMirror(video, currentFacing)
                val active = stream
                if (active != null && video.asDynamic().srcObject !== active) {
                    attachToPreview(video, active, currentFacing)
                }
            },
            onRelease = { video ->
                if (videoElement === video) videoElement = null
                runCatching {
                    video.pause()
                    video.asDynamic().srcObject = null
                }
            },
        )
    }

    private sealed interface StreamResult {
        class Ready(val stream: dynamic) : StreamResult
        data object PermissionDenied : StreamResult
        data object Failed : StreamResult
    }

    private suspend fun acquireStream(mediaDevices: dynamic, facing: CameraFacing): StreamResult {
        val mode = if (facing == CameraFacing.Front) "user" else "environment"
        val preferred: dynamic = js("({})")
        val videoConstraint: dynamic = js("({})")
        val facingConstraint: dynamic = js("({})")
        facingConstraint.ideal = mode
        videoConstraint.facingMode = facingConstraint
        preferred.video = videoConstraint
        preferred.audio = false
        return try {
            val obtained = awaitMediaStream(mediaDevices.getUserMedia(preferred))
            StreamResult.Ready(obtained)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            when (errorName(error)) {
                "NotAllowedError", "PermissionDeniedError", "SecurityError" -> StreamResult.PermissionDenied
                "OverconstrainedError", "ConstraintNotSatisfiedError", "NotFoundError" -> acquireFallbackStream(mediaDevices)
                else -> {
                    Logger.w(error) { "Web camera could not start" }
                    StreamResult.Failed
                }
            }
        }
    }

    private suspend fun acquireFallbackStream(mediaDevices: dynamic): StreamResult {
        val fallback: dynamic = js("({})")
        fallback.video = true
        fallback.audio = false
        return try {
            val obtained = awaitMediaStream(mediaDevices.getUserMedia(fallback))
            StreamResult.Ready(obtained)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            when (errorName(error)) {
                "NotAllowedError", "PermissionDeniedError", "SecurityError" -> StreamResult.PermissionDenied
                else -> {
                    Logger.w(error) { "Web camera fallback could not start" }
                    StreamResult.Failed
                }
            }
        }
    }

    private suspend fun awaitMediaStream(promise: dynamic): dynamic = suspendCancellableCoroutine { cont ->
        var cancelled = false
        cont.invokeOnCancellation { cancelled = true }
        promise.unsafeCast<Promise<dynamic>>().then<Unit>(
            onFulfilled = { mediaStream ->
                if (cancelled || !cont.isActive) {
                    stopTracks(mediaStream)
                } else {
                    cont.resume(mediaStream)
                }
            },
            onRejected = { error ->
                if (!cancelled && cont.isActive) {
                    cont.resumeWithException(error)
                }
            },
        )
    }

    private fun attachToPreview(video: dynamic, mediaStream: dynamic, currentFacing: CameraFacing) {
        if (video == null) return
        applyMirror(video, currentFacing)
        runCatching {
            video.srcObject = mediaStream
            val playPromise = video.play?.call(video)
            if (playPromise != null && jsTypeOf(playPromise.catch) == "function") {
                playPromise.catch { _: dynamic -> }
            }
        }
    }

    private fun applyMirror(video: dynamic, currentFacing: CameraFacing) {
        runCatching {
            video.style.transform = if (currentFacing == CameraFacing.Front) "scaleX(-1)" else ""
        }
    }

    private fun releaseStream() {
        val active = stream
        stream = null
        if (active != null) stopTracks(active)
        runCatching {
            videoElement?.pause?.call(videoElement)
            if (videoElement != null) videoElement.srcObject = null
        }
    }

    private fun stopTracks(mediaStream: dynamic) {
        runCatching {
            val tracks = mediaStream?.getTracks?.call(mediaStream)
            val length = (tracks?.length as? Int) ?: 0
            for (index in 0 until length) {
                runCatching { tracks[index]?.stop() }
            }
        }
    }

    private fun errorName(error: Throwable): String? = error.asDynamic().name as? String

    companion object {
        private const val JPEG = "image/jpeg"

        fun isSupported(scope: dynamic = js("globalThis")): Boolean = runCatching {
            scope.isSecureContext != false &&
                jsTypeOf(scope.navigator?.mediaDevices?.getUserMedia) == "function"
        }.getOrDefault(false)
    }
}
