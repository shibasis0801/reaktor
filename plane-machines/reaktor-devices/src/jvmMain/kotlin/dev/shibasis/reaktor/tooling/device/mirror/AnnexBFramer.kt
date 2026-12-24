package dev.shibasis.reaktor.tooling.device.mirror

import java.io.ByteArrayOutputStream

enum class NalUnitType(val code: Int) {
    NonIdrSlice(1),
    IdrSlice(5),
    Sei(6),
    Sps(7),
    Pps(8),
    Aud(9),
    Other(-1),
    ;

    companion object {
        fun fromHeaderByte(header: Byte): NalUnitType {
            val code = header.toInt() and 0x1F
            return entries.firstOrNull { it.code == code } ?: Other
        }
    }
}

class AnnexBNalUnit(
    val type: NalUnitType,
    val payload: ByteArray,
)

data class SpsInfo(
    val profileIdc: Int,
    val levelIdc: Int,
    val width: Int,
    val height: Int,
)

/** Incremental Annex-B H.264 NAL unit extractor supporting 3-byte and 4-byte start codes. */
class AnnexBFramer(private val maxBufferBytes: Int = 4 * 1024 * 1024) {
    private var pending = ByteArray(0)
    private var pendingSize = 0

    fun push(chunk: ByteArray, length: Int = chunk.size): List<AnnexBNalUnit> {
        require(length in 0..chunk.size) { "Chunk length $length out of bounds ${chunk.size}" }
        if (length == 0) return emptyList()
        append(chunk, length)
        return extractCompleteUnits()
    }

    fun flush(): List<AnnexBNalUnit> {
        if (pendingSize == 0) return emptyList()
        val start = findStartCode(pending, 0, pendingSize)
        if (start == null) {
            pendingSize = 0
            return emptyList()
        }
        val payloadStart = start.offset + start.prefixLength
        val unit = buildUnit(pending, payloadStart, pendingSize)
        pendingSize = 0
        return listOfNotNull(unit)
    }

    fun reset() {
        pendingSize = 0
    }

    private fun append(chunk: ByteArray, length: Int) {
        val required = pendingSize + length
        require(required <= maxBufferBytes) { "Annex-B buffer exceeded $maxBufferBytes bytes" }
        if (required > pending.size) {
            val grown = ByteArray(maxOf(required, maxOf(pending.size * 2, 16 * 1024)))
            System.arraycopy(pending, 0, grown, 0, pendingSize)
            pending = grown
        }
        System.arraycopy(chunk, 0, pending, pendingSize, length)
        pendingSize = required
    }

    private fun extractCompleteUnits(): List<AnnexBNalUnit> {
        val units = mutableListOf<AnnexBNalUnit>()
        var current = findStartCode(pending, 0, pendingSize) ?: return emptyList()
        while (true) {
            val payloadStart = current.offset + current.prefixLength
            val next = findStartCode(pending, payloadStart, pendingSize) ?: break
            buildUnit(pending, payloadStart, next.offset)?.let(units::add)
            current = next
        }
        compactFrom(current.offset)
        return units
    }

    private fun compactFrom(offset: Int) {
        if (offset <= 0) return
        val remaining = pendingSize - offset
        if (remaining > 0) System.arraycopy(pending, offset, pending, 0, remaining)
        pendingSize = remaining
    }

    private fun buildUnit(buffer: ByteArray, from: Int, to: Int): AnnexBNalUnit? {
        if (to <= from) return null
        val payload = buffer.copyOfRange(from, to)
        return AnnexBNalUnit(NalUnitType.fromHeaderByte(payload[0]), payload)
    }

    private data class StartCode(val offset: Int, val prefixLength: Int)

    private fun findStartCode(buffer: ByteArray, from: Int, limit: Int): StartCode? {
        var i = from
        while (i + 2 < limit) {
            if (buffer[i].toInt() == 0 && buffer[i + 1].toInt() == 0) {
                if (buffer[i + 2].toInt() == 1) return StartCode(i, 3)
                if (i + 3 < limit && buffer[i + 2].toInt() == 0 && buffer[i + 3].toInt() == 1) {
                    return StartCode(i, 4)
                }
            }
            i++
        }
        return null
    }
}

