package dev.shibasis.reaktor.tooling.device.mirror

import com.android.adblib.read
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.tooling.device.AdbDeviceSession
import dev.shibasis.reaktor.tooling.device.RemoteSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/** Tracks rolling frame rate and tap-to-frame latency for a live video feed. */
internal class FrameMetrics {
    private val recentFrames = ArrayDeque<Long>(128)
    private val lastInputNanos = AtomicLong(0L)
    private var delivered = 0L

    fun markInputDispatched(nowNanos: Long = System.nanoTime()) {
        lastInputNanos.set(nowNanos)
    }

    fun recordFrame(nowNanos: Long = System.nanoTime()): Pair<Double, Long?> {
        delivered++
        recentFrames.addLast(nowNanos)
        val windowStart = nowNanos - OneSecondNanos
        while (recentFrames.isNotEmpty() && recentFrames.first() < windowStart) {
            recentFrames.removeFirst()
        }
        val fps = computeFps()
        val inputAt = lastInputNanos.getAndSet(0L)
        val latency = if (inputAt > 0L && nowNanos >= inputAt) (nowNanos - inputAt) / 1_000_000L else null
        return fps to latency
    }

    val totalFrames: Long get() = delivered

    private fun computeFps(): Double {
        if (recentFrames.size < 2) return recentFrames.size.toDouble()
        val spanNanos = (recentFrames.last() - recentFrames.first()).coerceAtLeast(1L)
        return ((recentFrames.size - 1) * 1_000_000_000.0) / spanNanos
    }

    private companion object {
        const val OneSecondNanos = 1_000_000_000L
    }
}

/**
 * Streams an Android device screen at 30–60 FPS via H.264 (scrcpy-server when present, or
 * on-device `screenrecord --output-format=h264`), decoding into BGRA_8888 frames and attaching
 * a direct control/input channel. Falls back to screencap only when ffmpeg is unavailable.
 */
class AndroidFeed(private val session: AdbDeviceSession) {
    private val telemetryState = MutableStateFlow(FeedTelemetry())
    private val metrics = FrameMetrics()

    val telemetry: StateFlow<FeedTelemetry> = telemetryState.asStateFlow()

    fun markInputDispatched() = metrics.markInputDispatched()

