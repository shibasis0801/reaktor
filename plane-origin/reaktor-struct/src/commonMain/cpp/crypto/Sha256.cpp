#include "reaktor_struct/crypto.hpp"
#include "reaktor_struct/memory.hpp"
#include "reaktor_struct/spec.hpp"

#include <algorithm>
#include <cstring>
#include <limits>

#if defined(__APPLE__) && !defined(REAKTOR_SHA256_DISABLE_COMMONCRYPTO)
#define REAKTOR_SHA256_USE_COMMONCRYPTO 1
#include <CommonCrypto/CommonDigest.h>
#endif

#if defined(__aarch64__) && !defined(REAKTOR_SHA256_FORCE_SCALAR)
#include <arm_neon.h>
#if defined(__linux__) || defined(__ANDROID__)
#include <sys/auxv.h>
#ifndef HWCAP_SHA2
#define HWCAP_SHA2 (1UL << 6)
#endif
#define REAKTOR_SHA256_RUNTIME_ARM64_SHA2 1
#elif defined(__ARM_FEATURE_SHA2)
#define REAKTOR_SHA256_STATIC_ARM64_SHA2 1
#endif
#endif

namespace reaktor::struct_v4 {

namespace {

static constexpr uint32_t kSha256K[64] = {
    0x428a2f98u,0x71374491u,0xb5c0fbcfu,0xe9b5dba5u,0x3956c25bu,0x59f111f1u,0x923f82a4u,0xab1c5ed5u,
    0xd807aa98u,0x12835b01u,0x243185beu,0x550c7dc3u,0x72be5d74u,0x80deb1feu,0x9bdc06a7u,0xc19bf174u,
    0xe49b69c1u,0xefbe4786u,0x0fc19dc6u,0x240ca1ccu,0x2de92c6fu,0x4a7484aau,0x5cb0a9dcu,0x76f988dau,
    0x983e5152u,0xa831c66du,0xb00327c8u,0xbf597fc7u,0xc6e00bf3u,0xd5a79147u,0x06ca6351u,0x14292967u,
    0x27b70a85u,0x2e1b2138u,0x4d2c6dfcu,0x53380d13u,0x650a7354u,0x766a0abbu,0x81c2c92eu,0x92722c85u,
    0xa2bfe8a1u,0xa81a664bu,0xc24b8b70u,0xc76c51a3u,0xd192e819u,0xd6990624u,0xf40e3585u,0x106aa070u,
    0x19a4c116u,0x1e376c08u,0x2748774cu,0x34b0bcb5u,0x391c0cb3u,0x4ed8aa4au,0x5b9cca4fu,0x682e6ff3u,
    0x748f82eeu,0x78a5636fu,0x84c87814u,0x8cc70208u,0x90befffau,0xa4506cebu,0xbef9a3f7u,0xc67178f2u
};

#if !defined(REAKTOR_SHA256_STATIC_ARM64_SHA2)
inline uint32_t rotr32(uint32_t x, uint32_t n) noexcept { return (x >> n) | (x << (32 - n)); }
#endif

#if defined(REAKTOR_SHA256_RUNTIME_ARM64_SHA2) || defined(REAKTOR_SHA256_STATIC_ARM64_SHA2)

#if defined(REAKTOR_SHA256_RUNTIME_ARM64_SHA2)
__attribute__((target("+sha2")))
#endif
void compress_blocks_arm64_sha2(uint32_t h[8], const uint8_t* p, size_t num_blocks) noexcept {
    uint32x4_t state0 = vld1q_u32(h + 0);
    uint32x4_t state1 = vld1q_u32(h + 4);
    for (size_t blk = 0; blk < num_blocks; ++blk, p += 64) {
        uint32x4_t abcd = state0;
        uint32x4_t efgh = state1;

        uint32x4_t m0 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(p + 0)));
        uint32x4_t m1 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(p + 16)));
        uint32x4_t m2 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(p + 32)));
        uint32x4_t m3 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(p + 48)));

