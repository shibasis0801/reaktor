// AUTO-GENERATED FROM spec/rev4.spec.json — DO NOT EDIT BY HAND.
package dev.shibasis.reaktor.struct.spec

// Generated codecs reference this public ABI name.
@Suppress("RedundantPackagePrefix")
object StructSpec {
    const val SPEC_VERSION: String = "0.1.0-rev4.1"
    val MAGIC_BYTES: ByteArray = byteArrayOf(82, 75, 83, 84, 82, 85, 67, 84) // RKSTRUCT
    val SHAPE_DESC_MAGIC: ByteArray = byteArrayOf(82, 83, 68, 49) // RSD1
    val DELTA_MAGIC: ByteArray = byteArrayOf(82, 83, 68, 76, 84, 65, 48, 49) // RSDLTA01
    const val MAJOR_VERSION: Int = 0
    const val MINOR_VERSION: Int = 1
    const val ALIGN_UNIT: Int = 8
    const val MAX_ALIGN: Int = 64
    const val MAX_IMAGE_BYTES: Long = 34359738360L
    const val MAX_SHAPES: Int = 65535
    const val MAX_FIELDS_PER_SHAPE: Int = 65535
    const val MAX_OPTIONAL_FIELDS: Int = 32767
    const val STR_INLINE_MAX: Int = 12
    const val STR_PREFIX_BYTES: Int = 8
    const val ANY_STR_INLINE_MAX: Int = 8
    const val ANY_STR_PREFIX_BYTES: Int = 4
    const val SEQLOCK_STRIPE_BYTES: Int = 4096
    const val SEQLOCK_SLOT_STRIDE: Int = 128
    const val TILED_ROWS_PER_TILE: Int = 64

    const val HDR_SIZE_BYTES: Int = 64
    const val HDR_OFF_MAGIC: Int = 0
    const val HDR_OFF_MAJOR: Int = 8
    const val HDR_OFF_MINOR: Int = 10
    const val HDR_OFF_FEATURES: Int = 12
    const val HDR_OFF_IMAGE_LENGTH: Int = 16
    const val HDR_OFF_ROOT_ANY: Int = 24
    const val HDR_OFF_SHAPE_COUNT: Int = 40
    const val HDR_OFF_SHAPE_TABLE_REF: Int = 44
    const val HDR_OFF_DIGEST: Int = 48

    const val SHAPE_SIZE_BYTES: Int = 32
    const val SHAPE_OFF_FINGERPRINT: Int = 0
    const val SHAPE_OFF_ROW_SIZE: Int = 8
    const val SHAPE_OFF_FIELD_COUNT: Int = 12
    const val SHAPE_OFF_OPTIONAL_COUNT: Int = 14
    const val SHAPE_OFF_PRESENCE_OFFSET: Int = 16
    const val SHAPE_OFF_FIELDS_REF: Int = 20
    const val SHAPE_OFF_NAME_REF: Int = 24
    const val SHAPE_OFF_NAME_LENGTH: Int = 28
    const val SHAPE_OFF_ALIGNMENT_POW2: Int = 30
    const val SHAPE_OFF_FLAGS: Int = 31

    const val FIELD_SIZE_BYTES: Int = 16
    const val FIELD_OFF_NAME_REF: Int = 0
    const val FIELD_OFF_NAME_LENGTH: Int = 4
    const val FIELD_OFF_KIND: Int = 6
    const val FIELD_OFF_ELEMENT_KIND: Int = 7
    const val FIELD_OFF_OFFSET: Int = 8
    const val FIELD_OFF_AUX: Int = 12
    const val FIELD_OFF_PRESENCE: Int = 14

    const val ARR_SIZE_BYTES: Int = 8
    const val ARR_OFF_LENGTH: Int = 0
    const val ARR_OFF_CAPACITY: Int = 4

    const val FEAT_CANONICAL_DIGEST: Int = 1
    const val FEAT_TILED_64: Int = 2
    const val FEAT_STRING_INTERN_POOL: Int = 4
    const val FEAT_RS_DELTA: Int = 8
    const val FEAT_KNOWN_MASK: Int = 5

    const val SFLAG_NO_HEAP_REFS: Int = 1
    const val SFLAG_TILED_LAYOUT: Int = 2
    const val SFLAG_UNION: Int = 4
    const val SFLAG_KNOWN_MASK: Int = 7
}

enum class SlotKind(val code: Int, val fixedSize: Int, val fixedAlign: Int, val isScalar: Boolean) {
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

    companion object {
        private val BY_CODE = arrayOfNulls<SlotKind>(entries.maxOf { it.code } + 1).apply {
            for (kind in entries) this[kind.code] = kind
        }
        fun fromCode(code: Int): SlotKind? = BY_CODE.getOrNull(code)
    }
}

enum class RsStatus(val code: Int, val rule: String) {
    OK(0, "—"),
    ERR_BAD_MAGIC(1, "V1"),
    ERR_UNSUPPORTED_VERSION(2, "V1"),
    ERR_UNKNOWN_FEATURE(3, "V1"),
    ERR_BAD_LENGTH(4, "V1"),
    ERR_NONZERO_RESERVED(5, "V1"),
    ERR_BAD_SHAPE_TABLE(6, "V2"),
    ERR_INVALID_SHAPE(7, "V3"),
    ERR_SHAPE_CYCLE(8, "V4"),
    ERR_BAD_REF(9, "V5"),
    ERR_BAD_ARRAY(10, "V6"),
    ERR_BAD_STRING_BOUNDS(11, "V7"),
    ERR_BAD_ANY_SLOT(12, "V8"),
    ERR_OVERLAP_OWNERSHIP(13, "V9"),
    ERR_INVALID_BOOL(14, "V10"),
    ERR_NONZERO_PADDING(15, "V11"),
    ERR_PREFIX_MISMATCH(16, "V12"),
    ERR_INVALID_UTF8(17, "V13"),
    ERR_DUPLICATE_MAP_KEY(18, "V14"),
    ERR_SCHEMA_MISMATCH(19, "Bind"),
    ERR_DIGEST_MISMATCH(20, "Rev4"),
    ERR_BORROW_ACTIVE(21, "Mem"),
    ERR_NOT_COMPACT(22, "Exp"),
    ERR_INVALID_DELTA(23, "Rev4");

    companion object {
        private val BY_CODE = entries.associateBy { it.code }
        fun fromCode(code: Int): RsStatus = BY_CODE[code] ?: ERR_BAD_MAGIC
    }
}
