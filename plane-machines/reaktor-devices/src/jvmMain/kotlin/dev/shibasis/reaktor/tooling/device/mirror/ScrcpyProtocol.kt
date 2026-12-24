package dev.shibasis.reaktor.tooling.device.mirror

import dev.shibasis.reaktor.tooling.device.CommandRunner
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.math.roundToInt

data class ScrcpyServerBinary(
    val path: File,
    val version: String,
)

data class ScrcpyVideoMeta(
    val deviceName: String,
    val codec: String,
    val width: Int,
    val height: Int,
)

data class ScrcpyPacketHeader(
    val ptsMicros: Long,
    val configPacket: Boolean,
    val keyFrame: Boolean,
    val payloadSize: Int,
)

/** Discovers an installed scrcpy-server jar on the host without hardcoding user-specific paths. */
object ScrcpyServerLocator {
    private const val DefaultVersion = "2.7"
    private val StandardDirectories = listOf(
        "/opt/homebrew/share/scrcpy",
        "/usr/local/share/scrcpy",
        "/usr/share/scrcpy",
        "/usr/local/Cellar/scrcpy",
    )

    fun locate(
        explicitPath: String? = null,
        envPath: String? = System.getenv("SCRCPY_SERVER_PATH"),
        searchDirs: List<String> = StandardDirectories,
    ): ScrcpyServerBinary? {
        val direct = listOfNotNull(explicitPath, envPath)
            .map(::File)
            .firstOrNull { it.isFile && it.canRead() }
        if (direct != null) return ScrcpyServerBinary(direct, detectVersion(direct))

        val fromDirs = searchDirs
            .asSequence()
            .map { File(it, "scrcpy-server") }
            .firstOrNull { it.isFile && it.canRead() }
        if (fromDirs != null) return ScrcpyServerBinary(fromDirs, detectVersion(fromDirs))

        val binary = CommandRunner.locate("scrcpy")?.let(::File) ?: return null
        val sibling = File(binary.parentFile?.parentFile, "share/scrcpy/scrcpy-server")
        return sibling.takeIf { it.isFile && it.canRead() }?.let { ScrcpyServerBinary(it, detectVersion(it)) }
    }

    private fun detectVersion(serverFile: File): String {
        val versionFile = File(serverFile.parentFile, "VERSION")
        if (versionFile.isFile) {
            val found = versionFile.readText().trim()
            if (found.matches(Regex("\\d+\\.\\d+(?:\\.\\d+)?"))) return found
        }
        return DefaultVersion
    }
}

/** Builds validated on-device `app_process` commands for scrcpy-server H.264 streaming. */
object ScrcpyServerCommand {
    const val RemoteJarPath = "/data/local/tmp/reaktor-scrcpy-server.jar"
    private val ScidPattern = Regex("^[0-9a-f]{1,8}$")
    private val VersionPattern = Regex("^\\d+\\.\\d+(?:\\.\\d+)?$")

    fun socketName(scid: String): String {
        require(ScidPattern.matches(scid)) { "Invalid scrcpy scid: $scid" }
        return "scrcpy_$scid"
    }

    fun shellCommand(version: String, scid: String, config: FeedConfig): String {
        require(VersionPattern.matches(version)) { "Invalid scrcpy server version: $version" }
        require(ScidPattern.matches(scid)) { "Invalid scrcpy scid: $scid" }
        return listOf(
            "CLASSPATH=$RemoteJarPath",
            "app_process",
            "/",
            "com.genymobile.scrcpy.Server",
            version,
            "scid=$scid",
            "log_level=warn",
            "video=true",
            "audio=false",
            "control=true",
            "video_codec=h264",
            "max_size=${config.maxDimension}",
            "max_fps=${config.targetFps}",
            "video_bit_rate=${config.bitRate}",
            "tunnel_forward=true",
            "send_device_meta=true",
            "send_codec_meta=true",
            "send_frame_meta=true",
            "cleanup=true",
        ).joinToString(" ")
    }
}

/** Reads scrcpy v2+ video stream headers and framed H.264 packet headers. */
object ScrcpyVideoReader {
    private const val ConfigFlag = 1L shl 63
    private const val KeyFrameFlag = 1L shl 62
    private const val PtsMask = (1L shl 62) - 1L
    private const val MaxPacketBytes = 16 * 1024 * 1024

    fun readVideoMeta(input: DataInputStream): ScrcpyVideoMeta {
        val dummy = input.read()
        if (dummy < 0) throw EOFException("scrcpy video stream closed before handshake")
        val nameBytes = ByteArray(64)
        input.readFully(nameBytes)
        val nul = nameBytes.indexOf(0)
        val deviceName = String(nameBytes, 0, if (nul >= 0) nul else nameBytes.size, StandardCharsets.UTF_8).trim()
        val codecBytes = ByteArray(4)
        input.readFully(codecBytes)
        val codec = String(codecBytes, StandardCharsets.US_ASCII)
        val width = input.readInt()
        val height = input.readInt()
        require(width in 1..8192 && height in 1..8192) { "Invalid scrcpy video dimensions: ${width}x$height" }
        return ScrcpyVideoMeta(deviceName, codec, width, height)
    }