#define REAKTOR_SHA2_STEP4(msg, kptr)                                      \
    do {                                                                    \
        uint32x4_t wk_ = vaddq_u32((msg), vld1q_u32(kptr));                 \
        uint32x4_t prev_abcd_ = abcd;                                       \
        abcd = vsha256hq_u32(abcd, efgh, wk_);                              \
        efgh = vsha256h2q_u32(efgh, prev_abcd_, wk_);                       \
    } while (0)

        REAKTOR_SHA2_STEP4(m0, kSha256K + 0);  m0 = vsha256su1q_u32(vsha256su0q_u32(m0, m1), m2, m3);
        REAKTOR_SHA2_STEP4(m1, kSha256K + 4);  m1 = vsha256su1q_u32(vsha256su0q_u32(m1, m2), m3, m0);
        REAKTOR_SHA2_STEP4(m2, kSha256K + 8);  m2 = vsha256su1q_u32(vsha256su0q_u32(m2, m3), m0, m1);
        REAKTOR_SHA2_STEP4(m3, kSha256K + 12); m3 = vsha256su1q_u32(vsha256su0q_u32(m3, m0), m1, m2);

        REAKTOR_SHA2_STEP4(m0, kSha256K + 16); m0 = vsha256su1q_u32(vsha256su0q_u32(m0, m1), m2, m3);
        REAKTOR_SHA2_STEP4(m1, kSha256K + 20); m1 = vsha256su1q_u32(vsha256su0q_u32(m1, m2), m3, m0);
        REAKTOR_SHA2_STEP4(m2, kSha256K + 24); m2 = vsha256su1q_u32(vsha256su0q_u32(m2, m3), m0, m1);
        REAKTOR_SHA2_STEP4(m3, kSha256K + 28); m3 = vsha256su1q_u32(vsha256su0q_u32(m3, m0), m1, m2);

        REAKTOR_SHA2_STEP4(m0, kSha256K + 32); m0 = vsha256su1q_u32(vsha256su0q_u32(m0, m1), m2, m3);
        REAKTOR_SHA2_STEP4(m1, kSha256K + 36); m1 = vsha256su1q_u32(vsha256su0q_u32(m1, m2), m3, m0);
        REAKTOR_SHA2_STEP4(m2, kSha256K + 40); m2 = vsha256su1q_u32(vsha256su0q_u32(m2, m3), m0, m1);
        REAKTOR_SHA2_STEP4(m3, kSha256K + 44); m3 = vsha256su1q_u32(vsha256su0q_u32(m3, m0), m1, m2);

        REAKTOR_SHA2_STEP4(m0, kSha256K + 48);
        REAKTOR_SHA2_STEP4(m1, kSha256K + 52);
        REAKTOR_SHA2_STEP4(m2, kSha256K + 56);
        REAKTOR_SHA2_STEP4(m3, kSha256K + 60);

#undef REAKTOR_SHA2_STEP4

        state0 = vaddq_u32(state0, abcd);
        state1 = vaddq_u32(state1, efgh);
    }
    vst1q_u32(h + 0, state0);
    vst1q_u32(h + 4, state1);
}

#endif

#if !defined(REAKTOR_SHA256_STATIC_ARM64_SHA2)
void compress_blocks_scalar(uint32_t h[8], const uint8_t* p, size_t num_blocks) noexcept {
    for (size_t blk = 0; blk < num_blocks; ++blk, p += 64) {
        uint32_t w[64];
        for (int i = 0; i < 16; ++i) {
            w[i] = (uint32_t(p[i*4]) << 24) | (uint32_t(p[i*4+1]) << 16) |
                   (uint32_t(p[i*4+2]) << 8) | uint32_t(p[i*4+3]);
        }
        for (int i = 16; i < 64; ++i) {
            uint32_t s0 = rotr32(w[i-15], 7) ^ rotr32(w[i-15], 18) ^ (w[i-15] >> 3);
            uint32_t s1 = rotr32(w[i-2], 17) ^ rotr32(w[i-2], 19) ^ (w[i-2] >> 10);
            w[i] = w[i-16] + s0 + w[i-7] + s1;
        }
        uint32_t a=h[0], b=h[1], c=h[2], d=h[3], e=h[4], f=h[5], g=h[6], hh=h[7];
        for (int i = 0; i < 64; ++i) {
            uint32_t S1 = rotr32(e, 6) ^ rotr32(e, 11) ^ rotr32(e, 25);
            uint32_t ch = (e & f) ^ ((~e) & g);
            uint32_t t1 = hh + S1 + ch + kSha256K[i] + w[i];
            uint32_t S0 = rotr32(a, 2) ^ rotr32(a, 13) ^ rotr32(a, 22);
            uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            uint32_t t2 = S0 + maj;
            hh = g; g = f; f = e; e = d + t1;
            d = c; c = b; b = a; a = t1 + t2;
        }
        h[0]+=a; h[1]+=b; h[2]+=c; h[3]+=d; h[4]+=e; h[5]+=f; h[6]+=g; h[7]+=hh;
    }
}
#endif

