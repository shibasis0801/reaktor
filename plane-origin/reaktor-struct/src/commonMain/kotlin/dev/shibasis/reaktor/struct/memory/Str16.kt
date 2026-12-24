package dev.shibasis.reaktor.struct.memory

import dev.shibasis.reaktor.struct.spec.StructSpec

object Str16 {
    fun read(image: ByteArray, slotOff: Int): String {
        val n = LittleEndianOps.getI32(image, slotOff)
        if (n <= StructSpec.STR_INLINE_MAX) {
            return image.decodeToString(slotOff + 4, slotOff + 4 + n)
        }
        val at = (LittleEndianOps.getU32(image, slotOff + 12) * 8L).toInt()
        return image.decodeToString(at, at + n)
    }

    fun encodeInlineKey(value: String): Pair<Long, Long> {
        val b = value.encodeToByteArray()
        require(b.size <= StructSpec.STR_INLINE_MAX) { "Inline Str16 key must be <= 12 UTF-8 bytes" }
        val tmp = ByteArray(16)
        LittleEndianOps.putI32(tmp, 0, b.size)
        b.copyInto(tmp, 4)
        return LittleEndianOps.getI64(tmp, 0) to LittleEndianOps.getI64(tmp, 8)
    }

    /** Rewritten at compile time by `reaktor-compiler-plugin` into `eqWords(image, slotOff, k0, k1)`. */
    fun eqConst(image: ByteArray, slotOff: Int, literal: String): Boolean {
        val (k0, k1) = encodeInlineKey(literal)
        return LittleEndianOps.eqStr16(image, slotOff, k0, k1)
    }

    fun eqWords(image: ByteArray, slotOff: Int, k0: Long, k1: Long): Boolean =
        LittleEndianOps.eqStr16(image, slotOff, k0, k1)

    /** 32-bit four-word Str16 equality used by JS/Wasm lowering to avoid 64-bit BigInt allocations. */
    fun eqWords32(
        image: ByteArray,
        slotOff: Int,
        w0: Int,
        w1: Int,
        w2: Int,
        w3: Int,
    ): Boolean =
        LittleEndianOps.getI32(image, slotOff) == w0 &&
            LittleEndianOps.getI32(image, slotOff + 4) == w1 &&
            LittleEndianOps.getI32(image, slotOff + 8) == w2 &&
            LittleEndianOps.getI32(image, slotOff + 12) == w3
}

fun readBytes16(image: ByteArray, slotOff: Int): ByteArray {
    val n = LittleEndianOps.getI32(image, slotOff)
    if (n <= StructSpec.STR_INLINE_MAX) {
        return image.copyOfRange(slotOff + 4, slotOff + 4 + n)
    }
    val at = (LittleEndianOps.getU32(image, slotOff + 12) * 8L).toInt()
    return image.copyOfRange(at, at + n)
}