    fun readPacketHeader(input: DataInputStream): ScrcpyPacketHeader? {
        val first = input.read()
        if (first < 0) return null
        val header = ByteArray(12)
        header[0] = first.toByte()
        input.readFully(header, 1, 11)
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val ptsAndFlags = buffer.long
        val size = buffer.int
        require(size in 0..MaxPacketBytes) { "Invalid scrcpy packet size: $size" }
        return ScrcpyPacketHeader(
            ptsMicros = ptsAndFlags and PtsMask,
            configPacket = (ptsAndFlags and ConfigFlag) != 0L,
            keyFrame = (ptsAndFlags and KeyFrameFlag) != 0L,
            payloadSize = size,
        )
    }
}

/** Encodes scrcpy v2+ binary control packets for direct sub-millisecond touch, scroll, and key injection. */
object ScrcpyControlCodec {
    const val TypeInjectKeycode: Byte = 0
    const val TypeInjectText: Byte = 1
    const val TypeInjectTouch: Byte = 2
    const val TypeInjectScroll: Byte = 3
    const val TypeBackOrScreenOn: Byte = 4
    private const val KeyActionDown: Byte = 0
    private const val KeyActionUp: Byte = 1
    private const val PrimaryButton: Int = 1

    fun injectTouch(
        action: TouchAction,
        pointerId: Long,
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): ByteArray {
        require(screenWidth in 1..65535 && screenHeight in 1..65535) {
            "Screen bounds out of range: ${screenWidth}x$screenHeight"
        }
        val clampedX = x.coerceIn(0, screenWidth - 1)
        val clampedY = y.coerceIn(0, screenHeight - 1)
        val pressure: Short = if (action == TouchAction.Up) 0 else 0xFFFF.toShort()
        val buttons = if (action == TouchAction.Up) 0 else PrimaryButton
        return ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN).apply {
            put(TypeInjectTouch)
            put(action.androidAction.toByte())
            putLong(pointerId)
            putInt(clampedX)
            putInt(clampedY)
            putShort(screenWidth.toShort())
            putShort(screenHeight.toShort())
            putShort(pressure)
            putInt(PrimaryButton)
            putInt(buttons)
        }.array()
    }

    fun injectKey(keyCode: Int, down: Boolean, repeat: Int = 0, metaState: Int = 0): ByteArray =
        ByteBuffer.allocate(14).order(ByteOrder.BIG_ENDIAN).apply {
            put(TypeInjectKeycode)
            put(if (down) KeyActionDown else KeyActionUp)
            putInt(keyCode)
            putInt(repeat)
            putInt(metaState)
        }.array()

    fun injectKeyPress(keyCode: Int): List<ByteArray> = listOf(
        injectKey(keyCode, down = true),
        injectKey(keyCode, down = false),
    )

    fun injectText(text: String): ByteArray {
        val utf8 = text.toByteArray(StandardCharsets.UTF_8)
        require(utf8.size <= 300) { "scrcpy injectText payload exceeds 300 bytes" }
        return ByteBuffer.allocate(5 + utf8.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(TypeInjectText)
            putInt(utf8.size)
            put(utf8)
        }.array()
    }

    fun injectScroll(
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        horizontal: Float,
        vertical: Float,
    ): ByteArray {
        require(screenWidth in 1..65535 && screenHeight in 1..65535) {
            "Screen bounds out of range: ${screenWidth}x$screenHeight"
        }
        return ByteBuffer.allocate(21).order(ByteOrder.BIG_ENDIAN).apply {
            put(TypeInjectScroll)
            putInt(x.coerceIn(0, screenWidth - 1))
            putInt(y.coerceIn(0, screenHeight - 1))
            putShort(screenWidth.toShort())
            putShort(screenHeight.toShort())
            putShort(floatToFixed16(horizontal))
            putShort(floatToFixed16(vertical))
            putInt(0)
        }.array()
    }

    fun backOrScreenOn(down: Boolean): ByteArray = byteArrayOf(
        TypeBackOrScreenOn,
        if (down) KeyActionDown else KeyActionUp,
    )

    private fun floatToFixed16(value: Float): Short =
        (value.coerceIn(-1f, 1f) * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
}

/** Translates Android KEYCODE_* names or numeric strings to Android KeyEvent integer codes. */
object AndroidKeyCodes {
    private val NamedCodes = mapOf(
        "KEYCODE_HOME" to 3,
        "KEYCODE_BACK" to 4,
        "KEYCODE_DPAD_UP" to 19,
        "KEYCODE_DPAD_DOWN" to 20,
        "KEYCODE_DPAD_LEFT" to 21,
        "KEYCODE_DPAD_RIGHT" to 22,
        "KEYCODE_DPAD_CENTER" to 23,
        "KEYCODE_VOLUME_UP" to 24,
        "KEYCODE_VOLUME_DOWN" to 25,
        "KEYCODE_POWER" to 26,
        "KEYCODE_TAB" to 61,
        "KEYCODE_SPACE" to 62,
        "KEYCODE_ENTER" to 66,
        "KEYCODE_DEL" to 67,
        "KEYCODE_MENU" to 82,
        "KEYCODE_ESCAPE" to 111,
        "KEYCODE_FORWARD_DEL" to 112,
        "KEYCODE_WAKEUP" to 224,
    )

    fun resolve(keyCode: String): Int? =
        keyCode.toIntOrNull()?.takeIf { it in 0..512 } ?: NamedCodes[keyCode.uppercase()]
}
