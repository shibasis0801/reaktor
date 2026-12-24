#include "reaktor_struct/schema.hpp"
#include "reaktor_struct/crypto.hpp"
#include "reaktor_struct/memory.hpp"

#include <algorithm>
#include <stdexcept>
#include <unordered_set>

namespace reaktor::struct_v4 {

bool slot_size_align(Kind kind, Kind elem_kind, uint16_t aux,
                     const std::vector<ShapeDef>& shapes,
                     uint32_t& out_size, uint32_t& out_align) noexcept {
    switch (kind) {
        case Kind::BOOL: case Kind::I8: case Kind::U8:
            out_size = 1; out_align = 1; return true;
        case Kind::I16: case Kind::U16:
            out_size = 2; out_align = 2; return true;
        case Kind::I32: case Kind::U32: case Kind::F32:
        case Kind::REF: case Kind::ARRAY: case Kind::MAP:
            out_size = 4; out_align = 4; return true;
        case Kind::I64: case Kind::U64: case Kind::F64:
            out_size = 8; out_align = 8; return true;
        case Kind::STR: case Kind::BYTES: case Kind::ANY:
            out_size = 16; out_align = 8; return true;
        case Kind::UNION: {
            if (aux == 0 || aux > shapes.size()) return false;
            if ((shapes[aux - 1].flags & spec::SFLAG_UNION) == 0u) return false;
            out_size = 8; out_align = 4; return true;
        }
        case Kind::STRUCT: {
            if (aux == 0 || aux > shapes.size()) return false;
            out_size = shapes[aux - 1].row_size;
            out_align = shapes[aux - 1].alignment;
            return out_size > 0 && out_align > 0;
        }
        case Kind::FIXED_ARRAY: {
            if (!spec::kind_is_scalar(elem_kind) || aux == 0) return false;
            uint32_t es = spec::kind_fixed_size(elem_kind);
            uint32_t ea = spec::kind_fixed_align(elem_kind);
            uint64_t total = uint64_t(es) * uint64_t(aux);
            if (total > 0xFFFFFFFFULL) return false;
            out_size = static_cast<uint32_t>(total);
            out_align = ea;
            return true;
        }
        default:
            return false;
    }
}

bool valid_array_or_map_elem(Kind ek) noexcept {
    uint8_t c = static_cast<uint8_t>(ek);
    return (c >= 1 && c <= 15) || c == 19 || c == 20;
}

bool map_entry_layout(Kind val_kind, uint16_t val_shape_id,
                      const std::vector<ShapeDef>& shapes,
                      uint32_t& out_val_off, uint32_t& out_entry_size, uint32_t& out_entry_align) noexcept {
    uint32_t vs = 0, va = 0;
    if (!slot_size_align(val_kind, Kind::NONE, val_shape_id, shapes, vs, va)) return false;
    out_val_off = static_cast<uint32_t>(align_up(16, va));
    out_entry_align = std::max<uint32_t>(8u, va);
    const auto aligned = align_up(uint64_t(out_val_off) + vs, out_entry_align);
    if (aligned > UINT32_MAX || aligned == 0) return false;
    out_entry_size = static_cast<uint32_t>(aligned);
    return true;
}

std::optional<WireProfile> WireOffer::negotiate(WireOffer peer) const noexcept {
    if (major != spec::MAJOR_VERSION || peer.major != major) return std::nullopt;
    const auto version = std::min({minor, peer.minor, spec::MINOR_VERSION});
    if (version + 1 < spec::MINOR_VERSION) return std::nullopt;
    const auto selected = supported & peer.supported & available_features(version);
    if (((required | peer.required) & ~selected) != 0) return std::nullopt;
    return WireProfile{version, selected};
}

std::string field_key(uint32_t tag) {
    if (tag == 0 || tag > INT32_MAX) throw std::invalid_argument("Field tag out of range");
    std::string key("#00000000");
    for (size_t i = 8; i > 0; --i, tag >>= 4) key[i] = "0123456789abcdef"[tag & 15u];
    return key;
}

ShapeDef tagged_shape(std::string name, std::vector<std::pair<uint32_t, FieldDef>> fields,
                      const std::vector<ShapeDef>& shapes) {
    ShapeDef shape;
    shape.name = std::move(name);
    std::sort(fields.begin(), fields.end(), [](const auto& a, const auto& b) { return a.first < b.first; });
    uint32_t bit = 0;
    for (auto& [tag, field] : fields) {
        field.name = field_key(tag);
        if (field.presence & 0x7fff) {
            if (++bit > spec::MAX_OPTIONAL_FIELDS) throw std::invalid_argument("Too many optional fields");
            field.presence = static_cast<uint16_t>((field.presence & 0x8000) | bit);
        }
        shape.fields.push_back(std::move(field));
    }
    shape.finalize_layout(shapes);
    return shape;
}

void ShapeDef::validate_declaration() const {
    const auto valid_name = [](const std::string& text) {
        return text.size() <= UINT16_MAX &&
               validate_utf8(reinterpret_cast<const uint8_t*>(text.data()), text.size());
    };
    const auto& shape = *this;
    if (shape.fields.size() > spec::MAX_FIELDS_PER_SHAPE || !valid_name(shape.name) ||
        !shape.alignment || shape.alignment > spec::MAX_ALIGN || (shape.alignment & (shape.alignment - 1))) {
        throw std::invalid_argument("Invalid shape size or alignment");
    }
    std::unordered_set<std::string_view> names;
    std::unordered_set<uint16_t> optional;
    for (const auto& field : shape.fields) {
        const auto bit = uint16_t(field.presence & 0x7fff);
        if (field.name.empty() || !valid_name(field.name) || !names.insert(field.name).second ||
            (bit && !optional.insert(bit).second)) throw std::invalid_argument("Invalid field or presence bit");
    }
    for (auto bit : optional) if (bit > optional.size()) throw std::invalid_argument("Sparse presence bits");
}

void ShapeDef::finalize_layout(const std::vector<ShapeDef>& all_shapes) {
    validate_declaration();
    if ((flags & spec::SFLAG_UNION) != 0u) {
        for (auto& f : fields) f.offset = 0;
        std::sort(fields.begin(), fields.end(), [](const FieldDef& a, const FieldDef& b) {
            return a.name < b.name;
        });
        optional_count = 0;
        presence_offset = 0;
        alignment = 4;
        row_size = 8;
        flags &= static_cast<uint8_t>(~spec::SFLAG_NO_HEAP_REFS);
        return;
    }
    struct Indexed { size_t idx; uint32_t size; uint32_t align; };
    std::vector<Indexed> order;
    order.reserve(fields.size());
    uint32_t max_align = std::max<uint32_t>(1u, alignment);
    bool has_heap_refs = false;
    uint16_t opt_count = 0;

    for (size_t i = 0; i < fields.size(); ++i) {
        uint32_t fs = 0, fa = 0;
        if (!slot_size_align(fields[i].kind, fields[i].elem_kind, fields[i].aux, all_shapes, fs, fa)) {
            throw std::invalid_argument("Invalid field layout");
        }
        if (fa > max_align) max_align = fa;
        if (fields[i].kind == Kind::STR || fields[i].kind == Kind::BYTES ||
            fields[i].kind == Kind::REF || fields[i].kind == Kind::ARRAY ||
            fields[i].kind == Kind::MAP || fields[i].kind == Kind::ANY ||
            fields[i].kind == Kind::UNION) {
            has_heap_refs = true;
        } else if (fields[i].kind == Kind::STRUCT && fields[i].aux >= 1 && fields[i].aux <= all_shapes.size()) {
            if ((all_shapes[fields[i].aux - 1].flags & spec::SFLAG_NO_HEAP_REFS) == 0) {
                has_heap_refs = true;
            }
        }
        uint16_t opt_bit = fields[i].presence & 0x7FFFu;
        if (opt_bit > 0) ++opt_count;
        order.push_back({i, fs, fa});
    }

    std::stable_sort(order.begin(), order.end(), [](const Indexed& a, const Indexed& b) {
        return a.align > b.align;
    });

    uint64_t cur = 0;
    for (const auto& item : order) {
        cur = align_up(cur, item.align);
        if (cur + item.size > INT32_MAX) throw std::overflow_error("Field offset overflow");
        fields[item.idx].offset = cur;
        cur += item.size;
    }

    optional_count = opt_count;
    if (opt_count > 0) {
        presence_offset = cur;
        cur += (opt_count + 7u) / 8u;
    } else {
        presence_offset = 0;
    }

    if (align_up(cur, max_align) > INT32_MAX) throw std::overflow_error("Row size overflow");
    alignment = static_cast<uint8_t>(max_align);
    row_size = static_cast<uint32_t>(align_up(std::max<uint32_t>(1u, cur), max_align));
    if (!has_heap_refs) {
        flags |= spec::SFLAG_NO_HEAP_REFS;
    } else {
        flags &= static_cast<uint8_t>(~spec::SFLAG_NO_HEAP_REFS);
    }

    std::sort(fields.begin(), fields.end(), [](const FieldDef& a, const FieldDef& b) {
        return a.name < b.name;
    });
}

} // namespace reaktor::struct_v4
