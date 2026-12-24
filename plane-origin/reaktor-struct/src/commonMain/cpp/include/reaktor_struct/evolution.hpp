#pragma once

#include "reaktor_struct/schema.hpp"

#include <cstdint>
#include <string>
#include <vector>

namespace reaktor::struct_v4 {

enum class ConvertOp : uint8_t {
    DIRECT = 0,
    ABSENT = 1,
    WIDEN_I8_TO_I16, WIDEN_I8_TO_I32, WIDEN_I8_TO_I64,
    WIDEN_I16_TO_I32, WIDEN_I16_TO_I64,
    WIDEN_I32_TO_I64,
    WIDEN_U8_TO_U16, WIDEN_U8_TO_U32, WIDEN_U8_TO_U64,
    WIDEN_U16_TO_U32, WIDEN_U16_TO_U64,
    WIDEN_U32_TO_U64,
    WIDEN_F32_TO_F64,
};

struct BindFieldSlot {
    std::string name;
    uint32_t producer_offset = 0;
    uint16_t producer_presence = 0;
    Kind producer_kind = Kind::NONE;
    ConvertOp op = ConvertOp::DIRECT;
};

struct BindPlan {
    bool identical = false;
    uint32_t producer_row_size = 0;
    uint32_t producer_presence_offset = 0;
    std::vector<BindFieldSlot> slots;
};

Error bind_shape(const std::vector<ShapeDef>& producer_shapes, uint16_t producer_shape_id,
                 const std::vector<ShapeDef>& consumer_shapes, uint16_t consumer_shape_id,
                 BindPlan& out_plan);

} // namespace reaktor::struct_v4
