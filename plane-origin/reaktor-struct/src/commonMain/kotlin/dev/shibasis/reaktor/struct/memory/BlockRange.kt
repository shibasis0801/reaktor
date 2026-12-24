package dev.shibasis.reaktor.struct.memory

import dev.shibasis.reaktor.struct.spec.StructSpec

/** Check in the original integer width before converting an offset to an address or a platform index. */
internal class BlockRange(val size: Long) {
    init {
        require(size in 0..StructSpec.MAX_IMAGE_BYTES)
    }

    fun check(offset: Long, width: Long): Long {
        require(offset in 0..size && width in 0..size - offset) { "Range outside block" }
        return offset
    }

    fun rows(offset: Long, count: Int, stride: Int, field: Int, width: Int) {
        require(count >= 0 && stride > 0 && width > 0 && field in 0..stride - width) { "Invalid row layout" }
        check(offset, count.toLong() * stride)
    }

    fun reference(ref: Long): Long {
        require(ref in 1..0xffffffffL) { "Invalid block reference" }
        return check(ref * 8L, 0)
    }

    fun array(ref: Long): Long {
        val offset = reference(ref)
        require(offset >= StructSpec.HDR_SIZE_BYTES + StructSpec.ARR_SIZE_BYTES)
        return offset
    }
}
