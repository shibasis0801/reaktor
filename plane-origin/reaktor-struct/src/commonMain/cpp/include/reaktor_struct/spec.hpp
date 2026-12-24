// AUTO-GENERATED FROM spec/rev4.spec.json — DO NOT EDIT BY HAND.
#pragma once
#include <cstdint>
#include <cstddef>

namespace reaktor::struct_v4::spec {

inline constexpr char MAGIC_ASCII[8] = {'R','K','S','T','R','U','C','T'};
inline constexpr char SHAPE_DESC_MAGIC[4] = {'R','S','D','1'};
inline constexpr char DELTA_MAGIC[8] = {'R','S','D','L','T','A','0','1'};
inline constexpr uint16_t MAJOR_VERSION = 0;
inline constexpr uint16_t MINOR_VERSION = 1;
inline constexpr uint32_t ALIGN_UNIT = 8;
inline constexpr uint32_t MAX_ALIGN = 64;
inline constexpr uint64_t MAX_IMAGE_BYTES = 34359738360ULL;
inline constexpr uint32_t MAX_SHAPES = 65535;
inline constexpr uint32_t MAX_FIELDS_PER_SHAPE = 65535;
inline constexpr uint32_t MAX_OPTIONAL_FIELDS = 32767;
inline constexpr uint32_t STR_INLINE_MAX = 12;
inline constexpr uint32_t STR_PREFIX_BYTES = 8;
inline constexpr uint32_t ANY_STR_INLINE_MAX = 8;
inline constexpr uint32_t ANY_STR_PREFIX_BYTES = 4;
inline constexpr uint32_t SEQLOCK_STRIPE_BYTES = 4096;
inline constexpr uint32_t SEQLOCK_SLOT_STRIDE = 128;
inline constexpr uint32_t TILED_ROWS_PER_TILE = 64;

// Block header offsets (64 bytes)
inline constexpr uint32_t HDR_SIZE_BYTES = 64;
inline constexpr uint32_t HDR_OFF_MAGIC = 0;
inline constexpr uint32_t HDR_OFF_MAJOR = 8;
inline constexpr uint32_t HDR_OFF_MINOR = 10;
inline constexpr uint32_t HDR_OFF_FEATURES = 12;
inline constexpr uint32_t HDR_OFF_IMAGE_LENGTH = 16;
inline constexpr uint32_t HDR_OFF_ROOT_ANY = 24;
inline constexpr uint32_t HDR_OFF_SHAPE_COUNT = 40;
inline constexpr uint32_t HDR_OFF_SHAPE_TABLE_REF = 44;
inline constexpr uint32_t HDR_OFF_DIGEST = 48;

// Shape header offsets (32 bytes)
inline constexpr uint32_t SHAPE_SIZE_BYTES = 32;
inline constexpr uint32_t SHAPE_OFF_FINGERPRINT = 0;
inline constexpr uint32_t SHAPE_OFF_ROW_SIZE = 8;
inline constexpr uint32_t SHAPE_OFF_FIELD_COUNT = 12;
inline constexpr uint32_t SHAPE_OFF_OPTIONAL_COUNT = 14;
inline constexpr uint32_t SHAPE_OFF_PRESENCE_OFFSET = 16;
inline constexpr uint32_t SHAPE_OFF_FIELDS_REF = 20;
inline constexpr uint32_t SHAPE_OFF_NAME_REF = 24;
inline constexpr uint32_t SHAPE_OFF_NAME_LENGTH = 28;
inline constexpr uint32_t SHAPE_OFF_ALIGNMENT_POW2 = 30;
inline constexpr uint32_t SHAPE_OFF_FLAGS = 31;

// Field entry offsets (16 bytes)
inline constexpr uint32_t FIELD_SIZE_BYTES = 16;
inline constexpr uint32_t FIELD_OFF_NAME_REF = 0;
inline constexpr uint32_t FIELD_OFF_NAME_LENGTH = 4;
inline constexpr uint32_t FIELD_OFF_KIND = 6;
inline constexpr uint32_t FIELD_OFF_ELEMENT_KIND = 7;
inline constexpr uint32_t FIELD_OFF_OFFSET = 8;
inline constexpr uint32_t FIELD_OFF_AUX = 12;
inline constexpr uint32_t FIELD_OFF_PRESENCE = 14;

// Array header offsets (8 bytes immediately before element 0)
inline constexpr uint32_t ARR_SIZE_BYTES = 8;
inline constexpr uint32_t ARR_OFF_LENGTH = 0;
inline constexpr uint32_t ARR_OFF_CAPACITY = 4;

// Feature bits
inline constexpr uint32_t FEAT_CANONICAL_DIGEST = 1u;
inline constexpr uint32_t FEAT_TILED_64 = 2u;
inline constexpr uint32_t FEAT_STRING_INTERN_POOL = 4u;
inline constexpr uint32_t FEAT_RS_DELTA = 8u;
inline constexpr uint32_t FEAT_KNOWN_MASK = 5u;

// Shape flags
inline constexpr uint8_t SFLAG_NO_HEAP_REFS = 1u;
inline constexpr uint8_t SFLAG_TILED_LAYOUT = 2u;
inline constexpr uint8_t SFLAG_UNION = 4u;
inline constexpr uint8_t SFLAG_KNOWN_MASK = 7u;

enum class Kind : uint8_t {
    NONE = 0,
    BOOL = 1,
    I8 = 2,
    I16 = 3,
    I32 = 4,
    I64 = 5,
    U8 = 6,
    U16 = 7,
    U32 = 8,
    U64 = 9,
    F32 = 10,
    F64 = 11,
    STR = 12,
    BYTES = 13,
    STRUCT = 14,
    REF = 15,
    ARRAY = 16,
    FIXED_ARRAY = 17,
    MAP = 18,
    ANY = 19,
    UNION = 20,
};

inline constexpr uint32_t kind_fixed_size(Kind k) noexcept {
    switch (k) {
        case Kind::NONE: return 0;
        case Kind::BOOL: return 1;
        case Kind::I8: return 1;
        case Kind::I16: return 2;
        case Kind::I32: return 4;
        case Kind::I64: return 8;
        case Kind::U8: return 1;
        case Kind::U16: return 2;
        case Kind::U32: return 4;
        case Kind::U64: return 8;
        case Kind::F32: return 4;
        case Kind::F64: return 8;
        case Kind::STR: return 16;
        case Kind::BYTES: return 16;
        case Kind::STRUCT: return 0;
        case Kind::REF: return 4;
        case Kind::ARRAY: return 4;
        case Kind::FIXED_ARRAY: return 0;
        case Kind::MAP: return 4;
        case Kind::ANY: return 16;
        case Kind::UNION: return 8;
        default: return 0;
    }
}

inline constexpr uint32_t kind_fixed_align(Kind k) noexcept {
    switch (k) {
        case Kind::NONE: return 1;
        case Kind::BOOL: return 1;
        case Kind::I8: return 1;
        case Kind::I16: return 2;
        case Kind::I32: return 4;
        case Kind::I64: return 8;
        case Kind::U8: return 1;
        case Kind::U16: return 2;
        case Kind::U32: return 4;
        case Kind::U64: return 8;
        case Kind::F32: return 4;
        case Kind::F64: return 8;
        case Kind::STR: return 8;
        case Kind::BYTES: return 8;
        case Kind::STRUCT: return 0;
        case Kind::REF: return 4;
        case Kind::ARRAY: return 4;
        case Kind::FIXED_ARRAY: return 0;
        case Kind::MAP: return 4;
        case Kind::ANY: return 8;
        case Kind::UNION: return 4;
        default: return 0;
    }
}

inline constexpr bool kind_is_scalar(Kind k) noexcept {
    uint8_t c = static_cast<uint8_t>(k);
    return c >= 1 && c <= 11;
}

enum class Status : int32_t {
    OK = 0,
    ERR_BAD_MAGIC = 1,
    ERR_UNSUPPORTED_VERSION = 2,
    ERR_UNKNOWN_FEATURE = 3,
    ERR_BAD_LENGTH = 4,
    ERR_NONZERO_RESERVED = 5,
    ERR_BAD_SHAPE_TABLE = 6,
    ERR_INVALID_SHAPE = 7,
    ERR_SHAPE_CYCLE = 8,
    ERR_BAD_REF = 9,
    ERR_BAD_ARRAY = 10,
    ERR_BAD_STRING_BOUNDS = 11,
    ERR_BAD_ANY_SLOT = 12,
    ERR_OVERLAP_OWNERSHIP = 13,
    ERR_INVALID_BOOL = 14,
    ERR_NONZERO_PADDING = 15,
    ERR_PREFIX_MISMATCH = 16,
    ERR_INVALID_UTF8 = 17,
    ERR_DUPLICATE_MAP_KEY = 18,
    ERR_SCHEMA_MISMATCH = 19,
    ERR_DIGEST_MISMATCH = 20,
    ERR_BORROW_ACTIVE = 21,
    ERR_NOT_COMPACT = 22,
    ERR_INVALID_DELTA = 23,
};

inline constexpr const char* status_name(Status s) noexcept {
    switch (s) {
        case Status::OK: return "OK";
        case Status::ERR_BAD_MAGIC: return "ERR_BAD_MAGIC";
        case Status::ERR_UNSUPPORTED_VERSION: return "ERR_UNSUPPORTED_VERSION";
        case Status::ERR_UNKNOWN_FEATURE: return "ERR_UNKNOWN_FEATURE";
        case Status::ERR_BAD_LENGTH: return "ERR_BAD_LENGTH";
        case Status::ERR_NONZERO_RESERVED: return "ERR_NONZERO_RESERVED";
        case Status::ERR_BAD_SHAPE_TABLE: return "ERR_BAD_SHAPE_TABLE";
        case Status::ERR_INVALID_SHAPE: return "ERR_INVALID_SHAPE";
        case Status::ERR_SHAPE_CYCLE: return "ERR_SHAPE_CYCLE";
        case Status::ERR_BAD_REF: return "ERR_BAD_REF";
        case Status::ERR_BAD_ARRAY: return "ERR_BAD_ARRAY";
        case Status::ERR_BAD_STRING_BOUNDS: return "ERR_BAD_STRING_BOUNDS";
        case Status::ERR_BAD_ANY_SLOT: return "ERR_BAD_ANY_SLOT";
        case Status::ERR_OVERLAP_OWNERSHIP: return "ERR_OVERLAP_OWNERSHIP";
        case Status::ERR_INVALID_BOOL: return "ERR_INVALID_BOOL";
        case Status::ERR_NONZERO_PADDING: return "ERR_NONZERO_PADDING";
        case Status::ERR_PREFIX_MISMATCH: return "ERR_PREFIX_MISMATCH";
        case Status::ERR_INVALID_UTF8: return "ERR_INVALID_UTF8";
        case Status::ERR_DUPLICATE_MAP_KEY: return "ERR_DUPLICATE_MAP_KEY";
        case Status::ERR_SCHEMA_MISMATCH: return "ERR_SCHEMA_MISMATCH";
        case Status::ERR_DIGEST_MISMATCH: return "ERR_DIGEST_MISMATCH";
        case Status::ERR_BORROW_ACTIVE: return "ERR_BORROW_ACTIVE";
        case Status::ERR_NOT_COMPACT: return "ERR_NOT_COMPACT";
        case Status::ERR_INVALID_DELTA: return "ERR_INVALID_DELTA";
        default: return "UNKNOWN";
    }
}

} // namespace reaktor::struct_v4::spec
