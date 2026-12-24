#include "reaktor_struct/builder.hpp"
#include "reaktor_struct/crypto.hpp"
#include "reaktor_struct/memory.hpp"

#include <algorithm>
#include <cstring>
#include <stdexcept>

namespace reaktor::struct_v4 {

BlockBuilder::BlockBuilder(uint32_t features, size_t initial_cap)
    : features_(features), buf_(std::max<size_t>(initial_cap, spec::HDR_SIZE_BYTES), 0) {
    if (features & ~spec::FEAT_KNOWN_MASK) throw std::invalid_argument("Unsupported struct features");
    std::memcpy(buf_.data() + spec::HDR_OFF_MAGIC, spec::MAGIC_ASCII, 8);
    store_u16(buf_.data() + spec::HDR_OFF_MAJOR, spec::MAJOR_VERSION);
    store_u16(buf_.data() + spec::HDR_OFF_MINOR, spec::MINOR_VERSION);
    store_u32(buf_.data() + spec::HDR_OFF_FEATURES, features_);
}

BlockBuilder::BlockBuilder(WireProfile profile, size_t initial_cap) : BlockBuilder(profile.features, initial_cap) {
    if (profile.minor > spec::MINOR_VERSION || profile.minor + 1 < spec::MINOR_VERSION ||
        (profile.features & ~available_features(profile.minor))) throw std::invalid_argument("Invalid wire profile");
    store_u16(buf_.data() + spec::HDR_OFF_MINOR, profile.minor);
}

void BlockBuilder::ensure_capacity(size_t needed) {
    if (needed <= buf_.size()) return;
    size_t cap = buf_.size();
    while (cap < needed) cap *= 2;
    buf_.resize(cap, 0);
}

uint16_t BlockBuilder::add_shape(ShapeDef shape) {
    if (shapes_written_ || shapes_.size() >= spec::MAX_SHAPES) throw std::invalid_argument("Shape table full or sealed");
    shapes_.push_back(std::move(shape));
    return static_cast<uint16_t>(shapes_.size());
}

uint16_t BlockBuilder::reserve_shape(std::string name, uint8_t flags) {
    ShapeDef s;
    s.name = std::move(name);
    s.flags = flags;
    return add_shape(std::move(s));
}

void BlockBuilder::finalize_reserved_shape(uint16_t shape_id, std::vector<FieldDef> fields) {
    if (shapes_written_ || !shape_id || shape_id > shapes_.size()) throw std::invalid_argument("Invalid shape id");
    ShapeDef& s = shapes_[shape_id - 1];
    s.fields = std::move(fields);
    s.finalize_layout(shapes_);
}

void BlockBuilder::write_shape_table() {
    if (shapes_written_) return;
    for (const auto& shape : shapes_) shape.validate_declaration();
    shapes_written_ = true;
    uint32_t sc = static_cast<uint32_t>(shapes_.size());
    store_u32(buf_.data() + spec::HDR_OFF_SHAPE_COUNT, sc);
    if (sc == 0) {
        store_u32(buf_.data() + spec::HDR_OFF_SHAPE_TABLE_REF, 0);
        return;
    }

    for (uint32_t sid = 1; sid <= sc; ++sid) {
        shapes_[sid - 1].fingerprint = compute_shape_fingerprint(shapes_, static_cast<uint16_t>(sid));
    }

    uint64_t table_off = alloc_heap(uint64_t(sc) * spec::SHAPE_SIZE_BYTES, 8);
    store_u32(buf_.data() + spec::HDR_OFF_SHAPE_TABLE_REF, static_cast<uint32_t>(table_off >> 3));

    for (uint32_t i = 0; i < sc; ++i) {
        const ShapeDef& s = shapes_[i];
        uint32_t name_ref = 0;
        if (!s.name.empty()) {
            uint64_t noff = alloc_heap(s.name.size(), 8);
            std::memcpy(buf_.data() + noff, s.name.data(), s.name.size());
            name_ref = static_cast<uint32_t>(noff >> 3);
        }
        uint32_t fields_ref = 0;
        if (!s.fields.empty()) {
            uint64_t foff = alloc_heap(uint64_t(s.fields.size()) * spec::FIELD_SIZE_BYTES, 8);
            fields_ref = static_cast<uint32_t>(foff >> 3);
            for (size_t j = 0; j < s.fields.size(); ++j) {
                const FieldDef& f = s.fields[j];
                uint64_t fnoff = alloc_heap(f.name.size(), 8);
                std::memcpy(buf_.data() + fnoff, f.name.data(), f.name.size());
                uint64_t fe = foff + j * spec::FIELD_SIZE_BYTES;
                store_u32(buf_.data() + fe + spec::FIELD_OFF_NAME_REF, static_cast<uint32_t>(fnoff >> 3));
                store_u16(buf_.data() + fe + spec::FIELD_OFF_NAME_LENGTH, static_cast<uint16_t>(f.name.size()));
                buf_[fe + spec::FIELD_OFF_KIND]         = static_cast<uint8_t>(f.kind);
                buf_[fe + spec::FIELD_OFF_ELEMENT_KIND] = static_cast<uint8_t>(f.elem_kind);
                store_u32(buf_.data() + fe + spec::FIELD_OFF_OFFSET, f.offset);
                store_u16(buf_.data() + fe + spec::FIELD_OFF_AUX, f.aux);
                store_u16(buf_.data() + fe + spec::FIELD_OFF_PRESENCE, f.presence);
            }
        }
        uint64_t sh = table_off + uint64_t(i) * spec::SHAPE_SIZE_BYTES;
        store_u64(buf_.data() + sh + spec::SHAPE_OFF_FINGERPRINT, s.fingerprint);
        store_u32(buf_.data() + sh + spec::SHAPE_OFF_ROW_SIZE, s.row_size);
        store_u16(buf_.data() + sh + spec::SHAPE_OFF_FIELD_COUNT, static_cast<uint16_t>(s.fields.size()));
        store_u16(buf_.data() + sh + spec::SHAPE_OFF_OPTIONAL_COUNT, s.optional_count);
        store_u32(buf_.data() + sh + spec::SHAPE_OFF_PRESENCE_OFFSET, s.presence_offset);
        store_u32(buf_.data() + sh + spec::SHAPE_OFF_FIELDS_REF, fields_ref);
        store_u32(buf_.data() + sh + spec::SHAPE_OFF_NAME_REF, name_ref);
        store_u16(buf_.data() + sh + spec::SHAPE_OFF_NAME_LENGTH, static_cast<uint16_t>(s.name.size()));
        buf_[sh + spec::SHAPE_OFF_ALIGNMENT_POW2] = align_to_pow2(s.alignment);
        buf_[sh + spec::SHAPE_OFF_FLAGS]          = s.flags;
    }
}

uint64_t BlockBuilder::alloc_heap(uint64_t size, uint64_t align) {
    uint64_t a = std::max<uint64_t>(8ULL, align);
    uint64_t off = align_up(cursor_, a);
    uint64_t end = align_up(off + size, 8ULL);
    ensure_capacity(static_cast<size_t>(end));
    std::memset(buf_.data() + cursor_, 0, static_cast<size_t>(end - cursor_));
    cursor_ = static_cast<size_t>(end);
    return off;
}

uint64_t BlockBuilder::alloc_heap_for_copy(uint64_t size, uint64_t align) {
    uint64_t a = std::max<uint64_t>(8ULL, align);
    uint64_t off = align_up(cursor_, a);
    uint64_t end = align_up(off + size, 8ULL);
    ensure_capacity(static_cast<size_t>(end));
    // Zero only the alignment gap before off and the 0..7 trailing padding bytes after off+size.
    if (off > cursor_) {
        std::memset(buf_.data() + cursor_, 0, static_cast<size_t>(off - cursor_));
    }
    uint64_t tail_start = off + size;
    if (end > tail_start) {
        std::memset(buf_.data() + tail_start, 0, static_cast<size_t>(end - tail_start));
    }
    cursor_ = static_cast<size_t>(end);
    return off;
}

void BlockBuilder::write_str16(uint64_t slot_offset, std::string_view s) {
    uint32_t n = static_cast<uint32_t>(s.size());
    ensure_capacity(static_cast<size_t>(slot_offset + 16));
    uint8_t* slot = buf_.data() + slot_offset;
    if (n <= spec::STR_INLINE_MAX) {
        store_u32(slot, n);
        if (n > 0) std::memcpy(slot + 4, s.data(), n);
        if (n < spec::STR_INLINE_MAX) std::memset(slot + 4 + n, 0, spec::STR_INLINE_MAX - n);
    } else {
        uint32_t ref = 0;
        if ((features_ & spec::FEAT_STRING_INTERN_POOL) != 0u) {
            auto it = intern_pool_.find(s);
            if (it != intern_pool_.end()) {
                ref = it->second;
            } else {
                uint64_t at = alloc_heap_for_copy(n, 8);
                std::memcpy(buf_.data() + at, s.data(), n);
                ref = static_cast<uint32_t>(at >> 3);
                intern_pool_.emplace(std::string(s), ref);
            }
        } else {
            uint64_t at = alloc_heap_for_copy(n, 8);
            std::memcpy(buf_.data() + at, s.data(), n);
            ref = static_cast<uint32_t>(at >> 3);
        }
        // Re-fetch slot pointer in case alloc_heap_for_copy reallocated buf_.
        slot = buf_.data() + slot_offset;
        store_u32(slot, n);
        std::memcpy(slot + 4, s.data(), spec::STR_PREFIX_BYTES);
        store_u32(slot + 12, ref);
    }
}

void BlockBuilder::write_bytes16(uint64_t slot_offset, std::span<const uint8_t> b) {
    uint32_t n = static_cast<uint32_t>(b.size());
    ensure_capacity(static_cast<size_t>(slot_offset + 16));
    uint8_t* slot = buf_.data() + slot_offset;
    if (n <= spec::STR_INLINE_MAX) {
        store_u32(slot, n);
        if (n > 0) std::memcpy(slot + 4, b.data(), n);
        if (n < spec::STR_INLINE_MAX) std::memset(slot + 4 + n, 0, spec::STR_INLINE_MAX - n);
    } else {
        uint64_t at = alloc_heap_for_copy(n, 8);
        std::memcpy(buf_.data() + at, b.data(), n);
        slot = buf_.data() + slot_offset;
        store_u32(slot, n);
        std::memcpy(slot + 4, b.data(), spec::STR_PREFIX_BYTES);
        store_u32(slot + 12, static_cast<uint32_t>(at >> 3));
    }
}

std::pair<uint64_t, uint32_t> BlockBuilder::alloc_array(uint32_t length, uint32_t elem_size,
                                                        uint32_t elem_align, uint32_t capacity) {
    uint32_t cap = std::max(length, capacity);
    uint64_t ea = std::max<uint64_t>(8ULL, elem_align);
    uint64_t elem0 = align_up(cursor_ + spec::ARR_SIZE_BYTES, ea);
    uint64_t hdr = elem0 - spec::ARR_SIZE_BYTES;
    uint64_t end = align_up(elem0 + uint64_t(cap) * elem_size, 8ULL);
    ensure_capacity(static_cast<size_t>(end));
    std::memset(buf_.data() + cursor_, 0, static_cast<size_t>(end - cursor_));
    store_u32(buf_.data() + hdr + spec::ARR_OFF_LENGTH, length);
    store_u32(buf_.data() + hdr + spec::ARR_OFF_CAPACITY, cap);
    cursor_ = static_cast<size_t>(end);
    return {elem0, static_cast<uint32_t>(elem0 >> 3)};
}

void BlockBuilder::set_root_array(Kind elem_kind, uint16_t shape_id, uint32_t array_ref) {
    uint8_t* r = buf_.data() + spec::HDR_OFF_ROOT_ANY;
    std::memset(r, 0, 16);
    r[0] = static_cast<uint8_t>(Kind::ARRAY);
    r[1] = static_cast<uint8_t>(elem_kind);
    store_u16(r + 2, shape_id);
    store_u32(r + 8, array_ref);
}

void BlockBuilder::set_root_ref(uint16_t shape_id, uint32_t row_ref) {
    uint8_t* r = buf_.data() + spec::HDR_OFF_ROOT_ANY;
    std::memset(r, 0, 16);
    r[0] = static_cast<uint8_t>(Kind::REF);
    store_u16(r + 2, shape_id);
    store_u32(r + 8, row_ref);
}

void BlockBuilder::set_root_union(uint16_t union_shape_id, uint32_t tag, uint32_t row_ref) {
    uint8_t* r = buf_.data() + spec::HDR_OFF_ROOT_ANY;
    std::memset(r, 0, 16);
    r[0] = static_cast<uint8_t>(Kind::UNION);
    store_u16(r + 2, union_shape_id);
    store_u32(r + 8, tag);
    store_u32(r + 12, row_ref);
}

void BlockBuilder::write_union_slot(uint64_t slot_offset, uint32_t tag, uint32_t row_ref) {
    ensure_capacity(static_cast<size_t>(slot_offset + 8));
    store_u32(buf_.data() + slot_offset, tag);
    store_u32(buf_.data() + slot_offset + 4, row_ref);
}

namespace {

void copy_any_impl(BlockBuilder& dst, const uint8_t* src, uint64_t src_any_off,
                   const std::vector<ShapeDef>& src_shapes, const std::vector<uint16_t>& sid_map,
                   uint64_t dst_any_off);
void copy_row_impl(BlockBuilder& dst, const uint8_t* src, uint64_t src_row_off,
                   uint16_t src_sid, const std::vector<ShapeDef>& src_shapes,
                   const std::vector<uint16_t>& sid_map, uint64_t dst_row_off);
void copy_slot_impl(BlockBuilder& dst, const uint8_t* src, uint64_t src_off,
                    Kind kind, Kind elem_kind, uint16_t src_aux,
                    const std::vector<ShapeDef>& src_shapes, const std::vector<uint16_t>& sid_map,
                    uint64_t dst_off);

uint32_t copy_array_impl(BlockBuilder& dst, const uint8_t* src, uint64_t src_elem0,
                         Kind elem_kind, uint16_t src_sid,
                         const std::vector<ShapeDef>& src_shapes, const std::vector<uint16_t>& sid_map) {
    uint32_t len = load_u32(src + src_elem0 - spec::ARR_SIZE_BYTES);
    uint32_t es = 0, ea = 0;
    slot_size_align(elem_kind, Kind::NONE, src_sid, src_shapes, es, ea);
    auto [dst_elem0, dst_ref] = dst.alloc_array(len, es, ea, len);
    for (uint32_t i = 0; i < len; ++i) {
        copy_slot_impl(dst, src, src_elem0 + uint64_t(i) * es, elem_kind, Kind::NONE, src_sid,
                       src_shapes, sid_map, dst_elem0 + uint64_t(i) * es);
    }
    return dst_ref;
}

uint32_t copy_map_impl(BlockBuilder& dst, const uint8_t* src, uint64_t src_elem0,
                       Kind val_kind, uint16_t src_sid,
                       const std::vector<ShapeDef>& src_shapes, const std::vector<uint16_t>& sid_map) {
    uint32_t len = load_u32(src + src_elem0 - spec::ARR_SIZE_BYTES);
    uint32_t vo = 0, es = 0, ea = 0;
    map_entry_layout(val_kind, src_sid, src_shapes, vo, es, ea);
    auto [dst_elem0, dst_ref] = dst.alloc_array(len, es, ea, len);
    for (uint32_t i = 0; i < len; ++i) {
        uint64_t soff = src_elem0 + uint64_t(i) * es;
        uint64_t doff = dst_elem0 + uint64_t(i) * es;
        dst.write_str16(doff, read_str16(src, soff));
        copy_slot_impl(dst, src, soff + vo, val_kind, Kind::NONE, src_sid, src_shapes, sid_map, doff + vo);
    }
    return dst_ref;
}

void copy_slot_impl(BlockBuilder& dst, const uint8_t* src, uint64_t src_off,
                    Kind kind, Kind elem_kind, uint16_t src_aux,
                    const std::vector<ShapeDef>& src_shapes, const std::vector<uint16_t>& sid_map,
                    uint64_t dst_off) {
    if (spec::kind_is_scalar(kind)) {
        std::memcpy(dst.data() + dst_off, src + src_off, spec::kind_fixed_size(kind));
    } else if (kind == Kind::FIXED_ARRAY) {
        std::memcpy(dst.data() + dst_off, src + src_off, size_t(spec::kind_fixed_size(elem_kind)) * src_aux);
    } else if (kind == Kind::STR) {
        dst.write_str16(dst_off, read_str16(src, src_off));
    } else if (kind == Kind::BYTES) {
        uint32_t n = load_u32(src + src_off);
        const uint8_t* p = (n <= spec::STR_INLINE_MAX)
            ? (src + src_off + 4)
            : (src + uint64_t(load_u32(src + src_off + 12)) * 8ULL);
        dst.write_bytes16(dst_off, std::span<const uint8_t>(p, n));
    } else if (kind == Kind::STRUCT) {
        copy_row_impl(dst, src, src_off, src_aux, src_shapes, sid_map, dst_off);
    } else if (kind == Kind::REF) {
        uint32_t sref = load_u32(src + src_off);
        if (sref != 0) {
            const ShapeDef& s = src_shapes[src_aux - 1];
            uint64_t drow = dst.alloc_heap(s.row_size, s.alignment);
            copy_row_impl(dst, src, uint64_t(sref) * 8ULL, src_aux, src_shapes, sid_map, drow);
            store_u32(dst.data() + dst_off, static_cast<uint32_t>(drow >> 3));
        }
    } else if (kind == Kind::UNION) {
        uint32_t tag = load_u32(src + src_off);
        uint32_t sref = load_u32(src + src_off + 4);
        if (tag > 0 && sref != 0) {
            uint16_t var_sid = src_shapes[src_aux - 1].fields[tag - 1].aux;
            const ShapeDef& vs = src_shapes[var_sid - 1];
            uint64_t drow = dst.alloc_heap(vs.row_size, vs.alignment);
            copy_row_impl(dst, src, uint64_t(sref) * 8ULL, var_sid, src_shapes, sid_map, drow);
            dst.write_union_slot(dst_off, tag, static_cast<uint32_t>(drow >> 3));
        }
    } else if (kind == Kind::ARRAY) {
        uint32_t sref = load_u32(src + src_off);
        if (sref != 0) {
            uint32_t dref = copy_array_impl(dst, src, uint64_t(sref) * 8ULL, elem_kind, src_aux, src_shapes, sid_map);
            store_u32(dst.data() + dst_off, dref);
        }
    } else if (kind == Kind::MAP) {
        uint32_t sref = load_u32(src + src_off);
        if (sref != 0) {
            uint32_t dref = copy_map_impl(dst, src, uint64_t(sref) * 8ULL, elem_kind, src_aux, src_shapes, sid_map);
            store_u32(dst.data() + dst_off, dref);
        }
    } else if (kind == Kind::ANY) {
        copy_any_impl(dst, src, src_off, src_shapes, sid_map, dst_off);
    }
}

void copy_row_impl(BlockBuilder& dst, const uint8_t* src, uint64_t src_row_off,
                   uint16_t src_sid, const std::vector<ShapeDef>& src_shapes,
                   const std::vector<uint16_t>& sid_map, uint64_t dst_row_off) {
    const ShapeDef& s = src_shapes[src_sid - 1];
    if (s.optional_count > 0) {
        uint32_t pb = (s.optional_count + 7u) / 8u;
        std::memcpy(dst.data() + dst_row_off + s.presence_offset,
                    src + src_row_off + s.presence_offset, pb);
    }
    for (const auto& f : s.fields) {
        uint16_t opt1 = f.presence & 0x7FFFu;
        if (opt1 > 0) {
            uint32_t bit = opt1 - 1u;
            bool present = ((src[src_row_off + s.presence_offset + (bit >> 3)] >> (bit & 7u)) & 1u) != 0u;
            if (!present) continue;
        }
        copy_slot_impl(dst, src, src_row_off + f.offset, f.kind, f.elem_kind, f.aux,
                       src_shapes, sid_map, dst_row_off + f.offset);
    }
}

void copy_any_impl(BlockBuilder& dst, const uint8_t* src, uint64_t src_any_off,
                   const std::vector<ShapeDef>& src_shapes, const std::vector<uint16_t>& sid_map,
                   uint64_t dst_any_off) {
    std::memset(dst.data() + dst_any_off, 0, 16);
    Kind k = static_cast<Kind>(src[src_any_off]);
    Kind ek = static_cast<Kind>(src[src_any_off + 1]);
    uint16_t src_sid = load_u16(src + src_any_off + 2);
    uint32_t alen = load_u32(src + src_any_off + 4);
    if (k == Kind::NONE) return;
    if (spec::kind_is_scalar(k)) {
        std::memcpy(dst.data() + dst_any_off, src + src_any_off, 16);
        return;
    }
    if (k == Kind::STR || k == Kind::BYTES) {
        dst.data()[dst_any_off] = static_cast<uint8_t>(k);
        store_u32(dst.data() + dst_any_off + 4, alen);
        if (alen <= spec::ANY_STR_INLINE_MAX) {
            if (alen > 0) std::memcpy(dst.data() + dst_any_off + 8, src + src_any_off + 8, alen);
        } else {
            uint64_t sat = uint64_t(load_u32(src + src_any_off + 12)) * 8ULL;
            uint64_t dat = dst.alloc_heap(alen, 8);
            std::memcpy(dst.data() + dat, src + sat, alen);
            std::memcpy(dst.data() + dst_any_off + 8, src + sat, spec::ANY_STR_PREFIX_BYTES);
            store_u32(dst.data() + dst_any_off + 12, static_cast<uint32_t>(dat >> 3));
        }
        return;
    }
    if (k == Kind::REF) {
        uint16_t dsid = sid_map[src_sid];
        uint64_t srow = uint64_t(load_u32(src + src_any_off + 8)) * 8ULL;
        const ShapeDef& s = src_shapes[src_sid - 1];
        uint64_t drow = dst.alloc_heap(s.row_size, s.alignment);
        copy_row_impl(dst, src, srow, src_sid, src_shapes, sid_map, drow);
        dst.data()[dst_any_off] = static_cast<uint8_t>(Kind::REF);
        store_u16(dst.data() + dst_any_off + 2, dsid);
        store_u32(dst.data() + dst_any_off + 8, static_cast<uint32_t>(drow >> 3));
        return;
    }
    if (k == Kind::UNION) {
        uint16_t dsid = sid_map[src_sid];
        uint32_t tag = load_u32(src + src_any_off + 8);
        uint16_t svar_sid = src_shapes[src_sid - 1].fields[tag - 1].aux;
        uint64_t srow = uint64_t(load_u32(src + src_any_off + 12)) * 8ULL;
        const ShapeDef& vs = src_shapes[svar_sid - 1];
        uint64_t drow = dst.alloc_heap(vs.row_size, vs.alignment);
        copy_row_impl(dst, src, srow, svar_sid, src_shapes, sid_map, drow);
        dst.data()[dst_any_off] = static_cast<uint8_t>(Kind::UNION);
        store_u16(dst.data() + dst_any_off + 2, dsid);
        store_u32(dst.data() + dst_any_off + 8, tag);
        store_u32(dst.data() + dst_any_off + 12, static_cast<uint32_t>(drow >> 3));
        return;
    }
    if (k == Kind::ARRAY || k == Kind::MAP) {
        uint16_t dsid = (src_sid >= 1 && src_sid <= src_shapes.size()) ? sid_map[src_sid] : 0u;
        uint32_t sref = load_u32(src + src_any_off + 8);
        uint32_t dref = (k == Kind::ARRAY)
            ? copy_array_impl(dst, src, uint64_t(sref) * 8ULL, ek, src_sid, src_shapes, sid_map)
            : copy_map_impl(dst, src, uint64_t(sref) * 8ULL, ek, src_sid, src_shapes, sid_map);
        dst.data()[dst_any_off] = static_cast<uint8_t>(k);
        dst.data()[dst_any_off + 1] = static_cast<uint8_t>(ek);
        store_u16(dst.data() + dst_any_off + 2, dsid);
        store_u32(dst.data() + dst_any_off + 8, dref);
    }
}

} // namespace

void BlockBuilder::copy_any_from(const uint8_t* src_img, uint64_t src_any_off,
                                 const std::vector<ShapeDef>& src_shapes, uint64_t dst_any_off) {
    ensure_capacity(static_cast<size_t>(dst_any_off + 16));
    std::vector<uint16_t> sid_map(src_shapes.size() + 1, 0);
    for (size_t i = 0; i < src_shapes.size(); ++i) {
        sid_map[i + 1] = reserve_shape(src_shapes[i].name, src_shapes[i].flags);
    }
    for (size_t i = 0; i < src_shapes.size(); ++i) {
        const ShapeDef& s = src_shapes[i];
        ShapeDef& ds = shapes_[sid_map[i + 1] - 1];
        ds.row_size = s.row_size;
        ds.alignment = s.alignment;
        ds.flags = s.flags;
        ds.optional_count = s.optional_count;
        ds.presence_offset = s.presence_offset;
        ds.fields.reserve(s.fields.size());
        for (const auto& f : s.fields) {
            FieldDef nf = f;
            bool uses_shape = (f.kind == Kind::STRUCT || f.kind == Kind::REF || f.kind == Kind::UNION ||
                              ((f.kind == Kind::ARRAY || f.kind == Kind::MAP) &&
                               (f.elem_kind == Kind::STRUCT || f.elem_kind == Kind::REF || f.elem_kind == Kind::UNION)));
            if (uses_shape && f.aux >= 1 && f.aux <= src_shapes.size()) {
                nf.aux = sid_map[f.aux];
            }
            ds.fields.push_back(std::move(nf));
        }
    }
    copy_any_impl(*this, src_img, src_any_off, src_shapes, sid_map, dst_any_off);
}

void BlockBuilder::set_root_map(Kind val_kind, uint16_t shape_id, uint32_t map_ref) {
    uint8_t* r = buf_.data() + spec::HDR_OFF_ROOT_ANY;
    std::memset(r, 0, 16);
    r[0] = static_cast<uint8_t>(Kind::MAP);
    r[1] = static_cast<uint8_t>(val_kind);
    store_u16(r + 2, shape_id);
    store_u32(r + 8, map_ref);
}

std::vector<uint8_t> BlockBuilder::finish() {
    if (!shapes_written_) write_shape_table();
    uint64_t final_len = align_up(cursor_, 8ULL);
    ensure_capacity(static_cast<size_t>(final_len));
    if (final_len > cursor_) {
        std::memset(buf_.data() + cursor_, 0, static_cast<size_t>(final_len - cursor_));
        cursor_ = static_cast<size_t>(final_len);
    }
    store_u64(buf_.data() + spec::HDR_OFF_IMAGE_LENGTH, final_len);
    if ((features_ & spec::FEAT_CANONICAL_DIGEST) != 0u) {
        auto d128 = compute_block_digest128(buf_.data(), static_cast<size_t>(final_len));
        std::memcpy(buf_.data() + spec::HDR_OFF_DIGEST, d128.data(), 16);
    } else {
        std::memset(buf_.data() + spec::HDR_OFF_DIGEST, 0, 16);
    }
    return std::vector<uint8_t>(buf_.begin(), buf_.begin() + static_cast<ptrdiff_t>(final_len));
}

std::string_view read_str16(const uint8_t* image, uint64_t slot_offset) noexcept {
    uint32_t n = load_u32(image + slot_offset);
    if (n <= spec::STR_INLINE_MAX) {
        return {reinterpret_cast<const char*>(image + slot_offset + 4), n};
    }
    uint64_t at = uint64_t(load_u32(image + slot_offset + 12)) * 8ULL;
    return {reinterpret_cast<const char*>(image + at), n};
}

} // namespace reaktor::struct_v4
