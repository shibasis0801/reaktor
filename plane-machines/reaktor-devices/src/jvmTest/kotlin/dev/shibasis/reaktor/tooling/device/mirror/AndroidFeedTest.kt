package dev.shibasis.reaktor.tooling.device.mirror

import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.state.tla
import dev.shibasis.reaktor.tooling.device.DeviceInput
import dev.shibasis.reaktor.tooling.device.InputKind
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidFeedTest {

    @Test
    fun feedLifecycleStateMachineIsSound() {
        val exploration = FeedLifecycle.assertValid()
        val toStream = requireNotNull(exploration.shortestPath(FeedPhase.Streaming))
        assertEquals(listOf(FeedLifecycle.start, FeedLifecycle.stream), toStream.map { it.move })
        val toFallback = requireNotNull(exploration.shortestPath(FeedPhase.Fallback))
        assertEquals(listOf(FeedLifecycle.start, FeedLifecycle.degrade), toFallback.map { it.move })
        val spec = FeedLifecycle.tla(module = "FeedLifecycleSpec")
        assertTrue(spec.contains("---- MODULE FeedLifecycleSpec ----"))
    }

    @Test
    fun annexBFramerSplitsThreeAndFourByteStartCodesAcrossArbitraryChunks() {
        val framer = AnnexBFramer()
        val stream = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E,
            0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x38, 0x80.toByte(),
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(),
        )
        val emitted = mutableListOf<AnnexBNalUnit>()
        for (offset in stream.indices step 3) {
            val end = minOf(offset + 3, stream.size)
            emitted += framer.push(stream.copyOfRange(offset, end))
        }
        emitted += framer.flush()

        assertEquals(3, emitted.size)
        assertEquals(NalUnitType.Sps, emitted[0].type)
        assertEquals(NalUnitType.Pps, emitted[1].type)
        assertEquals(NalUnitType.IdrSlice, emitted[2].type)
        assertEquals(4, emitted[0].payload.size)
        assertEquals(4, emitted[1].payload.size)
        assertEquals(3, emitted[2].payload.size)
    }

    @Test
    fun spsParserDecodesCodedDimensionsAndCroppingWithEmulationPrevention() {
        // Baseline profile (66), level 4.0 (40), 1080x1920 (68x120 macroblocks, cropRight=4 -> 8px)
        val writer = BitWriter()
        writer.writeBits(66, 8) // profile_idc
        writer.writeBits(0, 8)  // constraint flags
        writer.writeBits(40, 8) // level_idc
        writer.writeUe(0)       // seq_parameter_set_id
        writer.writeUe(0)       // log2_max_frame_num_minus4
        writer.writeUe(0)       // pic_order_cnt_type
        writer.writeUe(0)       // log2_max_pic_order_cnt_lsb_minus4
        writer.writeUe(1)       // max_num_ref_frames
        writer.writeBits(0, 1)  // gaps_in_frame_num
        writer.writeUe(67)      // pic_width_in_mbs_minus1 = 68*16 = 1088
        writer.writeUe(119)     // pic_height_in_map_units_minus1 = 120*16 = 1920
        writer.writeBits(1, 1)  // frame_mbs_only_flag
        writer.writeBits(1, 1)  // direct_8x8_inference_flag
        writer.writeBits(1, 1)  // frame_cropping_flag
        writer.writeUe(0)       // crop_left
        writer.writeUe(4)       // crop_right = 4 * 2 = 8px -> 1080
        writer.writeUe(0)       // crop_top
        writer.writeUe(0)       // crop_bottom
        writer.writeBits(0, 1)  // vui_parameters_present_flag

        val rbsp = writer.toByteArray()
        val withEpb = insertEmulationPrevention(rbsp)
        val nal = byteArrayOf(0x67) + withEpb

        val parsed = assertNotNull(H264SpsParser.parse(nal))
        assertEquals(66, parsed.profileIdc)
        assertEquals(40, parsed.levelIdc)
        assertEquals(1080, parsed.width)
        assertEquals(1920, parsed.height)
    }

    @Test
    fun scrcpyVideoReaderAndControlCodecRoundTripBinaryWireProtocol() = runBlocking {
        val videoBytes = ByteArrayOutputStream().apply {
            val out = DataOutputStream(this)
            out.writeByte(0)
            val name = ByteArray(64)
            "Pixel 9".toByteArray(StandardCharsets.UTF_8).copyInto(name)
            out.write(name)
            out.write("h264".toByteArray(StandardCharsets.US_ASCII))
            out.writeInt(1080)
            out.writeInt(2400)
            // Config packet header (bit 63 set)
            out.writeLong(1L shl 63)
            out.writeInt(12)
            // Keyframe packet header (bit 62 set, PTS = 33_333 us)
            out.writeLong((1L shl 62) or 33_333L)
            out.writeInt(512)
        }.toByteArray()

        val input = DataInputStream(ByteArrayInputStream(videoBytes))
        val meta = ScrcpyVideoReader.readVideoMeta(input)
        assertEquals("Pixel 9", meta.deviceName)
        assertEquals("h264", meta.codec)
        assertEquals(1080, meta.width)
        assertEquals(2400, meta.height)

        val config = assertNotNull(ScrcpyVideoReader.readPacketHeader(input))
        assertTrue(config.configPacket)
        assertFalse(config.keyFrame)
        assertEquals(12, config.payloadSize)

        val keyframe = assertNotNull(ScrcpyVideoReader.readPacketHeader(input))
        assertFalse(keyframe.configPacket)
        assertTrue(keyframe.keyFrame)
        assertEquals(33_333L, keyframe.ptsMicros)
        assertEquals(512, keyframe.payloadSize)
        assertNull(ScrcpyVideoReader.readPacketHeader(input))

        val touch = ScrcpyControlCodec.injectTouch(TouchAction.Down, pointerId = 7L, x = 500, y = 900, screenWidth = 1080, screenHeight = 2400)
        assertEquals(32, touch.size)
        val buf = ByteBuffer.wrap(touch).order(ByteOrder.BIG_ENDIAN)
        assertEquals(ScrcpyControlCodec.TypeInjectTouch, buf.get())
        assertEquals(0.toByte(), buf.get())
        assertEquals(7L, buf.long)
        assertEquals(500, buf.int)
        assertEquals(900, buf.int)
        assertEquals(1080.toShort(), buf.short)
        assertEquals(2400.toShort(), buf.short)

        val controlOut = ByteArrayOutputStream()
        var dispatched = 0
        val sink = ScrcpyControlSink(controlOut) { dispatched++ }
        assertTrue(sink.send(DeviceInput(InputKind.Key, keyCode = "KEYCODE_ENTER"), 1080, 2400))
        assertTrue(sink.send(DeviceInput(InputKind.Text, text = "hello"), 1080, 2400))
        assertTrue(sink.injectScroll(200, 300, 1080, 2400, 0f, -0.5f))
        assertEquals(3, dispatched)
        assertTrue(controlOut.size() >= 14 * 2 + 10 + 21)
        sink.close()
        assertFalse(sink.active)
    }

    @Test
    fun scrcpyServerCommandAndFfmpegCommandValidateSafetyAndDimensions() {
        val cmd = ScrcpyServerCommand.shellCommand("2.7", "00ab12cd", FeedConfig(targetFps = 60, maxDimension = 1080))
        assertTrue(cmd.contains("video_codec=h264"))
        assertTrue(cmd.contains("max_fps=60"))
        assertTrue(cmd.contains("control=true"))
        assertFailsWith<IllegalArgumentException> {
            ScrcpyServerCommand.shellCommand("2.7; id", "00ab12cd", FeedConfig())
        }
        assertFailsWith<IllegalArgumentException> {
            ScrcpyServerCommand.socketName("../evil")
        }

        val (w, h) = FfmpegCommand.scaleToFit(1440, 3120, 1080)
        assertTrue(w % 2 == 0 && h % 2 == 0 && maxOf(w, h) <= 1080)
        val macArgs = FfmpegCommand.build("/usr/bin/ffmpeg", w, h, preferHardwareDecode = true, macOs = true)
        assertTrue("-hwaccel" in macArgs && "videotoolbox" in macArgs && "bgra" in macArgs)
        val linuxArgs = FfmpegCommand.build("/usr/bin/ffmpeg", w, h, preferHardwareDecode = true, macOs = false)
        assertFalse("videotoolbox" in linuxArgs)

        assertEquals("input tap 12 34", AdbPipeInputSink.formatInputCommand(DeviceInput(InputKind.Tap, 12, 34)))
        assertFailsWith<IllegalArgumentException> {
            AdbPipeInputSink.formatInputCommand(DeviceInput(InputKind.Key, keyCode = "KEYCODE_HOME; id"))
        }
    }

    @Test
    fun frameMetricsComputesSixtyFpsAndSubEightyMsTapLatency() {
        val metrics = FrameMetrics()
        val base = 1_000_000_000L
        val step = 16_666_667L // 60 FPS
        var lastFps = 0.0
        for (i in 0 until 60) {
            if (i == 30) metrics.markInputDispatched(base + i * step - 12_000_000L)
            val (fps, latency) = metrics.recordFrame(base + i * step)
            lastFps = fps
            if (i == 30) assertEquals(12L, latency)
        }
        assertTrue(lastFps >= 55.0, "Expected ~60 FPS, got $lastFps")
        assertEquals(60L, metrics.totalFrames)
    }

    @Test
    fun ffmpegDecoderStreamsRealH264IntoBgraFramesWhenAvailable() {
        val ffmpeg = FfmpegCommand.locate() ?: return
        val width = 64
        val height = 64
        val h264Bytes = generateSampleH264(ffmpeg, width, height, frames = 5)
        if (h264Bytes.isEmpty()) return

        val cmd = FfmpegCommand.build(ffmpeg, width, height, preferHardwareDecode = false, macOs = false)
        FfmpegDecoder(cmd, width, height).use { decoder ->
            decoder.writeH264(h264Bytes)
            decoder.finishInput()
            var decoded = 0
            while (true) {
                val frame = decoder.readNextFrame() ?: break
                assertEquals(width * height * 4, frame.size)
                decoded++
            }
            assertTrue(decoded >= 3, "Expected >= 3 decoded BGRA frames from real H.264 stream, got $decoded")
        }
    }

    private fun generateSampleH264(ffmpeg: String, width: Int, height: Int, frames: Int): ByteArray {
        val process = ProcessBuilder(
            ffmpeg, "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i", "testsrc=size=${width}x$height:rate=60",
            "-pix_fmt", "yuv420p",
            "-frames:v", frames.toString(),
            "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency", "-f", "h264", "pipe:1",
        ).start()
        val bytes = process.inputStream.readBytes()
        process.waitFor()
        return if (process.exitValue() == 0) bytes else ByteArray(0)
    }

    private fun insertEmulationPrevention(rbsp: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var zeros = 0
        for (b in rbsp) {
            val v = b.toInt() and 0xFF
            if (zeros == 2 && v <= 3) {
                out.write(0x03)
                zeros = 0
            }
            out.write(v)
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private class BitWriter {
        private val bits = mutableListOf<Int>()

        fun writeBits(value: Int, count: Int) {
            for (shift in count - 1 downTo 0) bits += (value ushr shift) and 1
        }

        fun writeUe(value: Int) {
            val codeNum = value + 1
            val bitLen = 32 - Integer.numberOfLeadingZeros(codeNum)
            repeat(bitLen - 1) { bits += 0 }
            writeBits(codeNum, bitLen)
        }

        fun toByteArray(): ByteArray {
            val byteCount = (bits.size + 7) / 8
            val out = ByteArray(byteCount)
            bits.forEachIndexed { idx, bit ->
                if (bit != 0) out[idx ushr 3] = (out[idx ushr 3].toInt() or (1 shl (7 - (idx and 7)))).toByte()
            }
            return out
        }
    }
}
