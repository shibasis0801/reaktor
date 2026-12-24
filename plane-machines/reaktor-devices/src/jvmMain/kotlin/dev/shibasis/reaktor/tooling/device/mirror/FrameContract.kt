package dev.shibasis.reaktor.tooling.device.mirror

import dev.shibasis.reaktor.state.StateMachine
import dev.shibasis.reaktor.tooling.device.DeviceInput
import kotlin.time.Duration.Companion.seconds

enum class PixelEncoding {
    Bgra8888,
    Png,
}

enum class TransportKind(val label: String) {
    ScrcpyH264("scrcpy H.264"),
    ScreenrecordH264("H.264"),
    ScreencapFallback("screencap"),
}

enum class TouchAction(val androidAction: Int) {
    Down(0),
    Up(1),
    Move(2),
}

enum class FeedPhase {
    Idle,
    Starting,
    Streaming,
    Reconnecting,
    Fallback,
    Stopped,
}

/** Control-state machine governing a live Android video feed session. */
object FeedLifecycle : StateMachine<FeedPhase>(
    states = FeedPhase.entries,
    entry = setOf(FeedPhase.Idle),
    finals = setOf(FeedPhase.Stopped),
    inFlight = setOf(FeedPhase.Starting, FeedPhase.Reconnecting),
    name = "FeedLifecycle",
) {
    val start by move(FeedPhase.Idle, into = FeedPhase.Starting)
    val stream by move(setOf(FeedPhase.Starting, FeedPhase.Reconnecting), into = FeedPhase.Streaming)
    val degrade by move(setOf(FeedPhase.Starting, FeedPhase.Streaming, FeedPhase.Reconnecting), into = FeedPhase.Fallback)
    val timeout by move(setOf(FeedPhase.Starting, FeedPhase.Reconnecting), into = FeedPhase.Fallback, after = 10.seconds)
    val reconnect by move(setOf(FeedPhase.Streaming, FeedPhase.Fallback), into = FeedPhase.Reconnecting)
    val stop by move(
        setOf(FeedPhase.Idle, FeedPhase.Starting, FeedPhase.Streaming, FeedPhase.Reconnecting, FeedPhase.Fallback),
        into = FeedPhase.Stopped,
    )
}

data class FeedConfig(
    val targetFps: Int = 60,
    val maxDimension: Int = 1080,
    val bitRate: Int = 6_000_000,
    val preferHardwareDecode: Boolean = true,
    val scrcpyServerPath: String? = null,
    val fallbackIntervalMillis: Long = 500L,
) {
    init {
        require(targetFps in 1..120) { "targetFps must be in 1..120: $targetFps" }
        require(maxDimension in 240..4096 && maxDimension % 2 == 0) {
            "maxDimension must be an even integer in 240..4096: $maxDimension"
        }
        require(bitRate in 250_000..50_000_000) { "bitRate out of bounds: $bitRate" }
        require(fallbackIntervalMillis in 50L..5_000L) {
            "fallbackIntervalMillis out of bounds: $fallbackIntervalMillis"
        }
    }
}

class ScreenFramePacket(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
    val encoding: PixelEncoding,
    val transport: TransportKind,
    val capturedNanos: Long,
    val fps: Double = 0.0,
    val tapToFrameMillis: Long? = null,
) {
    init {
        require(width > 0 && height > 0) { "Frame dimensions must be positive: ${width}x$height" }
        if (encoding == PixelEncoding.Bgra8888) {
            require(bytes.size == width * height * 4) {
                "BGRA frame size ${bytes.size} does not match ${width}x$height"
            }
        }
    }
}

data class FeedTelemetry(
    val phase: FeedPhase = FeedPhase.Idle,
    val transport: TransportKind = TransportKind.ScreenrecordH264,
    val fps: Double = 0.0,
    val width: Int = 0,
    val height: Int = 0,
    val framesDelivered: Long = 0L,
    val lastTapToFrameMillis: Long? = null,
    val directControlActive: Boolean = false,
)

/** Low-latency input channel bypassing per-event adb shell forks. */
interface DirectInputSink : AutoCloseable {
    val active: Boolean

    suspend fun send(event: DeviceInput, screenWidth: Int, screenHeight: Int): Boolean

    suspend fun injectTouch(
        action: TouchAction,
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        pointerId: Long = 0L,
    ): Boolean

    suspend fun injectScroll(
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        deltaX: Float,
        deltaY: Float,
    ): Boolean
}
