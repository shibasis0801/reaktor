// Generated from spec/gate.spec.json by spec/gen_spec.py.
#pragma once
#include <cstdint>

namespace reaktor::gate {

inline constexpr std::uint64_t spec_fingerprint = 0x38aacbf2beb71595ull;
inline constexpr std::uint32_t coverage[] = {1, 3, 7, 15, 31, 33, 127, 255, 511, 1023, 2047, 4095};
inline constexpr std::uint32_t seat_rules[] = {0, 1, 1, 2};
inline constexpr std::uint32_t required_evidence[] = {0, 2, 2, 2, 2, 2, 2, 2, 2};
inline constexpr std::uint32_t proof_evidence[] = {0, 1, 2, 2};
inline constexpr int approval_steps[][4] = {
    {1, -1, 2, 4},
    {-1, 3, 2, 4},
    {-1, -1, -1, -1},
    {-1, -1, -1, -1},
    {-1, -1, -1, -1},
};

}
