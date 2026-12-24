#pragma once

#include <cstddef>
#include <cstdint>
#include <cstring>
#include <string_view>
#include <utility>

namespace reaktor::struct_v4 {

inline uint16_t load_u16(const uint8_t* p) noexcept { uint16_t v; std::memcpy(&v, p, 2); return v; }
inline uint32_t load_u32(const uint8_t* p) noexcept { uint32_t v; std::memcpy(&v, p, 4); return v; }
inline int32_t  load_i32(const uint8_t* p) noexcept { int32_t  v; std::memcpy(&v, p, 4); return v; }
inline uint64_t load_u64(const uint8_t* p) noexcept { uint64_t v; std::memcpy(&v, p, 8); return v; }
inline int64_t  load_i64(const uint8_t* p) noexcept { int64_t  v; std::memcpy(&v, p, 8); return v; }
inline float    load_f32(const uint8_t* p) noexcept { float    v; std::memcpy(&v, p, 4); return v; }
inline double   load_f64(const uint8_t* p) noexcept { double   v; std::memcpy(&v, p, 8); return v; }

inline void store_u16(uint8_t* p, uint16_t v) noexcept { std::memcpy(p, &v, 2); }
inline void store_u32(uint8_t* p, uint32_t v) noexcept { std::memcpy(p, &v, 4); }
inline void store_i32(uint8_t* p, int32_t  v) noexcept { std::memcpy(p, &v, 4); }
inline void store_u64(uint8_t* p, uint64_t v) noexcept { std::memcpy(p, &v, 8); }
inline void store_i64(uint8_t* p, int64_t  v) noexcept { std::memcpy(p, &v, 8); }
inline void store_f32(uint8_t* p, float    v) noexcept { std::memcpy(p, &v, 4); }
inline void store_f64(uint8_t* p, double   v) noexcept { std::memcpy(p, &v, 8); }

inline constexpr uint64_t align_up(uint64_t v, uint64_t a) noexcept {
    return (v + (a - 1)) & ~(a - 1);
}

inline uint8_t align_to_pow2(uint32_t a) noexcept {
    uint8_t p = 0;
    while ((1u << p) < a && p < 6) ++p;
    return p;
}

inline bool bytes_all_zero(const uint8_t* p, size_t n) noexcept {
    size_t i = 0;
    while (i + 8 <= n) {
        if (load_u64(p + i) != 0ULL) return false;
        i += 8;
    }
    while (i < n) {
        if (p[i] != 0) return false;
        ++i;
    }
    return true;
}

inline std::pair<uint64_t, uint64_t> encode_str16_inline_key(std::string_view s) noexcept {
    uint8_t tmp[16] = {};
    uint32_t n = static_cast<uint32_t>(s.size());
    store_u32(tmp, n);
    if (n <= 12) std::memcpy(tmp + 4, s.data(), n);
    return {load_u64(tmp), load_u64(tmp + 8)};
}

} // namespace reaktor::struct_v4
