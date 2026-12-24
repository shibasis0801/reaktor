#pragma once

#include "reaktor_struct/schema.hpp"

#include <cstddef>
#include <cstdint>
#include <vector>

namespace reaktor::struct_v4 {

Error compact_block(const uint8_t* src, size_t len, std::vector<uint8_t>& out_compact);

} // namespace reaktor::struct_v4
