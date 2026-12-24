package dev.shibasis.reaktor.struct.wire

import dev.shibasis.reaktor.struct.crypto.Utf8Validator
import dev.shibasis.reaktor.struct.memory.LittleEndianOps
import dev.shibasis.reaktor.struct.memory.alignUpLong
import dev.shibasis.reaktor.struct.memory.bytesAllZero
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.SlotKind
import dev.shibasis.reaktor.struct.spec.StructSpec

internal enum class TextLayout(val lengthOffset: Int, val dataOffset: Int, val inlineLimit: Int) {
    FIELD(0, 4, StructSpec.STR_INLINE_MAX),
    ANY(4, 8, StructSpec.ANY_STR_INLINE_MAX),
}
internal data class Elements(val offset: Int, val length: Int, val stride: Int)

internal class ImagePayload(
    private val image: ByteArray,
    private val header: ImageHeader,
    private val owned: OwnershipBitmap,
) {
    private val interned = if (header.features and StructSpec.FEAT_STRING_INTERN_POOL != 0) InternedLengths() else null

    fun verifyText(slot: Int, kind: SlotKind, layout: TextLayout) {
        val length = LittleEndianOps.getU32(image, slot + layout.lengthOffset)
        val data = slot + layout.dataOffset
        if (length <= layout.inlineLimit) {
            val size = length.toInt()
            zero(data + size, layout.inlineLimit - size)
            if (kind == SlotKind.STR) verifyUtf8(data, size)
        } else {
            verifyHeapText(slot, kind, layout, length)
        }
    }

    private fun verifyHeapText(slot: Int, kind: SlotKind, layout: TextLayout, length: Long) {
        val at = reference(slot + 12)
        val padded = alignUpLong(length, 8)
        if (!inImage(at, padded)) rejectWire(RsStatus.ERR_BAD_STRING_BOUNDS, slot.toLong())
        val prefix = slot + layout.dataOffset
        if (!prefixMatches(prefix, at.toInt(), layout)) rejectWire(RsStatus.ERR_PREFIX_MISMATCH, prefix.toLong())
        val pool = interned.takeIf { kind == SlotKind.STR && layout == TextLayout.FIELD }
        val previousLength = pool?.get(at)
        if (previousLength != null && previousLength >= 0) {
            if (previousLength != length) rejectWire(RsStatus.ERR_OVERLAP_OWNERSHIP, at)
            return
        }
        claim(at, padded)
        zero((at + length).toInt(), (padded - length).toInt())
        if (kind == SlotKind.STR) verifyUtf8(at.toInt(), length.toInt())
        pool?.put(at, length)
    }

    private fun prefixMatches(prefix: Int, at: Int, layout: TextLayout): Boolean = when (layout) {
        TextLayout.ANY -> LittleEndianOps.getI32(image, prefix) == LittleEndianOps.getI32(image, at)
        TextLayout.FIELD -> LittleEndianOps.getI64(image, prefix) == LittleEndianOps.getI64(image, at)
    }

    private fun verifyUtf8(at: Int, length: Int) {
        val bad = Utf8Validator.findInvalidOffset(image, at, length)
        if (bad >= 0) rejectWire(RsStatus.ERR_INVALID_UTF8, at.toLong() + bad)
    }

    fun compareKeys(first: Int, second: Int): Int {
        val firstLength = LittleEndianOps.getI32(image, first)
        val secondLength = LittleEndianOps.getI32(image, second)
        val firstBytes = keyBytes(first, firstLength)
        val secondBytes = keyBytes(second, secondLength)
        if (firstBytes == secondBytes) return firstLength.compareTo(secondLength)
        for (index in 0 until minOf(firstLength, secondLength)) {
            val comparison = image[firstBytes + index].toUByte().compareTo(image[secondBytes + index].toUByte())
            if (comparison != 0) return comparison
        }
        return firstLength.compareTo(secondLength)
    }

    private fun keyBytes(offset: Int, length: Int): Int =
        if (length <= StructSpec.STR_INLINE_MAX) offset + 4 else reference(offset + 12).toInt()

    fun rowOffset(site: Int, size: Int, alignment: Int): Int {
        val at = reference(site)
        if (!inImage(at, size.toLong()) || at % alignment != 0L) rejectWire(RsStatus.ERR_BAD_REF, site.toLong())
        claim(at, size.toLong())
        return at.toInt()
    }

    fun elements(site: Int, size: Int, alignment: Int): Elements {
        val at = reference(site)
        val arrayHeader = at - StructSpec.ARR_SIZE_BYTES
        if (!inImage(arrayHeader, StructSpec.ARR_SIZE_BYTES.toLong()) || at % alignment != 0L) {
            rejectWire(RsStatus.ERR_BAD_REF, site.toLong())
        }
        val count = LittleEndianOps.getU32(image, arrayHeader.toInt() + StructSpec.ARR_OFF_LENGTH)
        val capacity = LittleEndianOps.getU32(image, arrayHeader.toInt() + StructSpec.ARR_OFF_CAPACITY)
        if (size <= 0 || capacity > (header.length - at) / size) {
            rejectWire(RsStatus.ERR_BAD_ARRAY, arrayHeader)
        }
        val padded = alignUpLong(capacity * size, 8)
        if (count > capacity || padded > header.length - at) rejectWire(RsStatus.ERR_BAD_ARRAY, arrayHeader)
        claim(arrayHeader, StructSpec.ARR_SIZE_BYTES + padded)
        val used = count * size
        zero((at + used).toInt(), (padded - used).toInt())
        return Elements(at.toInt(), count.toInt(), size)
    }

    fun zero(offset: Int, length: Int, status: RsStatus = RsStatus.ERR_NONZERO_PADDING) {
        if (!bytesAllZero(image, offset, length)) rejectWire(status, offset.toLong())
    }

    private fun reference(site: Int): Long {
        val at = LittleEndianOps.getU32(image, site) * 8L
        if (at == 0L) rejectWire(RsStatus.ERR_BAD_REF, site.toLong())
        return at
    }

    private fun inImage(offset: Long, size: Long): Boolean =
        offset in StructSpec.HDR_SIZE_BYTES.toLong()..header.length.toLong() && size <= header.length - offset

    private fun claim(offset: Long, size: Long) {
        if (!owned.claim(offset, size)) rejectWire(RsStatus.ERR_OVERLAP_OWNERSHIP, offset)
    }
}

