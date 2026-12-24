#include "reaktor_struct/crypto.hpp"
#include "reaktor_struct/memory.hpp"

#include <cstring>

#if defined(__ARM_NEON) && defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__wasm_simd128__)
#include <wasm_simd128.h>
#endif

namespace reaktor::struct_v4 {

namespace {

inline bool validate_utf8_scalar(const uint8_t* data, size_t len, size_t start, uint64_t* bad_offset) noexcept {
    size_t i = start;
    while (i < len) {
        while (i + 8 <= len && (load_u64(data + i) & 0x8080808080808080ULL) == 0ULL) {
            i += 8;
        }
        if (i >= len) break;
        uint8_t b0 = data[i];
        if (b0 < 0x80u) {
            ++i;
            continue;
        }
        if (b0 >= 0xC2u && b0 <= 0xDFu) {
            if (i + 1 >= len || (data[i + 1] & 0xC0u) != 0x80u) {
                if (bad_offset) *bad_offset = i;
                return false;
            }
            i += 2;
        } else if (b0 >= 0xE0u && b0 <= 0xEFu) {
            if (i + 2 >= len) { if (bad_offset) *bad_offset = i; return false; }
            uint8_t b1 = data[i + 1], b2 = data[i + 2];
            if ((b1 & 0xC0u) != 0x80u || (b2 & 0xC0u) != 0x80u) { if (bad_offset) *bad_offset = i; return false; }
            if (b0 == 0xE0u && b1 < 0xA0u) { if (bad_offset) *bad_offset = i; return false; }
            if (b0 == 0xEDu && b1 >= 0xA0u) { if (bad_offset) *bad_offset = i; return false; }
            i += 3;
        } else if (b0 >= 0xF0u && b0 <= 0xF4u) {
            if (i + 3 >= len) { if (bad_offset) *bad_offset = i; return false; }
            uint8_t b1 = data[i + 1], b2 = data[i + 2], b3 = data[i + 3];
            if ((b1 & 0xC0u) != 0x80u || (b2 & 0xC0u) != 0x80u || (b3 & 0xC0u) != 0x80u) {
                if (bad_offset) *bad_offset = i;
                return false;
            }
            if (b0 == 0xF0u && b1 < 0x90u) { if (bad_offset) *bad_offset = i; return false; }
            if (b0 == 0xF4u && b1 > 0x8Fu) { if (bad_offset) *bad_offset = i; return false; }
            i += 4;
        } else {
            if (bad_offset) *bad_offset = i;
            return false;
        }
    }
    return true;
}

#if (defined(__ARM_NEON) && defined(__aarch64__)) || defined(__wasm_simd128__)

// Keiser-Lemire (RFC 3629) 3-table SIMD UTF-8 lookup tables.
// Error bit assignments:
//   0x01 TOO_SHORT      (lead C0..FF followed by non-continuation)
//   0x02 TOO_LONG       (ASCII 00..7F followed by continuation 80..BF)
//   0x04 OVERLONG_3     (E0 followed by 80..9F)
//   0x08 TOO_LARGE      (F4..FF followed by 90..BF)
//   0x10 SURROGATE      (ED followed by A0..BF)
//   0x20 OVERLONG_2     (C0..C1 followed by 80..BF)
//   0x40 TOO_LARGE_1000 / OVERLONG_4 (F0 or F5..FF followed by 80..8F)
//   0x80 TWO_CONTS      (continuation 80..BF followed by continuation 80..BF; XORed with 3rd/4th byte mask)
alignas(16) static constexpr uint8_t kUtf8Byte1High[16] = {
    0x02, 0x02, 0x02, 0x02, 0x02, 0x02, 0x02, 0x02, // 0..7 ASCII -> TOO_LONG
    0x80, 0x80, 0x80, 0x80,                         // 8..B cont  -> TWO_CONTS
    0x21,                                           // C          -> TOO_SHORT | OVERLONG_2
    0x01,                                           // D          -> TOO_SHORT
    0x15,                                           // E          -> TOO_SHORT | OVERLONG_3 | SURROGATE
    0x49,                                           // F          -> TOO_SHORT | TOO_LARGE | TOO_LARGE_1000/OVERLONG_4
};

alignas(16) static constexpr uint8_t kUtf8Byte1Low[16] = {
    0xE7, // 0: TOO_SHORT|TOO_LONG|TWO_CONTS|OVERLONG_2|OVERLONG_3|OVERLONG_4
    0xA3, // 1: TOO_SHORT|TOO_LONG|TWO_CONTS|OVERLONG_2
    0x83, // 2: TOO_SHORT|TOO_LONG|TWO_CONTS
    0x83, // 3: TOO_SHORT|TOO_LONG|TWO_CONTS
    0x8B, // 4: TOO_SHORT|TOO_LONG|TWO_CONTS|TOO_LARGE (F4 + 90..BF)
    0xCB, // 5: TOO_SHORT|TOO_LONG|TWO_CONTS|TOO_LARGE|TOO_LARGE_1000
    0xCB, // 6
    0xCB, // 7
    0xCB, // 8
    0xCB, // 9
    0xCB, // A
    0xCB, // B
    0xCB, // C
    0xDB, // D: + SURROGATE (ED + A0..BF)
    0xCB, // E
    0xCB, // F
};

alignas(16) static constexpr uint8_t kUtf8Byte2HighExact[16] = {
    0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01,
    0xE6, // 80..8F: TOO_LONG(02) | OVERLONG_3(04) | OVERLONG_2(20) | OVERLONG_4/TOO_LARGE_1000(40) | TWO_CONTS(80)
    0xAE, // 90..9F: TOO_LONG(02) | OVERLONG_3(04) | TOO_LARGE(08) | OVERLONG_2(20) | TWO_CONTS(80)
    0xBA, // A0..AF: TOO_LONG(02) | TOO_LARGE(08) | SURROGATE(10) | OVERLONG_2(20) | TWO_CONTS(80)
    0xBA, // B0..BF: TOO_LONG(02) | TOO_LARGE(08) | SURROGATE(10) | OVERLONG_2(20) | TWO_CONTS(80)
    0x01, 0x01, 0x01, 0x01,
};

alignas(16) static constexpr uint8_t kUtf8IncompleteMask[16] = {
    0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF,
    0xFF, 0xFF, 0xFF, 0xFF, 0xFF,
    0xEF, // byte 13: >= 0xF0 is incomplete 4-byte sequence
    0xDF, // byte 14: >= 0xE0 is incomplete 3/4-byte sequence
    0xBF, // byte 15: >= 0xC0 is incomplete 2/3/4-byte sequence
};

#endif

#if defined(__ARM_NEON) && defined(__aarch64__)

inline bool validate_utf8_neon(const uint8_t* data, size_t len, uint64_t* bad_offset) noexcept {
    if (len < 16) return validate_utf8_scalar(data, len, 0, bad_offset);

    const uint8x16_t t1 = vld1q_u8(kUtf8Byte1High);
    const uint8x16_t t2 = vld1q_u8(kUtf8Byte1Low);
    const uint8x16_t t3 = vld1q_u8(kUtf8Byte2HighExact);
    const uint8x16_t mask_inc = vld1q_u8(kUtf8IncompleteMask);
    const uint8x16_t v_0f = vdupq_n_u8(0x0Fu);
    const uint8x16_t v_df = vdupq_n_u8(0xDFu);
    const uint8x16_t v_ef = vdupq_n_u8(0xEFu);
    const uint8x16_t v_80 = vdupq_n_u8(0x80u);
    const uint8x16_t v_zero = vdupq_n_u8(0u);

    uint8x16_t prev_input = v_zero;
    uint8x16_t prev_incomplete = v_zero;
    uint8x16_t error = v_zero;

    size_t i = 0;
    while (i + 16 <= len) {
        // Ultra-fast 32-byte ASCII loop when no incomplete sequence is carried in
        if (vmaxvq_u8(prev_incomplete) == 0) {
            while (i + 32 <= len) {
                uint8x16_t v0 = vld1q_u8(data + i);
                uint8x16_t v1 = vld1q_u8(data + i + 16);
                if (vmaxvq_u8(vorrq_u8(v0, v1)) >= 0x80u) break;
                prev_input = v1;
                i += 32;
            }
            if (i + 16 > len) break;
        }

        uint8x16_t input = vld1q_u8(data + i);
        if (vmaxvq_u8(input) < 0x80u) {
            // Pure ASCII chunk: only invalid if previous chunk ended mid-sequence
            error = vorrq_u8(error, prev_incomplete);
            prev_input = input;
            prev_incomplete = v_zero;
        } else {
            uint8x16_t prev1 = vextq_u8(prev_input, input, 15);
            uint8x16_t prev2 = vextq_u8(prev_input, input, 14);
            uint8x16_t prev3 = vextq_u8(prev_input, input, 13);

            uint8x16_t sc = vqtbl1q_u8(t1, vshrq_n_u8(prev1, 4));
            sc = vandq_u8(sc, vqtbl1q_u8(t2, vandq_u8(prev1, v_0f)));
            sc = vandq_u8(sc, vqtbl1q_u8(t3, vshrq_n_u8(input, 4)));

            // Must be 3rd or 4th byte of a multi-byte sequence iff prev2 >= 0xE0 or prev3 >= 0xF0
            uint8x16_t is_3rd = vqsubq_u8(prev2, v_df);
            uint8x16_t is_4th = vqsubq_u8(prev3, v_ef);
            uint8x16_t must23 = vcgtq_u8(vorrq_u8(is_3rd, is_4th), v_zero);
            uint8x16_t must23_80 = vandq_u8(must23, v_80);

            error = vorrq_u8(error, veorq_u8(sc, must23_80));
            prev_input = input;
            prev_incomplete = vqsubq_u8(input, mask_inc);
        }
        i += 16;
    }

    if (vmaxvq_u8(error) != 0) {
        // Error occurred inside SIMD pass: locate exact first invalid byte with scalar pass
        if (bad_offset) validate_utf8_scalar(data, len, 0, bad_offset);
        return false;
    }

    if (i == len) {
        if (vmaxvq_u8(prev_incomplete) != 0) {
            if (bad_offset) validate_utf8_scalar(data, len, len > 4 ? len - 4 : 0, bad_offset);
            return false;
        }
        return true;
    }

    // Back up up to 3 bytes if previous chunk ended with an incomplete sequence
    size_t tail_start = i;
    if (vmaxvq_u8(prev_incomplete) != 0) {
        // Walk back to the lead byte of the incomplete sequence (at most 3 bytes)
        size_t back = 1;
        while (back <= 3 && back <= i && (data[i - back] & 0xC0u) == 0x80u) ++back;
        tail_start = i - back;
    }
    return validate_utf8_scalar(data, len, tail_start, bad_offset);
}

#elif defined(__wasm_simd128__)

inline bool validate_utf8_wasm_simd(const uint8_t* data, size_t len, uint64_t* bad_offset) noexcept {
    if (len < 16) return validate_utf8_scalar(data, len, 0, bad_offset);

    const v128_t t1 = wasm_v128_load(kUtf8Byte1High);
    const v128_t t2 = wasm_v128_load(kUtf8Byte1Low);
    const v128_t t3 = wasm_v128_load(kUtf8Byte2HighExact);
    const v128_t mask_inc = wasm_v128_load(kUtf8IncompleteMask);
    const v128_t v_0f = wasm_i8x16_splat(0x0F);
    const v128_t v_df = wasm_u8x16_splat(0xDF);
    const v128_t v_ef = wasm_u8x16_splat(0xEF);
    const v128_t v_80 = wasm_u8x16_splat(0x80);
    const v128_t v_zero = wasm_i8x16_splat(0);

    v128_t prev_input = v_zero;
    v128_t prev_incomplete = v_zero;
    v128_t error = v_zero;

    size_t i = 0;
    while (i + 16 <= len) {
        if (!wasm_v128_any_true(prev_incomplete)) {
            while (i + 32 <= len) {
                v128_t v0 = wasm_v128_load(data + i);
                v128_t v1 = wasm_v128_load(data + i + 16);
                if (wasm_i8x16_bitmask(wasm_v128_or(v0, v1)) != 0) break;
                prev_input = v1;
                i += 32;
            }
            if (i + 16 > len) break;
        }

        v128_t input = wasm_v128_load(data + i);
        if (wasm_i8x16_bitmask(input) == 0) {
            error = wasm_v128_or(error, prev_incomplete);
            prev_input = input;
            prev_incomplete = v_zero;
        } else {
            v128_t prev1 = wasm_i8x16_shuffle(prev_input, input, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30);
            v128_t prev2 = wasm_i8x16_shuffle(prev_input, input, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29);
            v128_t prev3 = wasm_i8x16_shuffle(prev_input, input, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28);

            v128_t sc = wasm_i8x16_swizzle(t1, wasm_u8x16_shr(prev1, 4));
            sc = wasm_v128_and(sc, wasm_i8x16_swizzle(t2, wasm_v128_and(prev1, v_0f)));
            sc = wasm_v128_and(sc, wasm_i8x16_swizzle(t3, wasm_u8x16_shr(input, 4)));

            v128_t is_3rd = wasm_u8x16_sub_sat(prev2, v_df);
            v128_t is_4th = wasm_u8x16_sub_sat(prev3, v_ef);
            v128_t must23 = wasm_u8x16_gt(wasm_v128_or(is_3rd, is_4th), v_zero);
            v128_t must23_80 = wasm_v128_and(must23, v_80);

            error = wasm_v128_or(error, wasm_v128_xor(sc, must23_80));
            prev_input = input;
            prev_incomplete = wasm_u8x16_sub_sat(input, mask_inc);
        }
        i += 16;
    }

    if (wasm_v128_any_true(error)) {
        if (bad_offset) validate_utf8_scalar(data, len, 0, bad_offset);
        return false;
    }

    if (i == len) {
        if (wasm_v128_any_true(prev_incomplete)) {
            if (bad_offset) validate_utf8_scalar(data, len, len > 4 ? len - 4 : 0, bad_offset);
            return false;
        }
        return true;
    }

    size_t tail_start = i;
    if (wasm_v128_any_true(prev_incomplete)) {
        size_t back = 1;
        while (back <= 3 && back <= i && (data[i - back] & 0xC0u) == 0x80u) ++back;
        tail_start = i - back;
    }
    return validate_utf8_scalar(data, len, tail_start, bad_offset);
}

#endif

} // namespace

bool validate_utf8(const uint8_t* data, size_t len, uint64_t* bad_offset) noexcept {
#if defined(__ARM_NEON) && defined(__aarch64__)
    return validate_utf8_neon(data, len, bad_offset);
#elif defined(__wasm_simd128__)
    return validate_utf8_wasm_simd(data, len, bad_offset);
#else
    return validate_utf8_scalar(data, len, 0, bad_offset);
#endif
}

} // namespace reaktor::struct_v4
