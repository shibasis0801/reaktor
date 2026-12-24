package dev.shibasis.reaktor.media.gallery

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.media.displayName
import dev.shibasis.reaktor.media.pick
import dev.shibasis.reaktor.media.size
import dev.shibasis.reaktor.media.withTemporaryMediaFile
import dev.shibasis.reaktor.media.withVideoDetails
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal suspend fun Context.prepareVideo(uri: Uri, maximumBytes: Long): MediaPick? {
    val resolver = contentResolver
    val name = resolver.displayName(uri)
    val mimeType = resolver.getType(uri) ?: "video/mp4"
    val inputBytes = resolver.size(uri)
    val optimized = try {
        withTemporaryMediaFile(cacheDir.absolutePath, "mp4") { path ->
            val file = File(path)
            if (!encodeVideo(uri, path, inputBytes, maximumBytes)) return@withTemporaryMediaFile null
            if (file.length() !in 1L..maximumBytes || inputBytes != null && inputBytes <= maximumBytes && file.length() >= inputBytes) {
                return@withTemporaryMediaFile null
            }

            val target = Uri.fromFile(file)
            val outputName = name?.substringBeforeLast('.')?.plus(".mp4")
            resolver.pick(target, "video/mp4", outputName, maximumBytes)
                ?.takeIf { it.bytes.isNotEmpty() }?.withVideoDetails(this, target)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Logger.w(failure) { "Video optimization is unavailable" }
        null
    }
    if (optimized != null) return optimized

    val original = resolver.pick(uri, mimeType, name, maximumBytes) ?: return null
    return if (original.bytes.isEmpty()) original else original.withVideoDetails(this, uri)
}

private suspend fun Context.encodeVideo(uri: Uri, path: String, inputBytes: Long?, maximumBytes: Long): Boolean {
    val source = MediaExtractor()
    try {
        source.setDataSource(this, uri, null)
        val tracks = (0 until source.trackCount).associateWith(source::getTrackFormat)
        val video = tracks.entries.singleOrNull { it.value.mime.startsWith("video/") } ?: return false
        val audio = tracks.filterValues { it.mime.startsWith("audio/") }
        if (audio.values.any { it.mime != MediaFormat.MIMETYPE_AUDIO_AAC }) return false
        val input = video.value
        val width = input.integer(MediaFormat.KEY_WIDTH) ?: return false
        val height = input.integer(MediaFormat.KEY_HEIGHT) ?: return false
        val duration = input.takeIf { it.containsKey(MediaFormat.KEY_DURATION) }?.getLong(MediaFormat.KEY_DURATION) ?: return false
        val frameRate = input.frameRate()
        val audioBitrate = audio.values.sumOf { it.integer(MediaFormat.KEY_BIT_RATE)?.coerceIn(0, 1_000_000) ?: 160_000 }
        val encoding = videoEncoding(width, height, duration, frameRate, maximumBytes, audioBitrate) ?: return false
        val transfer = input.integer(MediaFormat.KEY_COLOR_TRANSFER)
        if (transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG) return false

        val inputBitrate = input.integer(MediaFormat.KEY_BIT_RATE)?.toDouble()
            ?: inputBytes?.let { it * 8_000_000.0 / duration - audioBitrate }
        if (input.mime == MediaFormat.MIMETYPE_VIDEO_AVC && maxOf(width, height) <= encoding.longestEdge &&
            (frameRate ?: 30) <= 30 && inputBitrate != null && inputBitrate <= encoding.bitrate &&
            inputBytes != null && inputBytes <= maximumBytes
        ) return false

        val rotation = input.integer(MediaFormat.KEY_ROTATION)
        input.setInteger(MediaFormat.KEY_ROTATION, 0)
        input.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        val output = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encoding.width, encoding.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, encoding.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, encoding.frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            for (key in arrayOf(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_RANGE, MediaFormat.KEY_COLOR_TRANSFER)) {
                input.integer(key)?.let { setInteger(key, it) }
            }
        }
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val decoderName = codecs.findDecoderForFormat(input) ?: return false
        val encoderName = codecs.findEncoderForFormat(output) ?: return false
        val muxer = MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            if (rotation in setOf(90, 180, 270)) muxer.setOrientationHint(checkNotNull(rotation))
            val audioOutput = audio.mapValues { muxer.addTrack(it.value) }
            source.selectTrack(video.key)
            val videoBytes = MediaCodec.createByCodecName(decoderName).usingCodec(input, 0) { decoder ->
                MediaCodec.createByCodecName(encoderName).usingCodec(output, MediaCodec.CONFIGURE_FLAG_ENCODE) { encoder ->
                    transcodeFrames(source, decoder, encoder, muxer, encoding.frameRate, maximumBytes)
                }
            }
            source.unselectTrack(video.key)
            if (audioOutput.isNotEmpty()) copyAudio(source, audioOutput, muxer, maximumBytes - videoBytes)
            muxer.stop()
        } finally {
            runCatching { muxer.release() }
        }
        return true
    } finally {
        source.release()
    }
}