/** Parses an H.264 Sequence Parameter Set (SPS) NAL payload to recover exact coded dimensions. */
object H264SpsParser {
    private val HighProfiles = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134)

    fun parse(nalPayload: ByteArray): SpsInfo? {
        if (nalPayload.size < 4 || NalUnitType.fromHeaderByte(nalPayload[0]) != NalUnitType.Sps) return null
        val rbsp = stripEmulationPrevention(nalPayload, startOffset = 1)
        return runCatching { parseRbsp(BitCursor(rbsp)) }.getOrNull()
    }

    private fun parseRbsp(bits: BitCursor): SpsInfo? {
        val profileIdc = bits.readBits(8)
        bits.skipBits(8)
        val levelIdc = bits.readBits(8)
        bits.readUe()
        val chroma = readChromaAndScaling(bits, profileIdc)
        bits.readUe()
        skipOrderCount(bits)
        bits.readUe()
        bits.skipBits(1)
        val widthMbs = bits.readUe() + 1
        val heightMapUnits = bits.readUe() + 1
        val frameMbsOnly = bits.readBits(1)
        if (frameMbsOnly == 0) bits.skipBits(1)
        bits.skipBits(1)
        val crop = readCropping(bits, chroma, frameMbsOnly)
        val width = widthMbs * 16 - crop.horizontal
        val height = (2 - frameMbsOnly) * heightMapUnits * 16 - crop.vertical
        if (width <= 0 || height <= 0) return null
        return SpsInfo(profileIdc, levelIdc, width, height)
    }

    private fun readChromaAndScaling(bits: BitCursor, profileIdc: Int): Int {
        if (profileIdc !in HighProfiles) return 1
        val chromaFormatIdc = bits.readUe()
        if (chromaFormatIdc == 3) bits.skipBits(1)
        bits.readUe()
        bits.readUe()
        bits.skipBits(1)
        if (bits.readBits(1) == 1) skipScalingLists(bits, if (chromaFormatIdc != 3) 8 else 12)
        return chromaFormatIdc
    }

    private fun skipScalingLists(bits: BitCursor, count: Int) {
        for (index in 0 until count) {
            if (bits.readBits(1) == 0) continue
            val size = if (index < 6) 16 else 64
            var last = 8
            var next = 8
            repeat(size) {
                if (next != 0) next = (last + bits.readSe() + 256) % 256
                last = if (next == 0) last else next
            }
        }
    }

    private fun skipOrderCount(bits: BitCursor) {
        when (bits.readUe()) {
            0 -> bits.readUe()
            1 -> {
                bits.skipBits(1)
                bits.readSe()
                bits.readSe()
                val numRef = bits.readUe()
                repeat(numRef) { bits.readSe() }
            }
        }
    }

    private data class CropDelta(val horizontal: Int, val vertical: Int)

    private fun readCropping(bits: BitCursor, chromaFormatIdc: Int, frameMbsOnly: Int): CropDelta {
        if (bits.readBits(1) == 0) return CropDelta(0, 0)
        val left = bits.readUe()
        val right = bits.readUe()
        val top = bits.readUe()
        val bottom = bits.readUe()
        val cropUnitX = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
        val subHeightC = if (chromaFormatIdc == 1) 2 else 1
        val cropUnitY = (if (chromaFormatIdc == 0) 1 else subHeightC) * (2 - frameMbsOnly)
        return CropDelta((left + right) * cropUnitX, (top + bottom) * cropUnitY)
    }

    internal fun stripEmulationPrevention(data: ByteArray, startOffset: Int = 0): ByteArray {
        val output = ByteArrayOutputStream(data.size)
        var zeros = 0
        for (i in startOffset until data.size) {
            val value = data[i].toInt() and 0xFF
            if (zeros == 2 && value == 0x03) {
                zeros = 0
                continue
            }
            output.write(value)
            zeros = if (value == 0) zeros + 1 else 0
        }
        return output.toByteArray()
    }
}

private class BitCursor(private val bytes: ByteArray) {
    private var bitOffset = 0

    fun skipBits(count: Int) {
        bitOffset += count
        require(bitOffset <= bytes.size * 8) { "Unexpected end of SPS bitstream" }
    }

    fun readBits(count: Int): Int {
        var result = 0
        repeat(count) {
            require(bitOffset < bytes.size * 8) { "Unexpected end of SPS bitstream" }
            val byteIndex = bitOffset ushr 3
            val shift = 7 - (bitOffset and 7)
            result = (result shl 1) or ((bytes[byteIndex].toInt() ushr shift) and 1)
            bitOffset++
        }
        return result
    }

    fun readUe(): Int {
        var zeros = 0
        while (readBits(1) == 0) {
            zeros++
            require(zeros < 31) { "Invalid Exp-Golomb code" }
        }
        if (zeros == 0) return 0
        return ((1 shl zeros) - 1) + readBits(zeros)
    }

    fun readSe(): Int {
        val code = readUe()
        return if ((code and 1) == 1) (code + 1) ushr 1 else -(code ushr 1)
    }
}
