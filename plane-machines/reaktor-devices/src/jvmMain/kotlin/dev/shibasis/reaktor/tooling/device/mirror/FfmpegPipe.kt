package dev.shibasis.reaktor.tooling.device.mirror

import com.android.adblib.AdbChannel
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.tooling.device.AdbShellSafety
import dev.shibasis.reaktor.tooling.device.CommandRunner
import dev.shibasis.reaktor.tooling.device.DeviceInput
import dev.shibasis.reaktor.tooling.device.InputKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Constructs low-latency ffmpeg H.264-to-BGRA decoding commands. */
object FfmpegCommand {
    private val FallbackDirs = listOf("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin")

    fun locate(): String? =
        CommandRunner.locate("ffmpeg") ?: CommandRunner.locate("ffmpeg", FallbackDirs)

    fun isMacOs(osName: String = System.getProperty("os.name").orEmpty()): Boolean =
        osName.lowercase().contains("mac")

    fun build(
        ffmpegPath: String,
        width: Int,
        height: Int,
        preferHardwareDecode: Boolean = true,
        macOs: Boolean = isMacOs(),
    ): List<String> {
        require(width in 2..8192 && width % 2 == 0) { "Decoder width must be even in 2..8192: $width" }
        require(height in 2..8192 && height % 2 == 0) { "Decoder height must be even in 2..8192: $height" }
        return buildList {
            add(ffmpegPath)
            addAll(listOf("-hide_banner", "-loglevel", "error"))
            addAll(listOf("-flags", "low_delay", "-probesize", "32768", "-analyzeduration", "0"))
            if (preferHardwareDecode && macOs) {
                addAll(listOf("-hwaccel", "videotoolbox"))
            }
            addAll(listOf("-f", "h264", "-i", "pipe:0"))
            addAll(listOf("-vf", "scale=$width:$height:flags=fast_bilinear"))
            addAll(listOf("-pix_fmt", "bgra", "-f", "rawvideo", "-flush_packets", "1", "pipe:1"))
        }
    }

    fun scaleToFit(rawWidth: Int, rawHeight: Int, maxDimension: Int): Pair<Int, Int> {
        val w = rawWidth.coerceAtLeast(2)
        val h = rawHeight.coerceAtLeast(2)
        val longest = maxOf(w, h)
        if (longest <= maxDimension) return even(w) to even(h)
        val ratio = maxDimension.toDouble() / longest.toDouble()
        return even((w * ratio).toInt()) to even((h * ratio).toInt())
    }

    private fun even(value: Int): Int = (value and 1.inv()).coerceAtLeast(2)
}