private inline fun <T> MediaCodec.usingCodec(format: MediaFormat, flags: Int, block: (MediaCodec) -> T): T {
    try {
        configure(format, null, null, flags)
        start()
        return block(this)
    } finally {
        release()
    }
}

private suspend fun transcodeFrames(
    source: MediaExtractor,
    decoder: MediaCodec,
    encoder: MediaCodec,
    muxer: MediaMuxer,
    frameRate: Int,
    maximumBytes: Long,
): Long {
    val context = currentCoroutineContext()
    val decoded = MediaCodec.BufferInfo()
    val encoded = MediaCodec.BufferInfo()
    var sourceEnded = false
    var decoderOutput = MediaCodec.INFO_TRY_AGAIN_LATER
    var lastFrameUs = -1L
    var encoderEnded = false
    var outputTrack = -1
    var written = 0L
    var lastProgress = SystemClock.elapsedRealtime()
    while (true) {
        context.ensureActive()
        var progressed = false
        val output = encoder.dequeueOutputBuffer(encoded, 0)
        if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            check(outputTrack == -1)
            outputTrack = muxer.addTrack(encoder.outputFormat)
            muxer.start()
            progressed = true
        } else if (output >= 0) {
            val finished = encoded.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            try {
                if (encoded.size > 0 && encoded.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    written += encoded.size
                    check(outputTrack >= 0 && written <= maximumBytes)
                    muxer.writeSampleData(outputTrack, checkNotNull(encoder.getOutputBuffer(output)), encoded)
                }
            } finally {
                encoder.releaseOutputBuffer(output, false)
            }
            if (finished) {
                check(lastFrameUs >= 0 && written > 0L)
                return written
            }
            progressed = true
        }

        if (!sourceEnded) {
            val input = decoder.dequeueInputBuffer(0)
            if (input >= 0) {
                val timestamp = source.sampleTime
                if (timestamp < 0) {
                    decoder.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    sourceEnded = true
                } else {
                    check(source.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0)
                    val buffer = checkNotNull(decoder.getInputBuffer(input))
                    val length = source.readSampleData(buffer, 0)
                    check(length in 0..buffer.capacity())
                    decoder.queueInputBuffer(input, 0, length, timestamp, 0)
                    source.advance()
                }
                progressed = true
            }
        }

        if (!encoderEnded) {
            if (decoderOutput < 0) decoderOutput = decoder.dequeueOutputBuffer(decoded, 0)
            if (decoderOutput >= 0) {
                val finished = decoded.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                val timestamp = decoded.presentationTimeUs
                val frame = decoded.size > 0 && decoded.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 &&
                    (lastFrameUs < 0 || timestamp - lastFrameUs >= 1_000_000L / frameRate - 1_000)
                val ready = if (frame || finished) encoder.dequeueInputBuffer(0) else null
                if (ready == null || ready >= 0) {
                    try {
                        if (ready != null) {
                            val size = if (frame) {
                                val inputSize = checkNotNull(encoder.getInputBuffer(ready)).capacity()
                                val from = checkNotNull(decoder.getOutputImage(decoderOutput))
                                val to = checkNotNull(encoder.getInputImage(ready))
                                copyVideoFrame(from, to)
                                lastFrameUs = timestamp
                                inputSize
                            } else 0
                            encoder.queueInputBuffer(
                                ready, 0, size, if (frame) timestamp else (lastFrameUs + 1).coerceAtLeast(0),
                                if (finished) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                            )
                        }
                    } finally {
                        decoder.releaseOutputBuffer(decoderOutput, false)
                    }
                    decoderOutput = MediaCodec.INFO_TRY_AGAIN_LATER
                    encoderEnded = finished
                    progressed = true
                }
            }
        }
        if (progressed) lastProgress = SystemClock.elapsedRealtime()
        else {
            check(SystemClock.elapsedRealtime() - lastProgress < 5_000) { "Video codec stopped making progress" }
            delay(2)
        }
    }
}

