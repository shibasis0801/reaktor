#include "reaktor_struct/schema.hpp"
#include "reaktor_struct/crypto.hpp"
#include "reaktor_struct/memory.hpp"

#include <unordered_map>

namespace reaktor::struct_v4 {

namespace {

inline void append_u8(std::vector<uint8_t>& v, uint8_t x) { v.push_back(x); }
inline void append_u16(std::vector<uint8_t>& v, uint16_t x) {
    v.push_back(uint8_t(x & 0xFFu));
    v.push_back(uint8_t((x >> 8) & 0xFFu));
}
inline void append_u32(std::vector<uint8_t>& v, uint32_t x) {
    for (int i = 0; i < 4; ++i) v.push_back(uint8_t((x >> (i * 8)) & 0xFFu));
}

} // namespace

std::vector<uint8_t> encode_canonical_description(const std::vector<ShapeDef>& shapes, uint16_t root_shape_id) {
    std::unordered_map<uint16_t, uint16_t> id_to_num;
    std::vector<uint16_t> order;
    auto assign = [&](uint16_t sid) -> uint16_t {
        auto it = id_to_num.find(sid);
        if (it != id_to_num.end()) return it->second;
        uint16_t num = static_cast<uint16_t>(order.size() + 1);
        id_to_num[sid] = num;
        order.push_back(sid);
        return num;
    };

    assign(root_shape_id);
    for (size_t i = 0; i < order.size(); ++i) {
        const ShapeDef& s = shapes[order[i] - 1];
        for (const auto& f : s.fields) {
            bool uses_shape = (f.kind == Kind::STRUCT || f.kind == Kind::REF || f.kind == Kind::UNION ||
                              ((f.kind == Kind::ARRAY || f.kind == Kind::MAP) &&
                               (f.elem_kind == Kind::STRUCT || f.elem_kind == Kind::REF || f.elem_kind == Kind::UNION)));
            if (uses_shape && f.aux >= 1 && f.aux <= shapes.size()) {
                assign(f.aux);
            }
        }
    }

    std::vector<uint8_t> out;
    out.reserve(128);
    for (char c : spec::SHAPE_DESC_MAGIC) out.push_back(static_cast<uint8_t>(c));
    append_u16(out, static_cast<uint16_t>(order.size()));
    for (uint16_t sid : order) {
        const ShapeDef& s = shapes[sid - 1];
        append_u16(out, static_cast<uint16_t>(s.name.size()));
        out.insert(out.end(), s.name.begin(), s.name.end());
        append_u32(out, s.row_size);
        append_u8(out, align_to_pow2(s.alignment));
        append_u8(out, s.flags);
        append_u16(out, s.optional_count);
        append_u32(out, s.presence_offset);
        append_u16(out, static_cast<uint16_t>(s.fields.size()));
        for (const auto& f : s.fields) {
            append_u16(out, static_cast<uint16_t>(f.name.size()));
            out.insert(out.end(), f.name.begin(), f.name.end());
            append_u8(out, static_cast<uint8_t>(f.kind));
            append_u8(out, static_cast<uint8_t>(f.elem_kind));
            append_u32(out, f.offset);
            uint16_t mapped_aux = f.aux;
            bool uses_shape = (f.kind == Kind::STRUCT || f.kind == Kind::REF || f.kind == Kind::UNION ||
                              ((f.kind == Kind::ARRAY || f.kind == Kind::MAP) &&
                               (f.elem_kind == Kind::STRUCT || f.elem_kind == Kind::REF || f.elem_kind == Kind::UNION)));
            if (uses_shape && id_to_num.count(f.aux)) {
                mapped_aux = id_to_num[f.aux];
            }
            append_u16(out, mapped_aux);
            append_u16(out, f.presence);
        }
    }
    return out;
}

uint64_t compute_shape_fingerprint(const std::vector<ShapeDef>& shapes, uint16_t root_shape_id) {
    auto desc = encode_canonical_description(shapes, root_shape_id);
    return sha256_u64_le(desc.data(), desc.size());
}

} // namespace reaktor::struct_v4