/** Streaming H.264 decoder process converting Annex-B packets into BGRA_8888 pixel frames. */
internal class FfmpegDecoder(
    command: List<String>,
    val width: Int,
    val height: Int,
) : AutoCloseable {
    private val process: Process = ProcessBuilder(command)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()
    private val stdin: OutputStream = BufferedOutputStream(process.outputStream, 64 * 1024)
    private val stdout = DataInputStream(process.inputStream)
    private val closed = AtomicBoolean(false)
    val frameByteSize: Int = width * height * 4

    fun writeH264(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        if (closed.get() || length <= 0) return
        stdin.write(bytes, offset, length)
        stdin.flush()
    }

    fun finishInput() {
        try {
            stdin.close()
        } catch (_: Exception) {
        }
    }

    fun readNextFrame(): ByteArray? {
        if (closed.get()) return null
        val frame = ByteArray(frameByteSize)
        return try {
            stdout.readFully(frame)
            frame
        } catch (_: EOFException) {
            null
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try { stdin.close() } catch (_: Exception) {}
        try { stdout.close() } catch (_: Exception) {}
        if (process.isAlive) {
            try { process.descendants().use { it.forEach(ProcessHandle::destroyForcibly) } } catch (_: Exception) {}
            process.destroyForcibly()
        }
    }
}

/** Writes binary scrcpy control packets directly over the open control TCP socket. */
internal class ScrcpyControlSink(
    private val output: OutputStream,
    private val onDispatched: () -> Unit = {},
) : DirectInputSink {
    private val lock = Mutex()
    private val open = AtomicBoolean(true)

    override val active: Boolean get() = open.get()

    override suspend fun send(event: DeviceInput, screenWidth: Int, screenHeight: Int): Boolean {
        if (!active) return false
        return when (event.kind) {
            InputKind.Tap -> sendTap(event.x, event.y, screenWidth, screenHeight)
            InputKind.Swipe -> sendSwipe(event, screenWidth, screenHeight)
            InputKind.Text -> sendText(event.text)
            InputKind.Key -> sendKey(event.keyCode)
            InputKind.Home -> sendKey("KEYCODE_HOME")
            InputKind.Back -> writePackets(
                listOf(ScrcpyControlCodec.backOrScreenOn(true), ScrcpyControlCodec.backOrScreenOn(false)),
            )
        }
    }

    override suspend fun injectTouch(
        action: TouchAction,
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        pointerId: Long,
    ): Boolean = writePackets(
        listOf(ScrcpyControlCodec.injectTouch(action, pointerId, x, y, screenWidth, screenHeight)),
    )

    override suspend fun injectScroll(
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        deltaX: Float,
        deltaY: Float,
    ): Boolean = writePackets(
        listOf(ScrcpyControlCodec.injectScroll(x, y, screenWidth, screenHeight, deltaX, deltaY)),
    )

    private suspend fun sendTap(x: Int, y: Int, width: Int, height: Int): Boolean {
        if (!injectTouch(TouchAction.Down, x, y, width, height)) return false
        delay(TapHoldMillis)
        return injectTouch(TouchAction.Up, x, y, width, height)
    }

    private suspend fun sendSwipe(event: DeviceInput, width: Int, height: Int): Boolean {
        if (!injectTouch(TouchAction.Down, event.x, event.y, width, height)) return false
        val steps = (event.durationMillis / 16).coerceIn(2, 24)
        val stepDelay = (event.durationMillis / steps).coerceAtLeast(4).toLong()
        for (i in 1 until steps) {
            delay(stepDelay)
            val ratio = i.toFloat() / steps
            val cx = event.x + ((event.endX - event.x) * ratio).toInt()
            val cy = event.y + ((event.endY - event.y) * ratio).toInt()
            if (!injectTouch(TouchAction.Move, cx, cy, width, height)) return false
        }
        delay(stepDelay)
        return injectTouch(TouchAction.Up, event.endX, event.endY, width, height)
    }

    private suspend fun sendText(text: String): Boolean {
        if (text.isEmpty()) return true
        val chunks = text.chunked(64).map(ScrcpyControlCodec::injectText)
        return writePackets(chunks)
    }

    private suspend fun sendKey(keyCode: String): Boolean {
        val code = AndroidKeyCodes.resolve(keyCode) ?: return false
        return writePackets(ScrcpyControlCodec.injectKeyPress(code))
    }

    private suspend fun writePackets(packets: List<ByteArray>): Boolean {
        if (!active) return false
        return runCatchingCancellable {
            lock.withLock {
                withContext(Dispatchers.IO) {
                    packets.forEach(output::write)
                    output.flush()
                }
            }
            onDispatched()
            true
        }.getOrElse {
            close()
            false
        }
    }

    override fun close() {
        if (open.compareAndSet(true, false)) {
            try { output.close() } catch (_: Exception) {}
        }
    }

    private companion object {
        const val TapHoldMillis = 12L
    }
}

/** Keeps one persistent ADB shell stdin channel open for low-latency input without per-event forks. */
internal class AdbPipeInputSink(
    private val channel: AdbChannel,
    private val onDispatched: () -> Unit = {},
) : DirectInputSink {
    private val lock = Mutex()
    private val open = AtomicBoolean(true)

    override val active: Boolean get() = open.get()

    override suspend fun send(event: DeviceInput, screenWidth: Int, screenHeight: Int): Boolean {
        val command = formatInputCommand(event) ?: return false
        return writeLine(command)
    }

    override suspend fun injectTouch(
        action: TouchAction,
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        pointerId: Long,
    ): Boolean {
        val verb = when (action) {
            TouchAction.Down -> "DOWN"
            TouchAction.Move -> "MOVE"
            TouchAction.Up -> "UP"
        }
        return writeLine("input motionevent $verb $x $y")
    }

    override suspend fun injectScroll(
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        deltaX: Float,
        deltaY: Float,
    ): Boolean {
        val endX = (x + (deltaX * 120f).toInt()).coerceIn(0, (screenWidth - 1).coerceAtLeast(1))
        val endY = (y + (deltaY * 120f).toInt()).coerceIn(0, (screenHeight - 1).coerceAtLeast(1))
        return writeLine("input swipe $x $y $endX $endY 120")
    }

    private suspend fun writeLine(line: String): Boolean {
        if (!active) return false
        return runCatchingCancellable {
            lock.withLock {
                val bytes = "$line\n".toByteArray(StandardCharsets.UTF_8)
                channel.writeExactly(ByteBuffer.wrap(bytes), WriteTimeoutSeconds, TimeUnit.SECONDS)
            }
            onDispatched()
            true
        }.getOrElse {
            close()
            false
        }
    }

    override fun close() {
        if (open.compareAndSet(true, false)) {
            try { channel.close() } catch (_: Exception) {}
        }
    }

    companion object {
        private const val WriteTimeoutSeconds = 5L

        internal fun formatInputCommand(event: DeviceInput): String? = when (event.kind) {
            InputKind.Tap -> "input tap ${event.x} ${event.y}"
            InputKind.Swipe ->
                "input swipe ${event.x} ${event.y} ${event.endX} ${event.endY} ${event.durationMillis.coerceAtLeast(1)}"
            InputKind.Text -> "input text ${AdbShellSafety.quote(event.text.replace(" ", "%s"))}"
            InputKind.Key -> "input keyevent ${AdbShellSafety.requireKeyCode(event.keyCode)}"
            InputKind.Home -> "input keyevent KEYCODE_HOME"
            InputKind.Back -> "input keyevent KEYCODE_BACK"
        }
    }
}
