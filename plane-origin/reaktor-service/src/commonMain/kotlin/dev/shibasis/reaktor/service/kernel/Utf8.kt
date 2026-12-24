package dev.shibasis.reaktor.service.kernel

private const val REPLACEMENT = 0xFFFD

private val Continuations = 0x80..0xBF
private val AfterE0 = 0xA0..0xBF
private val AfterED = 0x80..0x9F
private val AfterF0 = 0x90..0xBF
private val AfterF4 = 0x80..0x8F

/** The UTF-8 bytes of this string, each lone surrogate encoded as U+FFFD alike on every platform. */
internal fun String.utf8(): ByteArray {
    var size = 0
    forEachUtf8Byte { size++ }
    val bytes = ByteArray(size)
    var at = 0
    forEachUtf8Byte { bytes[at++] = it.toByte() }
    return bytes
}

/** Calls [action] with each byte of this string's UTF-8 encoding, a lone surrogate standing for U+FFFD. */
internal inline fun String.forEachUtf8Byte(action: (Int) -> Unit) {
    var at = 0
    while (at < length) {
        val scalar = scalarAt(at)
        val size = utf8Size(scalar)
        for (index in 0 until size) action(utf8Byte(scalar, size, index))
        at += if (scalar > 0xFFFF) 2 else 1
    }
}

/** The Unicode scalar value at [at]: a surrogate pair's code point, or U+FFFD for a lone surrogate. */
internal fun String.scalarAt(at: Int): Int {
    val first = this[at]
    if (first.isHighSurrogate() && at + 1 < length && this[at + 1].isLowSurrogate()) {
        val high = first.code - Char.MIN_HIGH_SURROGATE.code
        val low = this[at + 1].code - Char.MIN_LOW_SURROGATE.code
        return 0x10000 + (high shl 10) + low
    }
    return if (first.isSurrogate()) REPLACEMENT else first.code
}

internal fun utf8Size(scalar: Int): Int = when {
    scalar < 0x80 -> 1
    scalar < 0x800 -> 2
    scalar < 0x10000 -> 3
    else -> 4
}

/** Byte [index] of the [size]-byte UTF-8 encoding of [scalar]: a lead byte, then six payload bits per byte. */
internal fun utf8Byte(scalar: Int, size: Int, index: Int): Int {
    val shifted = scalar shr (6 * (size - 1 - index))
    if (index > 0) return 0x80 or (shifted and 0x3F)
    return when (size) {
        1 -> scalar
        2 -> 0xC0 or shifted
        3 -> 0xE0 or shifted
        else -> 0xF0 or shifted
    }
}

/**
 * True when these bytes are well-formed UTF-8 as Unicode table 3-7 defines it: no overlong forms,
 * surrogates, code points above U+10FFFF, stray continuation bytes or truncated sequences.
 */
internal fun ByteArray.isWellFormedUtf8(): Boolean {
    var at = 0
    while (at in indices) at = sequenceEnd(at)
    return at == size
}

/** The index after the well-formed sequence that starts at [start], or -1 when none starts there. */
private fun ByteArray.sequenceEnd(start: Int): Int {
    val lead = unsigned(start)
    if (lead < 0x80) return start + 1
    val end = start + 1 + following(lead)
    if (end == start + 1 || end > size || unsigned(start + 1) !in secondByte(lead)) return -1
    for (at in start + 2 until end) {
        if (unsigned(at) !in Continuations) return -1
    }
    return end
}

private fun ByteArray.unsigned(at: Int): Int = this[at].toInt() and 0xFF

private fun following(lead: Int): Int = when (lead) {
    in 0xC2..0xDF -> 1
    in 0xE0..0xEF -> 2
    in 0xF0..0xF4 -> 3
    else -> 0
}

private fun secondByte(lead: Int): IntRange = when (lead) {
    0xE0 -> AfterE0
    0xED -> AfterED
    0xF0 -> AfterF0
    0xF4 -> AfterF4
    else -> Continuations
}
