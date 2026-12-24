#pragma once

#include "reaktor_struct/schema.hpp"

#include <cstddef>
#include <cstdint>

namespace reaktor::struct_v4 {

Error verify_block(
    const uint8_t* image,
    size_t len,
    const Limits& limits = {},
    bool require_digest = false,
    bool verify_fingerprints = false
);

Error verify_external_block(
    const uint8_t* image,
    size_t len,
    const Limits& limits = {}
);

} // namespace reaktor::struct_v4