#if defined(REAKTOR_SHA256_RUNTIME_ARM64_SHA2)
inline bool arm64_has_sha2() noexcept {
    static const bool supported = (getauxval(AT_HWCAP) & HWCAP_SHA2) != 0;
    return supported;
}
#endif

struct Sha256Ctx {
    uint32_t h[8] = {
        0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
        0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u
    };
    uint8_t block[64] = {};
    size_t block_len = 0;
    uint64_t total_bits = 0;

    inline void compress_many(const uint8_t* p, size_t nblocks) noexcept {
#if defined(REAKTOR_SHA256_STATIC_ARM64_SHA2)
        compress_blocks_arm64_sha2(h, p, nblocks);
#elif defined(REAKTOR_SHA256_RUNTIME_ARM64_SHA2)
        if (__builtin_expect(arm64_has_sha2(), 1)) {
            compress_blocks_arm64_sha2(h, p, nblocks);
        } else {
            compress_blocks_scalar(h, p, nblocks);
        }
#else
        compress_blocks_scalar(h, p, nblocks);
#endif
    }

    void update(const uint8_t* data, size_t len) noexcept {
        total_bits += uint64_t(len) * 8ULL;
        size_t i = 0;
        if (block_len > 0) {
            size_t take = std::min(len, 64 - block_len);
            std::memcpy(block + block_len, data, take);
            block_len += take;
            i += take;
            if (block_len == 64) { compress_many(block, 1); block_len = 0; }
        }
        size_t full_blocks = (len - i) >> 6;
        if (full_blocks > 0) {
            compress_many(data + i, full_blocks);
            i += full_blocks << 6;
        }
        if (i < len) {
            block_len = len - i;
            std::memcpy(block, data + i, block_len);
        }
    }

    std::array<uint8_t, 32> final_bytes() noexcept {
        block[block_len++] = 0x80;
        if (block_len > 56) {
            std::memset(block + block_len, 0, 64 - block_len);
            compress_many(block, 1);
            block_len = 0;
        }
        std::memset(block + block_len, 0, 56 - block_len);
        for (int i = 0; i < 8; ++i) {
            block[56 + i] = static_cast<uint8_t>((total_bits >> (56 - i * 8)) & 0xFFu);
        }
        compress_many(block, 1);
        std::array<uint8_t, 32> out{};
        for (int i = 0; i < 8; ++i) {
            out[i*4 + 0] = static_cast<uint8_t>((h[i] >> 24) & 0xFFu);
            out[i*4 + 1] = static_cast<uint8_t>((h[i] >> 16) & 0xFFu);
            out[i*4 + 2] = static_cast<uint8_t>((h[i] >>  8) & 0xFFu);
            out[i*4 + 3] = static_cast<uint8_t>( h[i]        & 0xFFu);
        }
        return out;
    }
};

#if defined(REAKTOR_SHA256_USE_COMMONCRYPTO)
// On Apple Silicon, inline ARMv8.2 SHA-2 beats CommonCrypto dylib/PLT overhead for inputs <= 512 B
// (38 ns vs 53 ns at 64 B), while CommonCrypto's hand-unrolled assembly leads above 512 B (3.01 GB/s).
static constexpr size_t kAppleInlineSha2Threshold = 512;

inline void cc_update_all(CC_SHA256_CTX& ctx, const uint8_t* data, size_t len) noexcept {
    constexpr size_t kMaxChunk = static_cast<size_t>(std::numeric_limits<CC_LONG>::max());
    size_t offset = 0;
    while (offset < len) {
        const size_t chunk = std::min(len - offset, kMaxChunk);
        CC_SHA256_Update(&ctx, data + offset, static_cast<CC_LONG>(chunk));
        offset += chunk;
    }
}
#endif

} // namespace

