#include "reaktor_struct/evolution.hpp"

#include <string_view>
#include <unordered_map>
#include <unordered_set>

namespace reaktor::struct_v4 {

namespace {

inline Error make_err(Status code, uint64_t off, std::string msg, std::string field = {}) {
    return Error{code, off, std::move(field), std::move(msg)};
}

bool resolve_convert(Kind prod, Kind cons, ConvertOp& out) noexcept {
    if (prod == cons) { out = ConvertOp::DIRECT; return true; }
    if (prod == Kind::I8  && cons == Kind::I16) { out = ConvertOp::WIDEN_I8_TO_I16; return true; }
    if (prod == Kind::I8  && cons == Kind::I32) { out = ConvertOp::WIDEN_I8_TO_I32; return true; }
    if (prod == Kind::I8  && cons == Kind::I64) { out = ConvertOp::WIDEN_I8_TO_I64; return true; }
    if (prod == Kind::I16 && cons == Kind::I32) { out = ConvertOp::WIDEN_I16_TO_I32; return true; }
    if (prod == Kind::I16 && cons == Kind::I64) { out = ConvertOp::WIDEN_I16_TO_I64; return true; }
    if (prod == Kind::I32 && cons == Kind::I64) { out = ConvertOp::WIDEN_I32_TO_I64; return true; }
    if (prod == Kind::U8  && cons == Kind::U16) { out = ConvertOp::WIDEN_U8_TO_U16; return true; }
    if (prod == Kind::U8  && cons == Kind::U32) { out = ConvertOp::WIDEN_U8_TO_U32; return true; }
    if (prod == Kind::U8  && cons == Kind::U64) { out = ConvertOp::WIDEN_U8_TO_U64; return true; }
    if (prod == Kind::U16 && cons == Kind::U32) { out = ConvertOp::WIDEN_U16_TO_U32; return true; }
    if (prod == Kind::U16 && cons == Kind::U64) { out = ConvertOp::WIDEN_U16_TO_U64; return true; }
    if (prod == Kind::U32 && cons == Kind::U64) { out = ConvertOp::WIDEN_U32_TO_U64; return true; }
    if (prod == Kind::F32 && cons == Kind::F64) { out = ConvertOp::WIDEN_F32_TO_F64; return true; }
    return false;
}

} // namespace

static Error bind_shape_rec(const std::vector<ShapeDef>& producer_shapes, uint16_t producer_shape_id,
                            const std::vector<ShapeDef>& consumer_shapes, uint16_t consumer_shape_id,
                            BindPlan& out_plan, std::unordered_set<uint32_t>& visited) {
    if (producer_shape_id == 0 || producer_shape_id > producer_shapes.size() ||
        consumer_shape_id == 0 || consumer_shape_id > consumer_shapes.size()) {
        return make_err(Status::ERR_SCHEMA_MISMATCH, 0, "Invalid shape id in bind_shape");
    }
    uint32_t pair_key = (uint32_t(producer_shape_id) << 16) | uint32_t(consumer_shape_id);
    if (!visited.insert(pair_key).second) {
        out_plan = BindPlan{};
        out_plan.producer_row_size = producer_shapes[producer_shape_id - 1].row_size;
        out_plan.producer_presence_offset = producer_shapes[producer_shape_id - 1].presence_offset;
        return {};
    }

    const ShapeDef& P = producer_shapes[producer_shape_id - 1];
    const ShapeDef& C = consumer_shapes[consumer_shape_id - 1];

    if ((P.flags ^ C.flags) & spec::SFLAG_UNION) {
        return make_err(Status::ERR_SCHEMA_MISMATCH, 0, "Shape kind changed");
    }
    auto p_desc = encode_canonical_description(producer_shapes, producer_shape_id);
    auto c_desc = encode_canonical_description(consumer_shapes, consumer_shape_id);

    out_plan = BindPlan{};
    out_plan.producer_row_size = P.row_size;
    out_plan.producer_presence_offset = P.presence_offset;

    if (p_desc == c_desc) {
        out_plan.identical = true;
        out_plan.slots.reserve(C.fields.size());
        for (const auto& cf : C.fields) {
            out_plan.slots.push_back({cf.name, cf.offset, cf.presence, cf.kind, ConvertOp::DIRECT});
        }
        return {};
    }

    if ((C.flags & spec::SFLAG_UNION) != 0u) {
        if ((P.flags & spec::SFLAG_UNION) == 0u) {
            return make_err(Status::ERR_SCHEMA_MISMATCH, 0, "Expected UNION shape '" + C.name + "'");
        }
        std::unordered_map<std::string_view, const FieldDef*> c_arms;
        for (const auto& cf : C.fields) c_arms[cf.name] = &cf;
        for (const auto& pf : P.fields) {
            auto it = c_arms.find(pf.name);
            if (it == c_arms.end()) {
                return make_err(Status::ERR_SCHEMA_MISMATCH, 0, "Unknown union variant '" + pf.name + "'", pf.name);
            }
            BindPlan sub;
            Error sub_err = bind_shape_rec(producer_shapes, pf.aux, consumer_shapes, it->second->aux, sub, visited);
            if (!sub_err.ok()) return sub_err;
        }
        return {};
    }

    std::unordered_map<std::string_view, const FieldDef*> p_map;
    p_map.reserve(P.fields.size());
    for (const auto& pf : P.fields) p_map[pf.name] = &pf;

    out_plan.slots.reserve(C.fields.size());
    for (const auto& cf : C.fields) {
        bool c_optional = (cf.presence & 0x7FFFu) != 0;
        auto it = p_map.find(cf.name);
        if (it == p_map.end()) {
            if (c_optional) {
                out_plan.slots.push_back({cf.name, 0, 0, Kind::NONE, ConvertOp::ABSENT});
                continue;
            }
            return make_err(Status::ERR_SCHEMA_MISMATCH, 0,
                            "Missing required field '" + cf.name + "'", cf.name);
        }
        const FieldDef& pf = *it->second;
        bool p_optional = (pf.presence & 0x7FFFu) != 0;
        if (p_optional && !c_optional) {
            return make_err(Status::ERR_SCHEMA_MISMATCH, 0,
                            "Field '" + cf.name + "' is optional in block but required by reader", cf.name);
        }
        ConvertOp op = ConvertOp::DIRECT;
        if (!resolve_convert(pf.kind, cf.kind, op)) {
            return make_err(Status::ERR_SCHEMA_MISMATCH, 0,
                            "Incompatible kind for field '" + cf.name + "'", cf.name);
        }
        if ((cf.kind == Kind::ARRAY || cf.kind == Kind::MAP) && pf.elem_kind != cf.elem_kind) {
            return make_err(Status::ERR_SCHEMA_MISMATCH, 0,
                            "Incompatible element kind for field '" + cf.name + "'", cf.name);
        }
        if (cf.kind == Kind::FIXED_ARRAY && (pf.elem_kind != cf.elem_kind || pf.aux != cf.aux)) {
            return make_err(Status::ERR_SCHEMA_MISMATCH, 0, "Fixed array type or length changed", cf.name);
        }
        bool nested_shape = (cf.kind == Kind::STRUCT || cf.kind == Kind::REF || cf.kind == Kind::UNION ||
                            ((cf.kind == Kind::ARRAY || cf.kind == Kind::MAP) &&
                             (cf.elem_kind == Kind::STRUCT || cf.elem_kind == Kind::REF || cf.elem_kind == Kind::UNION)));
        if (nested_shape) {
            BindPlan sub;
            Error sub_err = bind_shape_rec(producer_shapes, pf.aux, consumer_shapes, cf.aux, sub, visited);
            if (!sub_err.ok()) return sub_err;
        }
        out_plan.slots.push_back({cf.name, pf.offset, pf.presence, pf.kind, op});
    }
    return {};
}

Error bind_shape(const std::vector<ShapeDef>& producer_shapes, uint16_t producer_shape_id,
                 const std::vector<ShapeDef>& consumer_shapes, uint16_t consumer_shape_id,
                 BindPlan& out_plan) {
    std::unordered_set<uint32_t> visited;
    return bind_shape_rec(producer_shapes, producer_shape_id, consumer_shapes, consumer_shape_id, out_plan, visited);
}

} // namespace reaktor::struct_v4