/**
 * Zero-boxing open-addressed `Long -> Long` map for `FEAT_STRING_INTERN_POOL` validation.
 * Key 0L is sentinel empty (all valid string heap offsets are >= HDR_SIZE_BYTES = 64).
 */
private class InternedLengths(initialCap: Int = 256) {
    private var keys = LongArray(initialCap)
    private var lengths = LongArray(initialCap)
    private var mask = initialCap - 1
    private var size = 0
    private var resizeAt = (initialCap * 7) / 10

    fun get(key: Long): Long {
        var slot = mix(key) and mask
        while (true) {
            val k = keys[slot]
            if (k == key) return lengths[slot]
            if (k == 0L) return -1L
            slot = (slot + 1) and mask
        }
    }

    fun put(key: Long, value: Long) {
        if (size >= resizeAt) rehash()
        var slot = mix(key) and mask
        while (true) {
            val k = keys[slot]
            if (k == 0L) {
                keys[slot] = key
                lengths[slot] = value
                size++
                return
            }
            if (k == key) {
                lengths[slot] = value
                return
            }
            slot = (slot + 1) and mask
        }
    }

    private fun rehash() {
        val oldK = keys
        val oldV = lengths
        val newCap = oldK.size * 2
        keys = LongArray(newCap)
        lengths = LongArray(newCap)
        mask = newCap - 1
        resizeAt = (newCap * 7) / 10
        for (i in oldK.indices) {
            val k = oldK[i]
            if (k != 0L) {
                var slot = mix(k) and mask
                while (keys[slot] != 0L) slot = (slot + 1) and mask
                keys[slot] = k
                lengths[slot] = oldV[i]
            }
        }
    }

    private fun mix(x: Long): Int {
        var h = x xor (x ushr 33)
        h *= -0xae502812aa7333L
        h = h xor (h ushr 33)
        return h.toInt()
    }
}
