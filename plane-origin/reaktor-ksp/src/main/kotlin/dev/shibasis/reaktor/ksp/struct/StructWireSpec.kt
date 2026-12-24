// AUTO-GENERATED FROM reaktor-struct/spec/rev4.spec.json — DO NOT EDIT BY HAND.
package dev.shibasis.reaktor.ksp.struct

internal object StructWireSpec {
    val SHAPE_DESC_MAGIC: ByteArray = byteArrayOf(82, 83, 68, 49) // RSD1
    const val HDR_OFF_ROOT_ANY: Int = 24
    const val ARR_SIZE_BYTES: Int = 8
    const val SFLAG_NO_HEAP_REFS: Int = 1
}

internal enum class KspSlotKind(val code: Int, val fixedSize: Int, val fixedAlign: Int, val isScalar: Boolean) {
    NONE(0, 0, 1, false),
    BOOL(1, 1, 1, true),
    I8(2, 1, 1, true),
    I16(3, 2, 2, true),
    I32(4, 4, 4, true),
    I64(5, 8, 8, true),
    U8(6, 1, 1, true),
    U16(7, 2, 2, true),
    U32(8, 4, 4, true),
    U64(9, 8, 8, true),
    F32(10, 4, 4, true),
    F64(11, 8, 8, true),
    STR(12, 16, 8, false),
    BYTES(13, 16, 8, false),
    STRUCT(14, 0, 0, false),
    REF(15, 4, 4, false),
    ARRAY(16, 4, 4, false),
    FIXED_ARRAY(17, 0, 0, false),
    MAP(18, 4, 4, false),
    ANY(19, 16, 8, false),
    UNION(20, 8, 4, false);
}
