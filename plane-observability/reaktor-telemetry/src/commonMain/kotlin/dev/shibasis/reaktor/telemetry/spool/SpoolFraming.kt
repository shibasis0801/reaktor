package dev.shibasis.reaktor.telemetry.spool

import dev.shibasis.reaktor.core.digest.Sha256

/**
 * Pure-KMP CRC32C (Castagnoli, reflected polynomial `0x82F63B78`) and frame codec for
 * crash-recoverable append-only telemetry spool segments.
 */
object Crc32c {
    private val table: IntArray = IntArray(256) { index ->
        var crc = index
        repeat(8) {
            crc = if ((crc and 1) != 0) (crc ushr 1) xor POLYNOMIAL else crc ushr 1
        }
        crc
    }

    fun compute(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "Invalid CRC32C slice offset=$offset length=$length size=${bytes.size}"
        }
        var crc = -1
        for (index in offset until offset + length) {
            val lookup = (crc xor (bytes[index].toInt() and 0xFF)) and 0xFF
            crc = (crc ushr 8) xor table[lookup]
        }
        return crc.inv()
    }

    private const val POLYNOMIAL: Int = 0x82F63B78.toInt()
}

data class SpooledFrame(
    val timestampMillis: Long,
    val body: String,
    val digest: String,
)

data class DecodedSegment(
    val frames: List<SpooledFrame>,
    val validByteLength: Int,
    val corruptedTailBytes: Int,
)

/**
 * Binary frame layout:
 * `[magic:4][timestampMillis:8][payloadLength:4][payload:N][crc32c:4]`
 * where `crc32c` covers `[timestampMillis || payloadLength || payload]`.
 */
object SpoolFraming {
    private const val MAGIC: Int = 0x524B5350
    private const val HEADER_BYTES: Int = 16
    private const val FOOTER_BYTES: Int = 4
    private const val MAX_FRAME_PAYLOAD_BYTES: Int = 8 * 1024 * 1024

    /** True when a frame carrying [payloadBytes] bytes can be encoded and takes at most [limitBytes]. */
    fun fits(payloadBytes: Int, limitBytes: Long): Boolean =
        payloadBytes <= MAX_FRAME_PAYLOAD_BYTES && HEADER_BYTES + FOOTER_BYTES + payloadBytes.toLong() <= limitBytes

    fun encode(timestampMillis: Long, body: String): ByteArray = encode(timestampMillis, body.encodeToByteArray())

    fun encode(timestampMillis: Long, payload: ByteArray): ByteArray {
        require(payload.size <= MAX_FRAME_PAYLOAD_BYTES) {
            "Batch payload exceeds maximum frame size (${payload.size} > $MAX_FRAME_PAYLOAD_BYTES)"
        }
        val frame = ByteArray(HEADER_BYTES + payload.size + FOOTER_BYTES)
        writeInt(frame, 0, MAGIC)
        writeLong(frame, 4, timestampMillis)
        writeInt(frame, 12, payload.size)
        payload.copyInto(frame, destinationOffset = HEADER_BYTES)
        val crc = Crc32c.compute(frame, offset = 4, length = 12 + payload.size)
        writeInt(frame, HEADER_BYTES + payload.size, crc)
        return frame
    }

    fun decodeAll(segmentBytes: ByteArray): DecodedSegment {
        val frames = mutableListOf<SpooledFrame>()
        var offset = 0
        while (offset < segmentBytes.size) {
            val decoded = decodeSingle(segmentBytes, offset) ?: break
            frames += decoded.frame
            offset = decoded.nextOffset
        }
        return DecodedSegment(
            frames = frames,
            validByteLength = offset,
            corruptedTailBytes = segmentBytes.size - offset,
        )
    }

    private fun decodeSingle(bytes: ByteArray, offset: Int): SingleDecode? {
        if (bytes.size - offset < HEADER_BYTES + FOOTER_BYTES) return null
        if (readInt(bytes, offset) != MAGIC) return null
        val timestampMillis = readLong(bytes, offset + 4)
        val payloadLength = readInt(bytes, offset + 12)
        if (payloadLength < 0 || payloadLength > MAX_FRAME_PAYLOAD_BYTES) return null
        val frameEnd = offset.toLong() + HEADER_BYTES + payloadLength + FOOTER_BYTES
        if (frameEnd > bytes.size.toLong()) return null
        val expectedCrc = readInt(bytes, offset + HEADER_BYTES + payloadLength)
        val actualCrc = Crc32c.compute(bytes, offset = offset + 4, length = 12 + payloadLength)
        if (expectedCrc != actualCrc) return null
        val payload = bytes.copyOfRange(offset + HEADER_BYTES, offset + HEADER_BYTES + payloadLength)
        val body = payload.decodeToString()
        return SingleDecode(
            frame = SpooledFrame(timestampMillis, body, BatchDigest.of(payload)),
            nextOffset = frameEnd.toInt(),
        )
    }

    private fun writeInt(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }

    private fun readInt(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xFF) shl 24) or
            ((source[offset + 1].toInt() and 0xFF) shl 16) or
            ((source[offset + 2].toInt() and 0xFF) shl 8) or
            (source[offset + 3].toInt() and 0xFF)

    private fun writeLong(target: ByteArray, offset: Int, value: Long) {
        writeInt(target, offset, (value ushr 32).toInt())
        writeInt(target, offset + 4, value.toInt())
    }

    private fun readLong(source: ByteArray, offset: Int): Long =
        (readInt(source, offset).toLong() shl 32) or (readInt(source, offset + 4).toLong() and 0xFFFFFFFFL)

    private data class SingleDecode(val frame: SpooledFrame, val nextOffset: Int)
}

internal object BatchDigest {
    fun of(text: String): String = Sha256.hex(text)

    fun of(input: ByteArray): String = Sha256.hex(input)
}
