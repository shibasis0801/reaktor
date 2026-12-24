#pragma once

#include "reaktor_struct/schema.hpp"

#include <array>
#include <cstddef>
#include <cstdint>
#include <optional>
#include <vector>

namespace reaktor::struct_v4 {

struct DeltaPatchEntry {
    uint32_t offset_8b = 0;
    std::vector<uint8_t> bytes;
};

struct RsDelta {
    std::array<uint8_t, 16> base_digest{};
    std::array<uint8_t, 16> new_digest{};
    std::vector<DeltaPatchEntry> patches;

    std::vector<uint8_t> encode() const;
    static Error decode(const uint8_t* data, size_t len, RsDelta& out);
    static std::optional<RsDelta> diff(const uint8_t* old_img, size_t old_len,
                                       const uint8_t* new_img, size_t new_len);
};

Error apply_delta_in_place(uint8_t* image, size_t len, const RsDelta& delta);

} // namespace reaktor::struct_v4
