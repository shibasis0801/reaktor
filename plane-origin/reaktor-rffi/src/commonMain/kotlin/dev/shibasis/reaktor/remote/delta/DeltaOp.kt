package dev.shibasis.reaktor.remote.delta

sealed interface DeltaOp {
    val length: Int
    data class Copy(val source: Long, override val length: Int) : DeltaOp
    data class Literal(val source: Long, override val length: Int) : DeltaOp
    data class Zero(override val length: Int) : DeltaOp

    /** Rebase little-endian u32 references measured in eight-byte image units, within an explicit output span. */
    data class Reloc(val offset: Long, override val length: Int, val threshold: Long, val signedDelta: Int) : DeltaOp
}
