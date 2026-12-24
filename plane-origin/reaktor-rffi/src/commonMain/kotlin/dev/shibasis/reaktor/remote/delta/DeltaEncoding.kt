package dev.shibasis.reaktor.remote.delta

import dev.shibasis.reaktor.remote.protocol.WireBytes

internal object DeltaEncoding {
    private val magic = "RSDLTA02".encodeToByteArray()
    const val HEADER_BYTES = 80
    const val OP_BYTES = 24

    fun matches(bytes: ByteArray): Boolean = bytes.size >= magic.size && magic.indices.all { bytes[it] == magic[it] }

    fun encode(program: DeltaProgram, steps: List<DeltaOp>, pool: ByteArray): ByteArray {
        program.validate(DeltaProgram.MAX_IMAGE_BYTES)
        val poolStart = HEADER_BYTES.toLong() + steps.size.toLong() * OP_BYTES
        val size = poolStart + ((pool.size.toLong() + 7) and -8L)
        require(size <= Int.MAX_VALUE)
        val bytes = ByteArray(size.toInt())
        magic.copyInto(bytes)
        program.baseDigest.copyInto(bytes, 8)
        program.resultDigest.copyInto(bytes, 24)
        WireBytes.put64(bytes, 40, program.baseLength)
        WireBytes.put64(bytes, 48, program.resultLength)
        WireBytes.put32(bytes, 56, steps.size)
        WireBytes.put16(bytes, 60, OP_BYTES)
        WireBytes.put64(bytes, 64, pool.size.toLong())
        steps.forEachIndexed { index, operation ->
            encodeOperation(bytes, HEADER_BYTES + index * OP_BYTES, operation)
        }
        pool.copyInto(bytes, poolStart.toInt())
        return bytes
    }

    private fun encodeOperation(bytes: ByteArray, offset: Int, operation: DeltaOp) {
        val kind = when (operation) {
            is DeltaOp.Copy -> 1
            is DeltaOp.Literal -> 2
            is DeltaOp.Zero -> 3
            is DeltaOp.Reloc -> 4
        }
        WireBytes.put32(bytes, offset, kind)
        WireBytes.put32(bytes, offset + 4, operation.length)
        when (operation) {
            is DeltaOp.Copy -> WireBytes.put64(bytes, offset + 8, operation.source)

            is DeltaOp.Literal -> WireBytes.put64(bytes, offset + 8, operation.source)

            is DeltaOp.Zero -> Unit

            is DeltaOp.Reloc -> {
                WireBytes.put64(bytes, offset + 8, operation.offset)
                WireBytes.put32(bytes, offset + 16, operation.threshold.toInt())
                WireBytes.put32(bytes, offset + 20, operation.signedDelta)
            }
        }
    }

    fun decode(bytes: ByteArray, maxBytes: Long): DeltaProgram {
        require(bytes.size >= HEADER_BYTES && matches(bytes))
        require(WireBytes.u16(bytes, 60) == OP_BYTES && WireBytes.u16(bytes, 62) == 0)
        require(WireBytes.i64(bytes, 72) == 0L)
        val count = WireBytes.u32(bytes, 56)
        require(count in 1..DeltaProgram.MAX_OPERATIONS.toLong())
        val baseLength = WireBytes.i64(bytes, 40)
        val resultLength = WireBytes.i64(bytes, 48)
        require(baseLength in 64..maxBytes && resultLength in 64..maxBytes)
        val poolStart = HEADER_BYTES.toLong() + count * OP_BYTES
        val poolBytes = WireBytes.i64(bytes, 64)
        require(poolStart <= bytes.size && poolBytes in 0..minOf(bytes.size - poolStart, maxBytes))
        val padded = (poolBytes + 7) and -8L
        require(poolStart + padded == bytes.size.toLong())
        require((poolStart + poolBytes until bytes.size.toLong()).all { bytes[it.toInt()] == 0.toByte() })
        val program = DeltaProgram(
            baseLength,
            resultLength,
            bytes.copyOfRange(8, 24),
            bytes.copyOfRange(24, 40),
            List(count.toInt()) { decodeOperation(bytes, HEADER_BYTES + it * OP_BYTES) },
            bytes.copyOfRange(poolStart.toInt(), (poolStart + poolBytes).toInt()),
        )
        program.validate(maxBytes)
        return program
    }

    private fun decodeOperation(bytes: ByteArray, offset: Int): DeltaOp {
        val kind = WireBytes.i32(bytes, offset)
        val length = WireBytes.i32(bytes, offset + 4)
        val source = WireBytes.i64(bytes, offset + 8)
        val operand = WireBytes.i64(bytes, offset + 16)
        if (kind != 4) require(operand == 0L)
        return when (kind) {
            1 -> DeltaOp.Copy(source, length)

            2 -> DeltaOp.Literal(source, length)

            3 -> {
                require(source == 0L)
                DeltaOp.Zero(length)
            }

            4 -> DeltaOp.Reloc(source, length, WireBytes.u32(bytes, offset + 16), WireBytes.i32(bytes, offset + 20))

            else -> throw IllegalArgumentException("Unknown RSDLTA02 operation")
        }
    }
}