std::array<uint8_t, 32> sha256(const uint8_t* data, size_t len) noexcept {
#if defined(REAKTOR_SHA256_USE_COMMONCRYPTO)
#if defined(REAKTOR_SHA256_STATIC_ARM64_SHA2)
    if (len <= kAppleInlineSha2Threshold) {
        Sha256Ctx ctx;
        if (data && len > 0) ctx.update(data, len);
        return ctx.final_bytes();
    }
#endif
    CC_SHA256_CTX ctx;
    CC_SHA256_Init(&ctx);
    if (data && len > 0) cc_update_all(ctx, data, len);
    std::array<uint8_t, 32> out{};
    CC_SHA256_Final(out.data(), &ctx);
    return out;
#else
    Sha256Ctx ctx;
    if (data && len > 0) ctx.update(data, len);
    return ctx.final_bytes();
#endif
}

std::string sha256_hex(const uint8_t* data, size_t len) {
    auto d = sha256(data, len);
    static constexpr char HEX[] = "0123456789abcdef";
    std::string s(64, '0');
    for (size_t i = 0; i < 32; ++i) {
        s[i * 2]     = HEX[d[i] >> 4];
        s[i * 2 + 1] = HEX[d[i] & 0x0Fu];
    }
    return s;
}

uint64_t sha256_u64_le(const uint8_t* data, size_t len) noexcept {
    auto d = sha256(data, len);
    return load_u64(d.data());
}

std::array<uint8_t, 16> compute_block_digest128(const uint8_t* image, size_t len) noexcept {
    static constexpr uint8_t ZEROS[16] = {};
#if defined(REAKTOR_SHA256_USE_COMMONCRYPTO)
#if defined(REAKTOR_SHA256_STATIC_ARM64_SHA2)
    if (len <= kAppleInlineSha2Threshold) {
        Sha256Ctx ctx;
        if (len >= spec::HDR_SIZE_BYTES) {
            ctx.update(image, spec::HDR_OFF_DIGEST);
            ctx.update(ZEROS, 16);
            if (len > spec::HDR_SIZE_BYTES) {
                ctx.update(image + spec::HDR_SIZE_BYTES, len - spec::HDR_SIZE_BYTES);
            }
        } else if (image && len > 0) {
            ctx.update(image, len);
        }
        auto full = ctx.final_bytes();
        std::array<uint8_t, 16> out{};
        std::memcpy(out.data(), full.data(), 16);
        return out;
    }
#endif
    CC_SHA256_CTX ctx;
    CC_SHA256_Init(&ctx);
    if (len >= spec::HDR_SIZE_BYTES) {
        cc_update_all(ctx, image, spec::HDR_OFF_DIGEST);
        CC_SHA256_Update(&ctx, ZEROS, 16);
        if (len > spec::HDR_SIZE_BYTES) {
            cc_update_all(ctx, image + spec::HDR_SIZE_BYTES, len - spec::HDR_SIZE_BYTES);
        }
    } else if (image && len > 0) {
        cc_update_all(ctx, image, len);
    }
    uint8_t full[CC_SHA256_DIGEST_LENGTH];
    CC_SHA256_Final(full, &ctx);
    std::array<uint8_t, 16> out{};
    std::memcpy(out.data(), full, 16);
    return out;
#else
    Sha256Ctx ctx;
    if (len >= spec::HDR_SIZE_BYTES) {
        ctx.update(image, spec::HDR_OFF_DIGEST);
        ctx.update(ZEROS, 16);
        if (len > spec::HDR_SIZE_BYTES) {
            ctx.update(image + spec::HDR_SIZE_BYTES, len - spec::HDR_SIZE_BYTES);
        }
    } else if (image && len > 0) {
        ctx.update(image, len);
    }
    auto full = ctx.final_bytes();
    std::array<uint8_t, 16> out{};
    std::memcpy(out.data(), full.data(), 16);
    return out;
#endif
}

} // namespace reaktor::struct_v4