    fun stream(config: FeedConfig = FeedConfig()): Flow<ScreenFramePacket> = flow {
        transition(FeedPhase.Starting, TransportKind.ScreenrecordH264)
        emitSeedFrame(config)
        val ffmpeg = FfmpegCommand.locate()
        val scrcpy = ScrcpyServerLocator.locate(config.scrcpyServerPath)
        try {
            if (ffmpeg != null && scrcpy != null && tryScrcpy(scrcpy, ffmpeg, config)) return@flow
            if (ffmpeg != null && tryScreenrecord(ffmpeg, config)) return@flow
            runScreencapFallback(config)
        } finally {
            withContext(NonCancellable) {
                session.attachDirectInput(null)
                transition(FeedPhase.Stopped, telemetryState.value.transport)
            }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Emits one immediate PNG snapshot before starting H.264 streaming.
     *
     * On an idle screen Android's `screenrecord --output-format=h264` emits a single IDR frame and
     * stays silent until the display animates, which causes H.264 decoders to buffer waiting for a
     * second frame. Seeding with a fast `screencap -p` shows the live screen in under a second while
     * the H.264 stream warms up for 30–60 FPS updates on interaction.
     */
    private suspend fun FlowCollector<ScreenFramePacket>.emitSeedFrame(config: FeedConfig) {
        val (width, height) = runCatchingCancellable { session.displayDimensions() }.getOrDefault(720 to 1280)
        val png = runCatchingCancellable { session.screenshot() }.getOrNull()
        if (png != null && png.isNotEmpty()) {
            val now = System.nanoTime()
            val (fps, latency) = metrics.recordFrame(now)
            telemetryState.value = FeedTelemetry(
                phase = FeedPhase.Fallback,
                transport = TransportKind.ScreencapFallback,
                fps = fps,
                width = width,
                height = height,
                framesDelivered = metrics.totalFrames,
                lastTapToFrameMillis = latency ?: telemetryState.value.lastTapToFrameMillis,
                directControlActive = false,
            )
            emit(
                ScreenFramePacket(
                    bytes = png,
                    width = width,
                    height = height,
                    encoding = PixelEncoding.Png,
                    transport = TransportKind.ScreencapFallback,
                    capturedNanos = now,
                    fps = fps,
                    tapToFrameMillis = latency,
                ),
            )
        }
    }

    private suspend fun FlowCollector<ScreenFramePacket>.tryScrcpy(
        binary: ScrcpyServerBinary,
        ffmpegPath: String,
        config: FeedConfig,
    ): Boolean = runCatchingCancellable {
        val scid = "%08x".format(Random.nextInt(1, Int.MAX_VALUE))
        val socketName = ScrcpyServerCommand.socketName(scid)
        session.pushFile(binary.path.toPath(), ScrcpyServerCommand.RemoteJarPath)
        val localPort = session.forward(0, RemoteSocket.LocalAbstract(socketName))
        val command = ScrcpyServerCommand.shellCommand(binary.version, scid, config)
        try {
            runScrcpySession(localPort, command, ffmpegPath, config)
            true
        } finally {
            withContext(NonCancellable) {
                runCatchingCancellable { session.removeForward(localPort) }
            }
        }
    }.getOrDefault(false)

    private suspend fun FlowCollector<ScreenFramePacket>.runScrcpySession(
        localPort: Int,
        command: String,
        ffmpegPath: String,
        config: FeedConfig,
    ) = coroutineScope {
        val serverJob = launch(Dispatchers.IO) { runCatchingCancellable { session.shell(command) } }
        try {
            dialForwarded(localPort).use { video ->
                dialForwarded(localPort).use { control ->
                    bridgeScrcpySockets(video, control, ffmpegPath, config)
                }
            }
        } finally {
            serverJob.cancel()
        }
    }

    private suspend fun FlowCollector<ScreenFramePacket>.bridgeScrcpySockets(
        video: Socket,
        control: Socket,
        ffmpegPath: String,
        config: FeedConfig,
    ) {
        val sink = ScrcpyControlSink(control.getOutputStream(), ::markInputDispatched)
        session.attachDirectInput(sink)
        try {
            pipeScrcpyVideo(video, ffmpegPath, config)
        } finally {
            session.attachDirectInput(null)
            sink.close()
        }
    }

    private suspend fun FlowCollector<ScreenFramePacket>.pipeScrcpyVideo(
        videoSocket: Socket,
        ffmpegPath: String,
        config: FeedConfig,
    ) = coroutineScope {
        val input = DataInputStream(videoSocket.getInputStream())
        val meta = ScrcpyVideoReader.readVideoMeta(input)
        val (outW, outH) = FfmpegCommand.scaleToFit(meta.width, meta.height, config.maxDimension)
        transition(FeedPhase.Streaming, TransportKind.ScrcpyH264, outW, outH, directControl = true)
        openDecoder(ffmpegPath, outW, outH, config.preferHardwareDecode).use { pipe ->
            val feeder = launch(Dispatchers.IO) { forwardScrcpyPackets(input, pipe) }
            try {
                drainDecodedFrames(pipe, TransportKind.ScrcpyH264, directControl = true)
            } finally {
                feeder.cancel()
            }
        }
    }

    private fun forwardScrcpyPackets(input: DataInputStream, pipe: FfmpegDecoder) {
        try {
            while (!Thread.currentThread().isInterrupted) {
                val header = ScrcpyVideoReader.readPacketHeader(input) ?: break
                val payload = ByteArray(header.payloadSize)
                input.readFully(payload)
                pipe.writeH264(payload)
            }
        } finally {
            pipe.finishInput()
        }
    }

    private suspend fun FlowCollector<ScreenFramePacket>.tryScreenrecord(
        ffmpegPath: String,
        config: FeedConfig,
    ): Boolean {
        val (rawW, rawH) = runCatchingCancellable { session.displayDimensions() }.getOrDefault(720 to 1280)
        val (width, height) = FfmpegCommand.scaleToFit(rawW, rawH, config.maxDimension)
        val pipeSink = runCatchingCancellable { session.openDirectShellInput(::markInputDispatched) }.getOrNull()
        if (pipeSink != null) session.attachDirectInput(pipeSink)
        var deliveredAny = false
        try {
            while (currentCoroutineContext().isActive) {
                val ok = runSingleScreenrecordSegment(ffmpegPath, width, height, config, pipeSink != null)
                if (ok) deliveredAny = true else break
                transition(FeedPhase.Reconnecting, TransportKind.ScreenrecordH264, width, height, pipeSink != null)
            }
        } finally {
            session.attachDirectInput(null)
            pipeSink?.close()
        }
        return deliveredAny
    }

    private suspend fun FlowCollector<ScreenFramePacket>.runSingleScreenrecordSegment(
        ffmpegPath: String,
        width: Int,
        height: Int,
        config: FeedConfig,
        directControl: Boolean,
    ): Boolean = runCatchingCancellable {
        val cmd = "screenrecord --output-format=h264 --bit-rate=${config.bitRate} --size=${width}x$height -"
        openDecoder(ffmpegPath, width, height, config.preferHardwareDecode).use { pipe ->
            streamSegmentThroughDecoder(cmd, pipe, width, height, directControl)
        }
    }.getOrDefault(false)

    private suspend fun FlowCollector<ScreenFramePacket>.streamSegmentThroughDecoder(
        cmd: String,
        pipe: FfmpegDecoder,
        width: Int,
        height: Int,
        directControl: Boolean,
    ): Boolean = coroutineScope {
        val feeder = launch(Dispatchers.IO) { pumpRawExecH264(cmd, pipe) }
        transition(FeedPhase.Streaming, TransportKind.ScreenrecordH264, width, height, directControl)
        try {
            drainDecodedFrames(pipe, TransportKind.ScreenrecordH264, directControl) > 0
        } finally {
            feeder.cancel()
        }
    }

    private suspend fun pumpRawExecH264(cmd: String, pipe: FfmpegDecoder) {
        session.openRawExec(cmd).use { channel ->
            val buffer = ByteBuffer.allocate(64 * 1024)
            val chunk = ByteArray(64 * 1024)
            val framer = AnnexBFramer()
            try {
                while (currentCoroutineContext().isActive) {
                    buffer.clear()
                    if (channel.read(buffer, StreamReadTimeoutSeconds, TimeUnit.SECONDS) < 0) break
                    buffer.flip()
                    val read = buffer.remaining()
                    buffer.get(chunk, 0, read)
                    framer.push(chunk, read).forEach { nal ->
                        if (nal.type == NalUnitType.Sps) H264SpsParser.parse(nal.payload)
                    }
                    pipe.writeH264(chunk, 0, read)
                }
            } finally {
                pipe.finishInput()
            }
        }
    }

    private suspend fun FlowCollector<ScreenFramePacket>.drainDecodedFrames(
        decoder: FfmpegDecoder,
        transport: TransportKind,
        directControl: Boolean,
    ): Long {
        var count = 0L
        while (currentCoroutineContext().isActive) {
            val bgra = decoder.readNextFrame() ?: break
            val now = System.nanoTime()
            val (fps, latency) = metrics.recordFrame(now)
            count++
            telemetryState.value = FeedTelemetry(
                phase = FeedPhase.Streaming,
                transport = transport,
                fps = fps,
                width = decoder.width,
                height = decoder.height,
                framesDelivered = metrics.totalFrames,
                lastTapToFrameMillis = latency ?: telemetryState.value.lastTapToFrameMillis,
                directControlActive = directControl,
            )
            emit(
                ScreenFramePacket(
                    bytes = bgra,
                    width = decoder.width,
                    height = decoder.height,
                    encoding = PixelEncoding.Bgra8888,
                    transport = transport,
                    capturedNanos = now,
                    fps = fps,
                    tapToFrameMillis = latency,
                ),
            )
        }
        return count
    }

    private suspend fun FlowCollector<ScreenFramePacket>.runScreencapFallback(config: FeedConfig) {
        val (width, height) = runCatchingCancellable { session.displayDimensions() }.getOrDefault(720 to 1280)
        val pipeSink = runCatchingCancellable { session.openDirectShellInput(::markInputDispatched) }.getOrNull()
        if (pipeSink != null) session.attachDirectInput(pipeSink)
        transition(FeedPhase.Fallback, TransportKind.ScreencapFallback, width, height, directControl = pipeSink != null)
        try {
            while (currentCoroutineContext().isActive) {
                val png = runCatchingCancellable { session.screenshot() }.getOrNull()
                if (png != null && png.isNotEmpty()) {
                    val now = System.nanoTime()
                    val (fps, latency) = metrics.recordFrame(now)
                    telemetryState.value = telemetryState.value.copy(
                        phase = FeedPhase.Fallback,
                        fps = fps,
                        framesDelivered = metrics.totalFrames,
                        lastTapToFrameMillis = latency ?: telemetryState.value.lastTapToFrameMillis,
                        directControlActive = pipeSink?.active == true,
                    )
                    emit(
                        ScreenFramePacket(
                            bytes = png,
                            width = width,
                            height = height,
                            encoding = PixelEncoding.Png,
                            transport = TransportKind.ScreencapFallback,
                            capturedNanos = now,
                            fps = fps,
                            tapToFrameMillis = latency,
                        ),
                    )
                }
                delay(config.fallbackIntervalMillis)
            }
        } finally {
            session.attachDirectInput(null)
            pipeSink?.close()
        }
    }

    private fun openDecoder(ffmpegPath: String, width: Int, height: Int, hardware: Boolean): FfmpegDecoder {
        val primary = FfmpegCommand.build(ffmpegPath, width, height, preferHardwareDecode = hardware)
        return runCatching { FfmpegDecoder(primary, width, height) }.getOrElse {
            val software = FfmpegCommand.build(ffmpegPath, width, height, preferHardwareDecode = false)
            FfmpegDecoder(software, width, height)
        }
    }

    private suspend fun dialForwarded(port: Int): Socket {
        repeat(25) {
            val connected = runCatchingCancellable {
                Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress("127.0.0.1", port), 400)
                }
            }.getOrNull()
            if (connected != null) return connected
            delay(80)
        }
        error("Timed out connecting to scrcpy socket on port $port")
    }

    private fun transition(
        phase: FeedPhase,
        transport: TransportKind,
        width: Int = telemetryState.value.width,
        height: Int = telemetryState.value.height,
        directControl: Boolean = false,
    ) {
        telemetryState.value = telemetryState.value.copy(
            phase = phase,
            transport = transport,
            width = width,
            height = height,
            directControlActive = directControl,
        )
    }

    private companion object {
        const val StreamReadTimeoutSeconds = 30L
    }
}
