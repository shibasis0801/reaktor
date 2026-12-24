package dev.shibasis.reaktor.remote.delta

import dev.shibasis.reaktor.remote.protocol.WireBytes

class DeltaDigestMismatch(message: String) : IllegalArgumentException(message)

/** RSDLTA02 validates all ranges in 64-bit arithmetic before allocating a private candidate image. */
class DeltaProgram(
    val baseLength: Long,
    val resultLength: Long,
    baseDigest: ByteArray,
    resultDigest: ByteArray,
    operations: List<DeltaOp>,
    literals: ByteArray,
) {
    private val baseHash = baseDigest.copyOf()
    private val resultHash = resultDigest.copyOf()
    private val pool = literals.copyOf()
    private val steps = operations.toList()
    val operations: List<DeltaOp> get() = steps.toList()
    val baseDigest: ByteArray get() = baseHash.copyOf()
    val resultDigest: ByteArray get() = resultHash.copyOf()

    init {
        require(baseHash.size == 16 && resultHash.size == 16)
    }

    fun encode(): ByteArray = DeltaEncoding.encode(this, steps, pool)

    /** Output spans that cannot reuse the base at the same offset. Truncation has no output span. */
    fun changedRanges(): List<LongRange> {
        validate(MAX_IMAGE_BYTES)
        var cursor = 0L
        return buildList {
            for (step in steps) {
                if (step is DeltaOp.Reloc) {
                    add(step.offset until step.offset + step.length)
                    continue
                }
                if (step !is DeltaOp.Copy || step.source != cursor) add(cursor until cursor + step.length)
                cursor += step.length
            }
        }
    }

    internal fun validate(maxBytes: Long) {
        val limit = minOf(maxBytes, MAX_IMAGE_BYTES)
        require(baseLength in 64..limit && resultLength in 64..limit)
        require(pool.size <= limit)
        require(steps.size in 1..MAX_OPERATIONS)
        var produced = 0L
        var relocatedUntil = 0L
        for (operation in steps) {
            require(operation.length > 0)
            when (operation) {
                is DeltaOp.Copy -> range(operation.source, operation.length, baseLength)

                is DeltaOp.Literal -> range(operation.source, operation.length, pool.size.toLong())

                is DeltaOp.Zero -> Unit

                is DeltaOp.Reloc -> {
                    require(operation.offset >= relocatedUntil) { "Overlapping or unordered relocation spans" }
                    validateReloc(operation, produced)
                    relocatedUntil = operation.offset + operation.length
                }
            }
            if (operation !is DeltaOp.Reloc) {
                require(operation.length.toLong() <= resultLength - produced)
                produced += operation.length.toLong()
            }
        }
        require(produced == resultLength) { "Delta does not produce its declared result length" }
    }

    private fun validateReloc(operation: DeltaOp.Reloc, produced: Long) {
        range(operation.offset, operation.length, produced)
        require(operation.offset and 3L == 0L && operation.length and 3 == 0)
        require(operation.threshold in 0..0xFFFFFFFFL)
    }

    fun apply(base: ByteArray, digest: (ByteArray) -> ByteArray, maxBytes: Long = MAX_IMAGE_BYTES): ByteArray {
        validate(maxBytes)
        require(base.size.toLong() == baseLength) { "Delta base length mismatch" }
        if (!digest(base).contentEquals(baseHash)) throw DeltaDigestMismatch("Delta base digest mismatch")
        validateRebases(base)
        val candidate = ByteArray(resultLength.toInt())
        var cursor = 0
        for (operation in steps) {
            when (operation) {
                is DeltaOp.Copy -> copy(base, candidate, cursor, operation.source.toInt(), operation.length)
                is DeltaOp.Literal -> copy(pool, candidate, cursor, operation.source.toInt(), operation.length)
                is DeltaOp.Zero -> Unit
                is DeltaOp.Reloc -> relocate(candidate, operation)
            }
            if (operation !is DeltaOp.Reloc) cursor += operation.length
        }
        if (!digest(candidate).contentEquals(resultHash)) throw DeltaDigestMismatch("Delta result digest mismatch")
        return candidate
    }

    private fun copy(source: ByteArray, output: ByteArray, cursor: Int, offset: Int, length: Int) {
        source.copyInto(output, cursor, offset, offset + length)
    }

    private fun validateRebases(base: ByteArray) {
        val reader = RelocationSource(steps, base, pool)
        for (operation in steps) {
            if (operation !is DeltaOp.Reloc) continue
            val start = operation.offset.toInt()
            for (position in start until start + operation.length step 4) {
                require(rebase(reader.wordAt(position), operation) in 0..0xFFFFFFFFL) { "Relocated reference overflow" }
            }
        }
    }

    private fun relocate(candidate: ByteArray, operation: DeltaOp.Reloc) {
        val start = operation.offset.toInt()
        val end = start + operation.length
        for (position in start until end step 4) {
            val value = WireBytes.u32(candidate, position)
            WireBytes.put32(candidate, position, rebase(value, operation).toInt())
        }
    }

    private fun rebase(value: Long, operation: DeltaOp.Reloc): Long =
        if (value >= operation.threshold) value + operation.signedDelta.toLong() else value

    companion object {
        internal const val MAX_IMAGE_BYTES = 256L * 1024 * 1024
        internal const val MAX_OPERATIONS = 262_144

        fun matches(bytes: ByteArray): Boolean = DeltaEncoding.matches(bytes)

        fun decode(bytes: ByteArray): DeltaProgram = decode(bytes, MAX_IMAGE_BYTES)

        fun decode(bytes: ByteArray, maxBytes: Long): DeltaProgram =
            DeltaEncoding.decode(bytes, minOf(maxBytes, MAX_IMAGE_BYTES))

        fun diff(base: ByteArray, result: ByteArray, digest: (ByteArray) -> ByteArray): DeltaProgram? =
            DeltaMatching.diff(base, result, digest)

        internal fun range(offset: Long, length: Int, limit: Long) {
            require(offset >= 0 && length >= 0 && length.toLong() <= limit && offset <= limit - length.toLong()) {
                "Delta range exceeds its image or literal pool"
            }
        }
    }
}

/** Traverses the unrelocated output without materializing it. RELOC spans are disjoint and ordered. */
private class RelocationSource(
    private val steps: List<DeltaOp>,
    private val base: ByteArray,
    private val pool: ByteArray,
) {
    private var index = 0
    private var start = 0

    fun wordAt(position: Int): Long {
        var word = 0L
        for (byte in 0..3) word = word or (byteAt(position + byte) shl (byte * 8))
        return word
    }

    private fun byteAt(position: Int): Long {
        while (true) {
            val step = steps[index]
            if (step is DeltaOp.Reloc) {
                index++
                continue
            }
            if (position - start < step.length) return sourceByte(step, position - start)
            start += step.length
            index++
        }
    }

    private fun sourceByte(step: DeltaOp, relative: Int): Long = when (step) {
        is DeltaOp.Copy -> base[step.source.toInt() + relative].toLong() and 255L
        is DeltaOp.Literal -> pool[step.source.toInt() + relative].toLong() and 255L
        is DeltaOp.Zero -> 0L
        is DeltaOp.Reloc -> error("Relocation does not contribute source bytes")
    }
}
