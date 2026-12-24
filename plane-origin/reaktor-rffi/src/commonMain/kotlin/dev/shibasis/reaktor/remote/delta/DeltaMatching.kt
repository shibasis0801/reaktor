package dev.shibasis.reaktor.remote.delta

import dev.shibasis.reaktor.remote.protocol.WireBytes

internal object DeltaMatching {
    private const val WORD = 8
    private const val MIN_MATCH = 32
    private const val INDEX_WORDS = 262_144

    fun diff(base: ByteArray, result: ByteArray, digest: (ByteArray) -> ByteArray): DeltaProgram? {
        if (!canMatch(base) || !canMatch(result)) return null
        val steps = MatchScan(base, result, index(base)).scan() ?: return null
        val poolSize = steps.filterIsInstance<DeltaOp.Literal>().sumOf { it.length }
        val pool = ByteArray(poolSize)
        var cursor = 0
        for (step in steps) {
            if (step is DeltaOp.Literal) result.copyInto(pool, step.source.toInt(), cursor, cursor + step.length)
            if (step !is DeltaOp.Reloc) cursor += step.length
        }
        return DeltaProgram(base.size.toLong(), result.size.toLong(), digest(base), digest(result), steps, pool)
    }

    private fun canMatch(bytes: ByteArray): Boolean =
        bytes.size.toLong() in 64..DeltaProgram.MAX_IMAGE_BYTES && bytes.size % WORD == 0

    private fun index(base: ByteArray): Map<Long, Int> {
        val positions = HashMap<Long, Int>()
        val stride = ((base.size / WORD + INDEX_WORDS - 1) / INDEX_WORDS) * WORD
        for (offset in base.indices step stride) {
            positions.getOrPut(WireBytes.i64(base, offset)) { offset }
        }
        return positions
    }

    private class MatchScan(val base: ByteArray, val result: ByteArray, val positions: Map<Long, Int>) {
        private val operations = mutableListOf<DeltaOp>()
        private var literalBytes = 0
        private var position = 0
        private var literalStart = 0
        private var copyShift = 0

        fun scan(): List<DeltaOp>? {
            while (position < result.size) {
                val match = matchAtPosition()
                if (match == null) {
                    position += WORD
                    continue
                }
                flushLiteral()
                operations.add(match)
                position += match.length
                literalStart = position
                if (!isCompact()) return null
            }
            flushLiteral()
            return operations.takeIf { isCompact() }
        }

        private fun isCompact(): Boolean = operations.size <= DeltaProgram.MAX_OPERATIONS &&
            DeltaEncoding.HEADER_BYTES + operations.size.toLong() * DeltaEncoding.OP_BYTES + literalBytes < result.size

        private fun matchAtPosition(): DeltaOp? {
            val word = WireBytes.i64(result, position)
            val shifted = position + copyShift
            val shiftedCount = if (shifted in base.indices) matchingBytes(shifted) else 0
            val indexed = positions[word]
            val count = if (indexed == null || shiftedCount >= MIN_MATCH) 0 else matchingBytes(indexed)
            val zeros = if (word == 0L) zeroBytes() else 0
            val copied = maxOf(shiftedCount, count)
            if (maxOf(copied, zeros) < MIN_MATCH) return null
            if (zeros >= copied) return DeltaOp.Zero(zeros)
            val source = if (shiftedCount >= count) shifted else requireNotNull(indexed)
            copyShift = source - position
            return DeltaOp.Copy(source.toLong(), copied)
        }

        private fun matchingBytes(source: Int): Int {
            var count = 0
            while (source + count < base.size && position + count < result.size &&
                WireBytes.i64(base, source + count) == WireBytes.i64(result, position + count)
            ) {
                count += WORD
            }
            return count
        }

        private fun zeroBytes(): Int {
            var count = 0
            while (position + count < result.size && WireBytes.i64(result, position + count) == 0L) count += WORD
            return count
        }

        private fun flushLiteral() {
            if (literalStart == position) return
            val length = position - literalStart
            operations.add(DeltaOp.Literal(literalBytes.toLong(), length))
            literalBytes += length
        }
    }
}
