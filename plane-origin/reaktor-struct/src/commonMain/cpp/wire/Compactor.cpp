#include "reaktor_struct/compaction.hpp"
#include "reaktor_struct/builder.hpp"
#include "reaktor_struct/memory.hpp"
#include "reaktor_struct/verify.hpp"

#include <cstring>

namespace reaktor::struct_v4 {

Error compact_block(const uint8_t* src, size_t len, std::vector<uint8_t>& out_compact) {
    Error err = verify_block(src, len);
    if (!err.ok()) return err;

    uint32_t features = load_u32(src + spec::HDR_OFF_FEATURES);
    std::vector<ShapeDef> shapes;
    parse_shapes(src, len, shapes, err);

    BlockBuilder b(features, len);
    for (const auto& s : shapes) b.add_shape(s);
    b.write_shape_table();

    auto copy_slot = [&](auto&& self, Kind kind, Kind elem_kind, uint16_t aux,
                         uint64_t src_off, uint64_t dst_off) -> void {
        switch (kind) {
            case Kind::BOOL: case Kind::I8: case Kind::U8:
                b.data()[dst_off] = src[src_off];
                break;
            case Kind::I16: case Kind::U16:
                std::memcpy(b.data() + dst_off, src + src_off, 2);
                break;
            case Kind::I32: case Kind::U32: case Kind::F32:
                std::memcpy(b.data() + dst_off, src + src_off, 4);
                break;
            case Kind::I64: case Kind::U64: case Kind::F64:
                std::memcpy(b.data() + dst_off, src + src_off, 8);
                break;
            case Kind::FIXED_ARRAY: {
                uint32_t es = spec::kind_fixed_size(elem_kind);
                std::memcpy(b.data() + dst_off, src + src_off, size_t(es) * aux);
                break;
            }
            case Kind::STR:
                b.write_str16(dst_off, read_str16(src, src_off));
                break;
            case Kind::BYTES: {
                auto sv = read_str16(src, src_off);
                b.write_bytes16(dst_off, {reinterpret_cast<const uint8_t*>(sv.data()), sv.size()});
                break;
            }
            case Kind::STRUCT: {
                const ShapeDef& s = shapes[aux - 1];
                uint32_t pres_bytes = (s.optional_count + 7u) / 8u;
                if (pres_bytes > 0) {
                    std::memcpy(b.data() + dst_off + s.presence_offset, src + src_off + s.presence_offset, pres_bytes);
                }
                for (const auto& f : s.fields) {
                    uint16_t opt1 = f.presence & 0x7FFFu;
                    if (opt1 > 0) {
                        uint32_t bit = opt1 - 1u;
                        if (((src[src_off + s.presence_offset + (bit >> 3)] >> (bit & 7u)) & 1u) == 0u) continue;
                    }
                    self(self, f.kind, f.elem_kind, f.aux, src_off + f.offset, dst_off + f.offset);
                }
                break;
            }
            case Kind::REF: {
                const ShapeDef& s = shapes[aux - 1];
                uint64_t s_row = uint64_t(load_u32(src + src_off)) * 8ULL;
                uint64_t d_row = b.alloc_heap(s.row_size, s.alignment);
                store_u32(b.data() + dst_off, static_cast<uint32_t>(d_row >> 3));
                self(self, Kind::STRUCT, Kind::NONE, aux, s_row, d_row);
                break;
            }
            case Kind::ARRAY: {
                uint64_t s_e0 = uint64_t(load_u32(src + src_off)) * 8ULL;
                uint32_t alen = load_u32(src + s_e0 - spec::ARR_SIZE_BYTES + spec::ARR_OFF_LENGTH);
                uint32_t es = 0, ea = 0;
                slot_size_align(elem_kind, Kind::NONE, aux, shapes, es, ea);
                auto [d_e0, d_ref] = b.alloc_array(alen, es, ea, alen);
                store_u32(b.data() + dst_off, d_ref);
                for (uint32_t i = 0; i < alen; ++i) {
                    self(self, elem_kind, Kind::NONE, aux, s_e0 + uint64_t(i) * es, d_e0 + uint64_t(i) * es);
                }
                break;
            }
            case Kind::MAP: {
                uint64_t s_e0 = uint64_t(load_u32(src + src_off)) * 8ULL;
                uint32_t mlen = load_u32(src + s_e0 - spec::ARR_SIZE_BYTES + spec::ARR_OFF_LENGTH);
                uint32_t val_off = 0, es = 0, ea = 0;
                map_entry_layout(elem_kind, aux, shapes, val_off, es, ea);
                auto [d_e0, d_ref] = b.alloc_array(mlen, es, ea, mlen);
                store_u32(b.data() + dst_off, d_ref);
                for (uint32_t i = 0; i < mlen; ++i) {
                    uint64_t se = s_e0 + uint64_t(i) * es;
                    uint64_t de = d_e0 + uint64_t(i) * es;
                    b.write_str16(de, read_str16(src, se));
                    self(self, elem_kind, Kind::NONE, aux, se + val_off, de + val_off);
                }
                break;
            }
            default: break;
        }
    };

    const uint8_t* r = src + spec::HDR_OFF_ROOT_ANY;
    Kind rk = static_cast<Kind>(r[0]);
    Kind rek = static_cast<Kind>(r[1]);
    uint16_t rsid = load_u16(r + 2);
    if (rk == Kind::ARRAY) {
        uint64_t s_e0 = uint64_t(load_u32(r + 8)) * 8ULL;
        uint32_t alen = load_u32(src + s_e0 - spec::ARR_SIZE_BYTES + spec::ARR_OFF_LENGTH);
        uint32_t es = 0, ea = 0;
        slot_size_align(rek, Kind::NONE, rsid, shapes, es, ea);
        auto [d_e0, d_ref] = b.alloc_array(alen, es, ea, alen);
        b.set_root_array(rek, rsid, d_ref);
        for (uint32_t i = 0; i < alen; ++i) {
            copy_slot(copy_slot, rek, Kind::NONE, rsid, s_e0 + uint64_t(i) * es, d_e0 + uint64_t(i) * es);
        }
    } else if (rk == Kind::REF) {
        const ShapeDef& s = shapes[rsid - 1];
        uint64_t s_row = uint64_t(load_u32(r + 8)) * 8ULL;
        uint64_t d_row = b.alloc_heap(s.row_size, s.alignment);
        b.set_root_ref(rsid, static_cast<uint32_t>(d_row >> 3));
        copy_slot(copy_slot, Kind::STRUCT, Kind::NONE, rsid, s_row, d_row);
    } else if (rk == Kind::MAP) {
        uint64_t s_e0 = uint64_t(load_u32(r + 8)) * 8ULL;
        uint32_t mlen = load_u32(src + s_e0 - spec::ARR_SIZE_BYTES + spec::ARR_OFF_LENGTH);
        uint32_t val_off = 0, es = 0, ea = 0;
        map_entry_layout(rek, rsid, shapes, val_off, es, ea);
        auto [d_e0, d_ref] = b.alloc_array(mlen, es, ea, mlen);
        b.set_root_map(rek, rsid, d_ref);
        for (uint32_t i = 0; i < mlen; ++i) {
            uint64_t se = s_e0 + uint64_t(i) * es;
            uint64_t de = d_e0 + uint64_t(i) * es;
            b.write_str16(de, read_str16(src, se));
            copy_slot(copy_slot, rek, Kind::NONE, rsid, se + val_off, de + val_off);
        }
    } else {
        std::memcpy(b.data() + spec::HDR_OFF_ROOT_ANY, r, 16);
    }

    out_compact = b.finish();
    return {};
}

} // namespace reaktor::struct_v4
