#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <string>

namespace reaktor::struct_v4 {

std::array<uint8_t, 32> sha256(const uint8_t* data, size_t len) noexcept;
std::string sha256_hex(const uint8_t* data, size_t len);
uint64_t sha256_u64_le(const uint8_t* data, size_t len) noexcept;
std::array<uint8_t, 16> compute_block_digest128(const uint8_t* image, size_t len) noexcept;

bool validate_utf8(const uint8_t* data, size_t len, uint64_t* bad_offset = nullptr) noexcept;

} // namespace reaktor::struct_v4
