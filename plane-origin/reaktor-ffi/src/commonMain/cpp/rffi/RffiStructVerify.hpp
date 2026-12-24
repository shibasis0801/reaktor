#pragma once

#include <reaktor/ffi/RffiAbi.h>
#include <cstring>
#include <cstdint>

namespace reaktor::ffi {

/*
 * Fast zero-copy verifier for reaktor-struct Rev 4 binary blocks (64-byte header).
 * Layout invariants (aligned with reaktor-struct/spec/rev4.spec.json):
 *   0..3:   magic        == 0x52535452 ("RSTR" little-endian)
 *   4..5:   version      == 4 (or >= 1)
 *   6..7:   header_bytes == 64
 *   8..11:  features
 *   12..15: total_bytes  (8-byte aligned, <= len)
 *   16..19: shape_table_off (8-byte aligned, >= 64, <= total_bytes)
 *   20..23: shape_count
 *   24..27: heap_off     (8-byte aligned, >= shape_table_off, <= total_bytes)
 *   28..31: reserved
 *   32..47: root Any16
 *   48..55: schema_digest
 *   56..63: flags / crc / tail
 */
static inline uint32_t load_u32_le(const uint8_t* p) noexcept {
    uint32_t v;
    std::memcpy(&v, p, sizeof(v));
    return v;
}

static inline uint16_t load_u16_le(const uint8_t* p) noexcept {
    uint16_t v;
    std::memcpy(&v, p, sizeof(v));
    return v;
}

static inline uint64_t load_u64_le(const uint8_t* p) noexcept {
    uint64_t v;
    std::memcpy(&v, p, sizeof(v));
    return v;
}

static inline void store_u32_le(uint8_t* p, uint32_t v) noexcept {
    std::memcpy(p, &v, sizeof(v));
}

static inline void store_u64_le(uint8_t* p, uint64_t v) noexcept {
    std::memcpy(p, &v, sizeof(v));
}

static inline bool is_struct_block_magic(const uint8_t* data, uint32_t len) noexcept {
    if (!data || len < 8u) return false;
    return load_u32_le(data) == RFFI_STRUCT_MAGIC || load_u64_le(data) == RFFI_RKSTRUCT_MAGIC;
}

static inline uint32_t struct_block_total_bytes(const uint8_t* data, uint32_t len) noexcept {
    if (!data || len < 64u) return 0u;
    if (load_u64_le(data) == RFFI_RKSTRUCT_MAGIC) {
        const uint64_t img = load_u64_le(data + 16u);
        return (img <= len) ? static_cast<uint32_t>(img) : 0u;
    }
    if (load_u32_le(data) == RFFI_STRUCT_MAGIC) {
        const uint32_t total = load_u32_le(data + 12u);
        return (total <= len) ? total : 0u;
    }
    return 0u;
}

static inline uint32_t verify_struct_block_fast(const uint8_t* data, uint32_t len) noexcept {
    if (!data || len < 64u || len > RFFI_MAX_CALL_BYTES) return RFFI_ERR_BAD_STRUCT_BLOCK;
    if ((len & 7u) != 0u) return RFFI_ERR_BAD_STRUCT_BLOCK;

    /* 1. Canonical reaktor-struct Rev 4.1 ("RKSTRUCT") 64-byte header */
    if (load_u64_le(data) == RFFI_RKSTRUCT_MAGIC) {
        const uint16_t major = load_u16_le(data + 8u);
        const auto minor = load_u16_le(data + 10u);
        if (major != 0u || minor > 1u) return RFFI_ERR_BAD_STRUCT_BLOCK;
        const uint32_t features = load_u32_le(data + 12u);
        if ((features & ~(minor ? 0x05u : 0x01u)) != 0u) return RFFI_ERR_BAD_STRUCT_BLOCK;
        const uint64_t image_length = load_u64_le(data + 16u);
        if (image_length < 64ull || image_length != len || (image_length & 7ull) != 0ull) {
            return RFFI_ERR_BAD_STRUCT_BLOCK;
        }
        const uint32_t shape_count = load_u32_le(data + 40u);
        const uint32_t shape_table_ref = load_u32_le(data + 44u);
        if (shape_count > 65535u) return RFFI_ERR_BAD_STRUCT_BLOCK;
        // RKSTRUCT references are 8-byte units. This bounds the table only, full admission owns its contents.
        const uint64_t table = static_cast<uint64_t>(shape_table_ref) * 8u;
        if (shape_count == 0u) {
            if (table) return RFFI_ERR_BAD_STRUCT_BLOCK;
        } else if (table < 64u || table > image_length || shape_count > (image_length - table) / 32u) {
            return RFFI_ERR_BAD_STRUCT_BLOCK;
        }
        return RFFI_OK;
    }

    /* 2. Compact RFFI leaf struct block ("RSTR") 64-byte header */
    const uint32_t magic = load_u32_le(data);
    if (magic != RFFI_STRUCT_MAGIC) return RFFI_ERR_BAD_STRUCT_BLOCK;
    const uint16_t hdr_bytes = load_u16_le(data + 6);
    if (hdr_bytes < 64u || (hdr_bytes & 7u) != 0u || hdr_bytes > len) return RFFI_ERR_BAD_STRUCT_BLOCK;
    const uint32_t total_bytes = load_u32_le(data + 12);
    if (total_bytes < hdr_bytes || total_bytes > len || (total_bytes & 7u) != 0u) {
        return RFFI_ERR_BAD_STRUCT_BLOCK;
    }
    const uint32_t shape_off = load_u32_le(data + 16);
    const uint32_t heap_off = load_u32_le(data + 24);
    if (shape_off < hdr_bytes || shape_off > total_bytes || (shape_off & 7u) != 0u) {
        return RFFI_ERR_BAD_STRUCT_BLOCK;
    }
    if (heap_off < shape_off || heap_off > total_bytes || (heap_off & 7u) != 0u) {
        return RFFI_ERR_BAD_STRUCT_BLOCK;
    }
    return RFFI_OK;
}

/* Pack/unpack the 16-byte RffiFrameHeader */
static inline uint32_t pack_frame_word0(uint8_t kind, uint8_t flags) noexcept {
    const uint32_t ver_kind = ((RFFI_PROTO_VERSION & 0x0Fu) << 4) | (kind & 0x0Fu);
    return RFFI_MAGIC_LO | (RFFI_MAGIC_HI << 8) | (ver_kind << 16) | (static_cast<uint32_t>(flags) << 24);
}

static inline bool frame_magic_valid(uint32_t w0) noexcept {
    return (w0 & 0xFFu) == RFFI_MAGIC_LO && ((w0 >> 8) & 0xFFu) == RFFI_MAGIC_HI && (((w0 >> 20) & 0x0Fu) == RFFI_PROTO_VERSION);
}

static inline uint8_t frame_kind(uint32_t w0) noexcept {
    return static_cast<uint8_t>((w0 >> 16) & 0x0Fu);
}

static inline uint8_t frame_flags(uint32_t w0) noexcept {
    return static_cast<uint8_t>((w0 >> 24) & 0xFFu);
}

/* Helper: build a minimal valid 64-byte-header + payload reaktor-struct Rev 4 block */
static inline uint32_t write_minimal_struct_block(
    uint8_t* dst,
    uint32_t cap,
    uint64_t schema_digest,
    const uint8_t* payload,
    uint32_t payload_len
) noexcept {
    if (!dst || (payload_len && !payload) || payload_len > RFFI_MAX_CALL_BYTES - 64u) return 0;
    const uint32_t padded = (payload_len + 7u) & ~7u;
    const uint32_t total = 64u + padded;
    if (total > cap) return 0u;
    std::memset(dst, 0, 64u);
    store_u32_le(dst + 0, RFFI_STRUCT_MAGIC);
    dst[4] = 4u; dst[5] = 0u;   /* version = 4 */
    dst[6] = 64u; dst[7] = 0u;  /* header_bytes = 64 */
    store_u32_le(dst + 12, total);
    store_u32_le(dst + 16, 64u); /* shape_table_off */
    store_u32_le(dst + 24, 64u); /* heap_off */
    store_u32_le(dst + 32, payload_len); /* root metadata: inline payload length */
    store_u64_le(dst + 48, schema_digest);
    if (payload && payload_len > 0) {
        std::memcpy(dst + 64u, payload, payload_len);
    }
    if (padded > payload_len) {
        std::memset(dst + 64u + payload_len, 0, padded - payload_len);
    }
    return total;
}

} // namespace reaktor::ffi