private suspend fun copyAudio(source: MediaExtractor, tracks: Map<Int, Int>, muxer: MediaMuxer, maximumBytes: Long) {
    val context = currentCoroutineContext()
    tracks.keys.forEach(source::selectTrack)
    source.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    val input = ByteBuffer.allocate(256 * 1024)
    val info = MediaCodec.BufferInfo()
    var written = 0L
    while (source.sampleTrackIndex >= 0) {
        context.ensureActive()
        val track = tracks.getValue(source.sampleTrackIndex)
        check(source.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0)
        input.clear()
        val length = source.readSampleData(input, 0)
        check(length in 0..input.capacity())
        written += length
        check(written <= maximumBytes)
        info.set(0, length, source.sampleTime, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        muxer.writeSampleData(track, input, info)
        source.advance()
    }
}

private fun copyVideoFrame(from: Image, to: Image) {
    check(from.format == ImageFormat.YUV_420_888 && to.format == ImageFormat.YUV_420_888)
    val source = from.cropRect
    val target = to.cropRect
    repeat(3) { plane ->
        val shift = if (plane == 0) 0 else 1
        copyVideoPlane(from.planes[plane], source.subsample(shift), to.planes[plane], target.subsample(shift))
    }
}

private fun Rect.subsample(shift: Int): Rect {
    val roundUp = (1 shl shift) - 1
    return Rect(left shr shift, top shr shift, (right + roundUp) shr shift, (bottom + roundUp) shr shift)
}

private fun copyVideoPlane(from: Image.Plane, source: Rect, to: Image.Plane, target: Rect) {
    val input = from.buffer
    val output = to.buffer
    val row = ByteArray((source.width() - 1) * from.pixelStride + 1)
    val scaled = ByteArray(target.width())
    val columns = IntArray(target.width()) { x -> x * source.width() / target.width() * from.pixelStride }
    var lastRow = -1
    for (y in 0 until target.height()) {
        val sourceY = source.top + y * source.height() / target.height()
        if (sourceY != lastRow) {
            input.position(sourceY * from.rowStride + source.left * from.pixelStride)
            input.get(row)
            for (x in scaled.indices) scaled[x] = row[columns[x]]
            lastRow = sourceY
        }

        val offset = (target.top + y) * to.rowStride + target.left * to.pixelStride
        if (to.pixelStride == 1) {
            output.position(offset)
            output.put(scaled)
        } else {
            for (x in scaled.indices) output.put(offset + x * to.pixelStride, scaled[x])
        }
    }
}

private val MediaFormat.mime: String get() = getString(MediaFormat.KEY_MIME).orEmpty()

private fun MediaFormat.integer(key: String): Int? = if (containsKey(key)) getInteger(key) else null

private fun MediaFormat.frameRate(): Int? {
    val key = MediaFormat.KEY_FRAME_RATE
    val rate = try {
        integer(key)
    } catch (_: ClassCastException) {
        try {
            getFloat(key).takeIf { it.isFinite() && it > 0f }?.roundToInt()
        } catch (_: ClassCastException) {
            null
        }
    }
    return rate?.takeIf { it > 0 }
}
