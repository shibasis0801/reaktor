package dev.shibasis.reaktor.media.audio

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.media.readFileBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.khronos.webgl.Uint8Array
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.Promise
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.time.TimeMark
import kotlin.time.TimeSource

class WebAudioRecorder internal constructor(
    private val scope: dynamic,
) : AudioRecorderAdapter<Unit>(Unit) {
    constructor() : this(js("globalThis"))

    private var recorder: dynamic = null
    private var stream: dynamic = null
    private var audioContext: dynamic = null
    private var meterInterval: dynamic = null
    private var chunks: MutableList<dynamic> = mutableListOf()
    private var selectedMime: String? = null
    private var startedAt: TimeMark? = null
    private var generation = 0
    private var onStopInterrupted: (() -> Unit)? = null

    override suspend fun start(): RecordStart {
        cancel()
        if (!isSupported(scope)) return RecordStart.RecorderFailure
        val mediaDevices = scope.navigator?.mediaDevices ?: return RecordStart.RecorderFailure
        val ticket = ++generation
        val constraints: dynamic = js("({})")
        constraints.audio = true
        val acquired = try {
            awaitMediaStream(mediaDevices.getUserMedia(constraints))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            return when (error.asDynamic().name as? String) {
                "NotAllowedError", "PermissionDeniedError", "SecurityError" -> RecordStart.PermissionFailure
                else -> {
                    Logger.w(error) { "Web microphone could not start" }
                    RecordStart.RecorderFailure
                }
            }
        }
        if (ticket != generation) {
            stopTracks(acquired)
            return RecordStart.RecorderFailure
        }
        val preferred = preferredMimeType(scope)
        val created = createMediaRecorder(acquired, preferred) ?: run {
            stopTracks(acquired)
            return RecordStart.RecorderFailure
        }
        val recordedChunks = mutableListOf<dynamic>()
        created.ondataavailable = { event: dynamic ->
            val data = event?.data
            val size = (data?.size as? Number)?.toLong()
                ?: (data?.byteLength as? Number)?.toLong()
                ?: (data?.length as? Number)?.toLong()
                ?: 0L
            if (data != null && size > 0L) recordedChunks.add(data)
        }
        val started = runCatching {
            created.start(250)
            true
        }.getOrElse {
            runCatching {
                created.start()
                true
            }.getOrDefault(false)
        }
        if (!started) {
            stopTracks(acquired)
            return RecordStart.RecorderFailure
        }
        recorder = created
        stream = acquired
        chunks = recordedChunks
        selectedMime = (created.mimeType as? String)?.takeIf { it.isNotBlank() } ?: preferred
        startedAt = TimeSource.Monotonic.markNow()
        recordingState.value = true
        startMetering(acquired)
        return RecordStart.Success
    }

    override suspend fun stop(): RecordedAudio? {
        val active = recorder ?: return null
        val ticket = generation
        val duration = (startedAt?.elapsedNow()?.inWholeMilliseconds ?: 0L).coerceAtLeast(0L)
        val capturedChunks = chunks
        val mime = (active.mimeType as? String)?.takeIf { it.isNotBlank() } ?: selectedMime
        if ((active.state as? String) != "inactive") {
            withTimeoutOrNull(3_000) {
                suspendCancellableCoroutine<Unit> { cont ->
                    var done = false
                    fun finish() {
                        if (!done) {
                            done = true
                            onStopInterrupted = null
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                    onStopInterrupted = ::finish
                    active.onstop = { _: dynamic -> finish() }
                    active.onerror = { _: dynamic -> finish() }
                    cont.invokeOnCancellation { finish() }
                    try {
                        active.stop()
                    } catch (_: Throwable) {
                        finish()
                    }
                }
            }
        }
        if (ticket != generation) return null
        release()
        if (capturedChunks.isEmpty()) return null
        val normalizedMime = normalizeAudioMime(mime)
        val blob = buildBlob(capturedChunks, normalizedMime) ?: return null
        val bytes = readFileBytes(blob, scope) ?: return null
        if (bytes.isEmpty()) return null
        return RecordedAudio(bytes = bytes, mimeType = normalizedMime, durationMillis = duration)
    }

    override suspend fun cancel() {
        generation++
        val interrupted = onStopInterrupted
        onStopInterrupted = null
        interrupted?.invoke()
        val active = recorder
        if (active != null) {
            active.ondataavailable = null
            active.onstop = null
            active.onerror = null
            runCatching {
                if ((active.state as? String) != "inactive") active.stop()
            }
        }
        release()
    }

    private fun release() {
        stopMetering()
        val activeRecorder = recorder
        if (activeRecorder != null) {
            activeRecorder.ondataavailable = null
            activeRecorder.onstop = null
            activeRecorder.onerror = null
        }
        recorder = null
        val activeStream = stream
        if (activeStream != null) stopTracks(activeStream)
        stream = null
        chunks = mutableListOf()
        selectedMime = null
        startedAt = null
        recordingState.value = false
        levelState.value = 0f
    }

    private fun createMediaRecorder(mediaStream: dynamic, mime: String?): dynamic {
        val ctor = scope.MediaRecorder ?: return null
        if (!mime.isNullOrBlank()) {
            val options: dynamic = js("({})")
            options.mimeType = mime
            val withMime = runCatching {
                js("(function (Ctor, s, o) { return new Ctor(s, o); })")(ctor, mediaStream, options)
            }.getOrNull()
            if (withMime != null) return withMime
        }
        return runCatching {
            js("(function (Ctor, s) { return new Ctor(s); })")(ctor, mediaStream)
        }.getOrNull()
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

    private fun startMetering(mediaStream: dynamic) {
        var createdCtx: dynamic = null
        try {
            val ctor = scope.AudioContext ?: scope.webkitAudioContext ?: return
            val ctx = js("(function (Ctor) { return new Ctor(); })")(ctor)
            createdCtx = ctx
            audioContext = ctx
            val source = ctx.createMediaStreamSource(mediaStream)
            val analyser = ctx.createAnalyser()
            analyser.fftSize = 256
            source.connect(analyser)
            val buffer = Uint8Array(analyser.fftSize as Int)
            val setIntervalFn = scope.setInterval
            if (jsTypeOf(setIntervalFn) == "function") {
                meterInterval = setIntervalFn({
                    runCatching {
                        analyser.getByteTimeDomainData(buffer)
                        levelState.value = computeLevel(buffer)
                    }
                }, 100)
            }
        } catch (_: Throwable) {
            if (createdCtx != null) {
                if (audioContext === createdCtx) audioContext = null
                runCatching { createdCtx.close?.call(createdCtx) }
            }
        }
    }

    private fun stopMetering() {
        val interval = meterInterval
        meterInterval = null
        val clearIntervalFn = scope.clearInterval
        if (interval != null && jsTypeOf(clearIntervalFn) == "function") {
            runCatching { clearIntervalFn(interval) }
        }
        val ctx = audioContext
        audioContext = null
        if (ctx != null) {
            runCatching { ctx.close?.call(ctx) }
        }
    }

    private fun buildBlob(parts: List<dynamic>, mimeType: String): dynamic = runCatching {
        val blobCtor = scope.Blob ?: js("typeof Blob !== 'undefined' ? Blob : null") ?: return null
        val options: dynamic = js("({})")
        options.type = mimeType
        js("(function (Ctor, p, o) { return new Ctor(p, o); })")(blobCtor, parts.toTypedArray(), options)
    }.getOrNull()

    private fun stopTracks(mediaStream: dynamic) {
        runCatching {
            val tracks = mediaStream?.getTracks?.call(mediaStream)
            val length = (tracks?.length as? Int) ?: 0
            for (index in 0 until length) {
                runCatching { tracks[index]?.stop() }
            }
        }
    }

    companion object {
        private val PreferredMimeCandidates = listOf(
            "audio/mp4;codecs=mp4a.40.2",
            "audio/mp4",
            "audio/webm;codecs=opus",
            "audio/webm",
            "audio/ogg;codecs=opus",
            "audio/ogg",
        )

        fun isSupported(scope: dynamic = js("globalThis")): Boolean = runCatching {
            scope.isSecureContext != false &&
                jsTypeOf(scope.navigator?.mediaDevices?.getUserMedia) == "function" &&
                jsTypeOf(scope.MediaRecorder) == "function"
        }.getOrDefault(false)

        internal fun preferredMimeType(scope: dynamic = js("globalThis")): String? {
            val ctor = scope.MediaRecorder ?: return null
            if (jsTypeOf(ctor.isTypeSupported) != "function") return null
            return PreferredMimeCandidates.firstOrNull { candidate ->
                runCatching { ctor.isTypeSupported(candidate) == true }.getOrDefault(false)
            }
        }

        internal fun normalizeAudioMime(raw: String?): String =
            raw?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.startsWith("audio/") } ?: "audio/webm"

        internal fun computeLevel(samples: Uint8Array): Float {
            val count = samples.length
            if (count <= 0) return 0f
            var sum = 0.0
            for (index in 0 until count) {
                val sample = ((samples.asDynamic()[index] as Int) - 128) / 128.0
                sum += sample * sample
            }
            val rms = sqrt(sum / count)
            return (abs(rms) * 2.5).toFloat().coerceIn(0f, 1f)
        }
    }
}
