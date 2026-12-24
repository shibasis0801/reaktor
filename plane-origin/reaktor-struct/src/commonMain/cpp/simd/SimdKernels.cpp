#include "reaktor_struct/reaktor_struct.h"
#include "reaktor_struct/memory.hpp"

#if defined(__ARM_NEON) && defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__wasm_simd128__)
#include <wasm_simd128.h>
#endif

extern "C" {

using namespace reaktor::struct_v4;

double rs_sum_f64_i32_strided(const uint8_t* rows_base, uint32_t count, uint32_t stride,
                              uint32_t f64_off, uint32_t i32_off) {
    if (!rows_base || !stride || count > PTRDIFF_MAX / stride) return 0;
    if (uint64_t(f64_off) + 8 > stride || uint64_t(i32_off) + 4 > stride) return 0;

    double s0 = 0.0, s1 = 0.0, s2 = 0.0, s3 = 0.0;
    const uint8_t* p = rows_base;
    uint32_t i = 0;
    for (; count - i >= 4; i += 4, p += size_t(stride) * 4) {
        s0 += load_f64(p + 0 * stride + f64_off) + double(load_i32(p + 0 * stride + i32_off));
        s1 += load_f64(p + 1 * size_t(stride) + f64_off) + double(load_i32(p + 1 * size_t(stride) + i32_off));
        s2 += load_f64(p + 2 * size_t(stride) + f64_off) + double(load_i32(p + 2 * size_t(stride) + i32_off));
        s3 += load_f64(p + 3 * size_t(stride) + f64_off) + double(load_i32(p + 3 * size_t(stride) + i32_off));
    }
    double s = (s0 + s1) + (s2 + s3);
    for (; i < count; ++i, p += stride) {
        s += load_f64(p + f64_off) + double(load_i32(p + i32_off));
    }
    return s;
}

uint64_t rs_count_filter_u8_i32(const uint8_t* rows_base, uint32_t count, uint32_t stride,
                                uint32_t u8_off, uint32_t i32_off, int32_t gt_threshold) {
    if (!rows_base || !stride || count > PTRDIFF_MAX / stride) return 0;
    if (uint64_t(u8_off) + 1 > stride || uint64_t(i32_off) + 4 > stride) return 0;

    /* 4-way branchless scalar ILP beats stack-gathered NEON/Wasm SIMD on strided rows
     * (measured across Apple M4 Pro, A16, Snapdragon 8 Gen 2, and V8 Wasm SIMD128). */
    uint64_t c0 = 0, c1 = 0, c2 = 0, c3 = 0;
    const uint8_t* p = rows_base;
    uint32_t i = 0;
    const size_t s1 = stride;
    const size_t s2 = s1 * 2;
    const size_t s3 = s1 * 3;
    const size_t s4 = s1 * 4;
    for (; count - i >= 4; i += 4, p += s4) {
        c0 += (p[u8_off] != 0) & (load_i32(p + i32_off) > gt_threshold);
        c1 += (p[s1 + u8_off] != 0) & (load_i32(p + s1 + i32_off) > gt_threshold);
        c2 += (p[s2 + u8_off] != 0) & (load_i32(p + s2 + i32_off) > gt_threshold);
        c3 += (p[s3 + u8_off] != 0) & (load_i32(p + s3 + i32_off) > gt_threshold);
    }
    uint64_t c = (c0 + c1) + (c2 + c3);
    for (; i < count; ++i, p += s1) {
        c += (p[u8_off] != 0) & (load_i32(p + i32_off) > gt_threshold);
    }
    return c;
}

uint32_t rs_filter_indices_u8_i32(const uint8_t* rows_base, uint32_t count, uint32_t stride,
                                  uint32_t u8_off, uint32_t i32_off, int32_t gt_threshold,
                                  uint32_t* out_indices) {
    if (!rows_base || !stride || count > PTRDIFF_MAX / stride || !out_indices) return 0;
    if (uint64_t(u8_off) + 1 > stride || uint64_t(i32_off) + 4 > stride) return 0;

    uint32_t out = 0;
    const uint8_t* p = rows_base;
    for (uint32_t i = 0; i < count; ++i, p += stride) {
        uint32_t m = (p[u8_off] != 0) & (load_i32(p + i32_off) > gt_threshold);
        out_indices[out] = i;
        out += m;
    }
    return out;
}

uint64_t rs_count_str16_eq(const uint8_t* rows_base, uint32_t count, uint32_t stride,
                           uint32_t str_off, uint64_t k0, uint64_t k1) {
    if (!rows_base || !stride || count > PTRDIFF_MAX / stride) return 0;
    if (uint64_t(str_off) + 16 > stride) return 0;

#if defined(__ARM_NEON) && defined(__aarch64__)
    const uint64x2_t key = vcombine_u64(vdup_n_u64(k0), vdup_n_u64(k1));
    uint64_t c0 = 0, c1 = 0, c2 = 0, c3 = 0;
    const uint8_t* p = rows_base;
    uint32_t i = 0;
    for (; count - i >= 4; i += 4, p += size_t(stride) * 4) {
        uint64x2_t eq0 = vceqq_u64(vreinterpretq_u64_u8(vld1q_u8(p + 0 * stride + str_off)), key);
        uint64x2_t eq1 = vceqq_u64(vreinterpretq_u64_u8(vld1q_u8(p + 1 * size_t(stride) + str_off)), key);
        uint64x2_t eq2 = vceqq_u64(vreinterpretq_u64_u8(vld1q_u8(p + 2 * size_t(stride) + str_off)), key);
        uint64x2_t eq3 = vceqq_u64(vreinterpretq_u64_u8(vld1q_u8(p + 3 * size_t(stride) + str_off)), key);
        c0 += uint64_t(vminvq_u32(vreinterpretq_u32_u64(eq0)) == 0xFFFFFFFFu);
        c1 += uint64_t(vminvq_u32(vreinterpretq_u32_u64(eq1)) == 0xFFFFFFFFu);
        c2 += uint64_t(vminvq_u32(vreinterpretq_u32_u64(eq2)) == 0xFFFFFFFFu);
        c3 += uint64_t(vminvq_u32(vreinterpretq_u32_u64(eq3)) == 0xFFFFFFFFu);
    }
    uint64_t c = (c0 + c1) + (c2 + c3);
    for (; i < count; ++i, p += stride) {
        uint64x2_t eq = vceqq_u64(vreinterpretq_u64_u8(vld1q_u8(p + str_off)), key);
        c += uint64_t(vminvq_u32(vreinterpretq_u32_u64(eq)) == 0xFFFFFFFFu);
    }
    return c;
#elif defined(__wasm_simd128__)
    const v128_t key = wasm_u64x2_make(k0, k1);
    uint64_t c = 0;
    const uint8_t* p = rows_base;
    for (uint32_t i = 0; i < count; ++i, p += stride) {
        v128_t v = wasm_v128_load(p + str_off);
        c += uint64_t(wasm_i8x16_all_true(wasm_i64x2_eq(v, key)));
    }
    return c;
#else
    uint64_t c0 = 0, c1 = 0, c2 = 0, c3 = 0;
    const uint8_t* p = rows_base;
    uint32_t i = 0;
    for (; count - i >= 4; i += 4, p += size_t(stride) * 4) {
        c0 += uint64_t(load_u64(p + 0 * stride + str_off) == k0) & uint64_t(load_u64(p + 0 * stride + str_off + 8) == k1);
        c1 += uint64_t(load_u64(p + 1 * size_t(stride) + str_off) == k0) & uint64_t(load_u64(p + 1 * size_t(stride) + str_off + 8) == k1);
        c2 += uint64_t(load_u64(p + 2 * size_t(stride) + str_off) == k0) & uint64_t(load_u64(p + 2 * size_t(stride) + str_off + 8) == k1);
        c3 += uint64_t(load_u64(p + 3 * size_t(stride) + str_off) == k0) & uint64_t(load_u64(p + 3 * size_t(stride) + str_off + 8) == k1);
    }
    uint64_t c = (c0 + c1) + (c2 + c3);
    for (; i < count; ++i, p += stride) {
        c += uint64_t(load_u64(p + str_off) == k0) & uint64_t(load_u64(p + str_off + 8) == k1);
    }
    return c;
#endif
}

double rs_sum_f64_contiguous(const double* data, uint32_t count) {
    if (!data || count > PTRDIFF_MAX / sizeof(double)) return 0.0;
#if defined(__ARM_NEON) && defined(__aarch64__)
    float64x2_t a0 = vdupq_n_f64(0.0);
    float64x2_t a1 = vdupq_n_f64(0.0);
    float64x2_t a2 = vdupq_n_f64(0.0);
    float64x2_t a3 = vdupq_n_f64(0.0);
    uint32_t i = 0;
    for (; count - i >= 8; i += 8) {
        a0 = vaddq_f64(a0, vld1q_f64(data + i + 0));
        a1 = vaddq_f64(a1, vld1q_f64(data + i + 2));
        a2 = vaddq_f64(a2, vld1q_f64(data + i + 4));
        a3 = vaddq_f64(a3, vld1q_f64(data + i + 6));
    }
    float64x2_t s = vaddq_f64(vaddq_f64(a0, a1), vaddq_f64(a2, a3));
    double total = vgetq_lane_f64(s, 0) + vgetq_lane_f64(s, 1);
    for (; i < count; ++i) total += data[i];
    return total;
#elif defined(__wasm_simd128__)
    v128_t a0 = wasm_f64x2_splat(0.0);
    v128_t a1 = wasm_f64x2_splat(0.0);
    v128_t a2 = wasm_f64x2_splat(0.0);
    v128_t a3 = wasm_f64x2_splat(0.0);
    uint32_t i = 0;
    for (; count - i >= 8; i += 8) {
        a0 = wasm_f64x2_add(a0, wasm_v128_load(data + i + 0));
        a1 = wasm_f64x2_add(a1, wasm_v128_load(data + i + 2));
        a2 = wasm_f64x2_add(a2, wasm_v128_load(data + i + 4));
        a3 = wasm_f64x2_add(a3, wasm_v128_load(data + i + 6));
    }
    v128_t s = wasm_f64x2_add(wasm_f64x2_add(a0, a1), wasm_f64x2_add(a2, a3));
    double total = wasm_f64x2_extract_lane(s, 0) + wasm_f64x2_extract_lane(s, 1);
    for (; i < count; ++i) total += data[i];
    return total;
#else
    double s0 = 0, s1 = 0, s2 = 0, s3 = 0;
    uint32_t i = 0;
    for (; count - i >= 4; i += 4) {
        s0 += data[i]; s1 += data[i+1]; s2 += data[i+2]; s3 += data[i+3];
    }
    double total = (s0 + s1) + (s2 + s3);
    for (; i < count; ++i) total += data[i];
    return total;
#endif
}

} // extern "C"
