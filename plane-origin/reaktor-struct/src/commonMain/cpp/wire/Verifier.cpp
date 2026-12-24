#include "reaktor_struct/verify.hpp"
#include "reaktor_struct/builder.hpp"
#include "reaktor_struct/crypto.hpp"
#include "reaktor_struct/memory.hpp"

#include <algorithm>
#include <cstring>
#include <unordered_map>

namespace reaktor::struct_v4 {

namespace {

inline Error make_err(Status code, uint64_t off, std::string msg, std::string field = {}) {
    return Error{code, off, std::move(field), std::move(msg)};
}

class OwnershipBitmap {
public:
    explicit OwnershipBitmap(uint64_t image_bytes)
        : units_((image_bytes + 7ULL) >> 3),
          words_((units_ + 63ULL) >> 6, 0ULL) {}

    bool claim(uint64_t off, uint64_t size) noexcept {
        if (size == 0) return true;
        uint64_t u0 = off >> 3;
        uint64_t u_end = (off + size + 7ULL) >> 3;
        if (u_end > units_) return false;
        for (uint64_t u = u0; u < u_end; ++u) {
            uint64_t w = u >> 6;
            uint64_t mask = 1ULL << (u & 63ULL);
            if (words_[w] & mask) return false;
            words_[w] |= mask;
        }
        return true;
    }

private:
    uint64_t units_;
    std::vector<uint64_t> words_;
};

struct Span {
    uint32_t start;
    uint32_t end;
};

struct VerifyCtx {
    const uint8_t* img;
    uint64_t img_len;
    uint32_t features;
    Limits limits;
    std::vector<ShapeDef> shapes;
    std::vector<std::vector<Span>> padding;
    OwnershipBitmap owned;
    std::unordered_map<uint64_t, uint32_t> interned_strs;
    Error err;

    VerifyCtx(const uint8_t* b, uint64_t n, uint32_t feat, Limits lim)
        : img(b), img_len(n), features(feat), limits(lim), owned(n) {
        limits.max_depth = std::min(limits.max_depth, 64u);
    }

    bool fail(Status code, uint64_t off, const char* msg) {
        if (err.ok()) err = make_err(code, off, msg);
        return false;
    }

    bool verify_str_or_bytes_slot(uint64_t slot_off, bool is_utf8) {
        uint32_t slen = load_u32(img + slot_off);
        if (slen <= spec::STR_INLINE_MAX) {
            if (slen < spec::STR_INLINE_MAX &&
                !bytes_all_zero(img + slot_off + 4 + slen, spec::STR_INLINE_MAX - slen)) {
                return fail(Status::ERR_NONZERO_PADDING, slot_off + 4 + slen,
                            "Non-zero trailing bytes in short string slot");
            }
            if (is_utf8) {
                uint64_t bad = 0;
                if (!validate_utf8(img + slot_off + 4, slen, &bad)) {
                    return fail(Status::ERR_INVALID_UTF8, slot_off + 4 + bad, "Invalid UTF-8 in inline string");
                }
            }
            return true;
        }

        uint32_t ref = load_u32(img + slot_off + 12);
        if (ref == 0) return fail(Status::ERR_BAD_REF, slot_off + 12, "Zero reference in long string");
        uint64_t at = uint64_t(ref) * 8ULL;
        uint64_t padded = align_up(slen, 8ULL);
        if (at < spec::HDR_SIZE_BYTES || at > img_len || padded > img_len - at) {
            return fail(Status::ERR_BAD_STRING_BOUNDS, slot_off, "Long string out of image bounds");
        }
        if (load_u64(img + slot_off + 4) != load_u64(img + at)) {
            return fail(Status::ERR_PREFIX_MISMATCH, slot_off + 4, "Long string inline prefix mismatch");
        }

        bool intern_enabled = (features & spec::FEAT_STRING_INTERN_POOL) != 0 && is_utf8;
        if (intern_enabled) {
            auto it = interned_strs.find(at);
            if (it != interned_strs.end()) {
                if (it->second != slen) {
                    return fail(Status::ERR_OVERLAP_OWNERSHIP, at, "Interned string offset/length conflict");
                }
                return true;
            }
        }

        if (!owned.claim(at, padded)) {
            return fail(Status::ERR_OVERLAP_OWNERSHIP, at, "Overlapping ownership on long string");
        }
        if (padded > slen && !bytes_all_zero(img + at + slen, padded - slen)) {
            return fail(Status::ERR_NONZERO_PADDING, at + slen, "Non-zero trailing bytes after long string");
        }
        if (is_utf8) {
            uint64_t bad = 0;
            if (!validate_utf8(img + at, slen, &bad)) {
                return fail(Status::ERR_INVALID_UTF8, at + bad, "Invalid UTF-8 in heap string");
            }
            if (intern_enabled) {
                interned_strs.emplace(at, slen);
            }
        }
        return true;
    }

    bool verify_slot(Kind kind, Kind elem_kind, uint16_t aux, uint64_t slot_off, uint32_t depth) {
        if (depth > limits.max_depth) {
            return fail(Status::ERR_OVERLAP_OWNERSHIP, slot_off, "Maximum nesting depth exceeded");
        }
        switch (kind) {
            case Kind::BOOL:
                if (img[slot_off] > 1u) return fail(Status::ERR_INVALID_BOOL, slot_off, "Boolean value must be 0 or 1");
                return true;
            case Kind::I8: case Kind::I16: case Kind::I32: case Kind::I64:
            case Kind::U8: case Kind::U16: case Kind::U32: case Kind::U64:
            case Kind::F32: case Kind::F64:
                return true;
            case Kind::FIXED_ARRAY:
                if (elem_kind == Kind::BOOL) {
                    for (uint16_t i = 0; i < aux; ++i) {
                        if (img[slot_off + i] > 1u) return fail(Status::ERR_INVALID_BOOL, slot_off + i, "Boolean in fixed array > 1");
                    }
                }
                return true;
            case Kind::STR: return verify_str_or_bytes_slot(slot_off, true);
            case Kind::BYTES: return verify_str_or_bytes_slot(slot_off, false);
            case Kind::STRUCT: {
                if (aux == 0 || aux > shapes.size() || (shapes[aux - 1].flags & spec::SFLAG_UNION) != 0u) {
                    return fail(Status::ERR_INVALID_SHAPE, slot_off, "Bad struct shape");
                }
                return verify_row(aux, slot_off, depth + 1);
            }
            case Kind::REF: {
                uint32_t ref = load_u32(img + slot_off);
                if (ref == 0) return fail(Status::ERR_BAD_REF, slot_off, "Zero ref slot");
                if (aux == 0 || aux > shapes.size() || (shapes[aux - 1].flags & spec::SFLAG_UNION) != 0u) {
                    return fail(Status::ERR_INVALID_SHAPE, slot_off, "Bad ref shape");
                }
                const ShapeDef& s = shapes[aux - 1];
                uint64_t at = uint64_t(ref) * 8ULL;
                if (at < spec::HDR_SIZE_BYTES || (at % s.alignment) != 0 ||
                    at > img_len || s.row_size > img_len - at) {
                    return fail(Status::ERR_BAD_REF, slot_off, "Ref target out of bounds or misaligned");
                }
                if (!owned.claim(at, s.row_size)) {
                    return fail(Status::ERR_OVERLAP_OWNERSHIP, at, "Overlapping row ref ownership");
                }
                return verify_row(aux, at, depth + 1);
            }
            case Kind::ARRAY: {
                uint32_t ref = load_u32(img + slot_off);
                if (ref == 0) return fail(Status::ERR_BAD_REF, slot_off, "Zero array ref");
                return verify_array(elem_kind, aux, ref, slot_off, depth + 1);
            }
            case Kind::MAP: {
                uint32_t ref = load_u32(img + slot_off);
                if (ref == 0) return fail(Status::ERR_BAD_REF, slot_off, "Zero map ref");
                return verify_map(elem_kind, aux, ref, slot_off, depth + 1);
            }
            case Kind::ANY: return verify_any(slot_off, depth + 1);
            case Kind::UNION: {
                if (aux == 0 || aux > shapes.size()) return fail(Status::ERR_INVALID_SHAPE, slot_off, "Bad union shape id");
                const ShapeDef& u = shapes[aux - 1];
                if ((u.flags & spec::SFLAG_UNION) == 0u) return fail(Status::ERR_INVALID_SHAPE, slot_off, "Non-union shape in UNION slot");
                uint32_t tag = load_u32(img + slot_off);
                if (tag == 0 || tag > u.fields.size()) return fail(Status::ERR_BAD_ANY_SLOT, slot_off, "Union tag out of bounds");
                uint16_t var_sid = u.fields[tag - 1].aux;
                return verify_slot(Kind::REF, Kind::NONE, var_sid, slot_off + 4, depth);
            }
            default: return fail(Status::ERR_INVALID_SHAPE, slot_off, "Unknown slot kind");
        }
    }

    bool verify_row(uint16_t shape_id, uint64_t row_off, uint32_t depth) {
        if (depth > limits.max_depth) return fail(Status::ERR_OVERLAP_OWNERSHIP, row_off, "Maximum depth exceeded");
        const ShapeDef& s = shapes[shape_id - 1];
        uint32_t pres_bytes = (s.optional_count + 7u) / 8u;
        if (s.optional_count > 0) {
            uint32_t rem = s.optional_count & 7u;
            if (rem != 0) {
                uint8_t last = img[row_off + s.presence_offset + pres_bytes - 1];
                if ((last >> rem) != 0u) {
                    return fail(Status::ERR_NONZERO_PADDING, row_off + s.presence_offset + pres_bytes - 1,
                                "Non-zero unused presence bits");
                }
            }
        }

        for (const auto& f : s.fields) {
            uint32_t fs = 0, fa = 0;
            slot_size_align(f.kind, f.elem_kind, f.aux, shapes, fs, fa);

            uint16_t opt_idx1 = f.presence & 0x7FFFu;
            if (opt_idx1 > 0) {
                uint32_t bit = opt_idx1 - 1u;
                uint8_t b = img[row_off + s.presence_offset + (bit >> 3)];
                bool present = ((b >> (bit & 7u)) & 1u) != 0u;
                if (!present) {
                    if (!bytes_all_zero(img + row_off + f.offset, fs)) {
                        return fail(Status::ERR_NONZERO_PADDING, row_off + f.offset,
                                    "Absent optional field has non-zero bytes");
                    }
                    continue;
                }
            }
            if (!verify_slot(f.kind, f.elem_kind, f.aux, row_off + f.offset, depth)) return false;
        }

        for (const auto span : padding[shape_id - 1]) {
            for (uint32_t b = span.start; b < span.end; ++b) {
                if (img[row_off + b] != 0) {
                    return fail(Status::ERR_NONZERO_PADDING, row_off + b, "Non-zero row padding byte");
                }
            }
        }
        return true;
    }

    bool verify_array(Kind elem_kind, uint16_t shape_id, uint32_t ref, uint64_t ref_site, uint32_t depth) {
        if (!valid_array_or_map_elem(elem_kind)) return fail(Status::ERR_BAD_ARRAY, ref_site, "Invalid array element kind");
        uint32_t es = 0, ea = 0;
        if (!slot_size_align(elem_kind, Kind::NONE, shape_id, shapes, es, ea) || es == 0) {
            return fail(Status::ERR_BAD_ARRAY, ref_site, "Zero-sized or invalid array element");
        }
        uint64_t elem0 = uint64_t(ref) * 8ULL;
        if (elem0 < spec::HDR_SIZE_BYTES + spec::ARR_SIZE_BYTES || elem0 > img_len || (elem0 % ea) != 0) {
            return fail(Status::ERR_BAD_REF, ref_site, "Array element 0 out of bounds or misaligned");
        }
        uint64_t hdr = elem0 - spec::ARR_SIZE_BYTES;
        uint32_t len = load_u32(img + hdr + spec::ARR_OFF_LENGTH);
        uint32_t cap = load_u32(img + hdr + spec::ARR_OFF_CAPACITY);
        if (!es || len > cap || cap > (img_len - elem0) / es) return fail(Status::ERR_BAD_ARRAY, hdr, "Array length exceeds capacity");
        uint64_t total_padded = align_up(uint64_t(cap) * uint64_t(es), 8ULL);
        if (total_padded > img_len - elem0) return fail(Status::ERR_BAD_ARRAY, hdr, "Array elements exceed image bounds");
        if (!owned.claim(hdr, spec::ARR_SIZE_BYTES + total_padded)) {
            return fail(Status::ERR_OVERLAP_OWNERSHIP, hdr, "Overlapping array ownership");
        }
        uint64_t used_bytes = uint64_t(len) * uint64_t(es);
        if (total_padded > used_bytes && !bytes_all_zero(img + elem0 + used_bytes, total_padded - used_bytes)) {
            return fail(Status::ERR_NONZERO_PADDING, elem0 + used_bytes, "Non-zero spare array capacity");
        }
        if (elem_kind != Kind::BOOL && spec::kind_is_scalar(elem_kind)) return true;
        for (uint32_t i = 0; i < len; ++i) {
            if (!verify_slot(elem_kind, Kind::NONE, shape_id, elem0 + uint64_t(i) * es, depth)) return false;
        }
        return true;
    }

    bool verify_map(Kind val_kind, uint16_t shape_id, uint32_t ref, uint64_t ref_site, uint32_t depth) {
        if (!valid_array_or_map_elem(val_kind)) return fail(Status::ERR_BAD_ARRAY, ref_site, "Invalid map value kind");
        uint32_t val_off = 0, es = 0, ea = 0;
        if (!map_entry_layout(val_kind, shape_id, shapes, val_off, es, ea)) {
            return fail(Status::ERR_BAD_ARRAY, ref_site, "Invalid map entry layout");
        }
        uint64_t elem0 = uint64_t(ref) * 8ULL;
        if (elem0 < spec::HDR_SIZE_BYTES + spec::ARR_SIZE_BYTES || elem0 > img_len || (elem0 % ea) != 0) {
            return fail(Status::ERR_BAD_REF, ref_site, "Map element 0 out of bounds or misaligned");
        }
        uint64_t hdr = elem0 - spec::ARR_SIZE_BYTES;
        uint32_t len = load_u32(img + hdr + spec::ARR_OFF_LENGTH);
        uint32_t cap = load_u32(img + hdr + spec::ARR_OFF_CAPACITY);
        if (!es || len > cap || cap > (img_len - elem0) / es) return fail(Status::ERR_BAD_ARRAY, hdr, "Map length > capacity");
        uint64_t total_bytes = align_up(uint64_t(cap) * uint64_t(es), 8ULL);
        if (total_bytes > img_len - elem0) return fail(Status::ERR_BAD_ARRAY, hdr, "Map out of bounds");
        if (!owned.claim(hdr, spec::ARR_SIZE_BYTES + total_bytes)) {
            return fail(Status::ERR_OVERLAP_OWNERSHIP, hdr, "Overlapping map ownership");
        }
        uint64_t used_bytes = uint64_t(len) * uint64_t(es);
        if (total_bytes > used_bytes && !bytes_all_zero(img + elem0 + used_bytes, total_bytes - used_bytes)) {
            return fail(Status::ERR_NONZERO_PADDING, elem0 + used_bytes, "Non-zero spare map capacity");
        }

        uint32_t vs = 0, va = 0;
        slot_size_align(val_kind, Kind::NONE, shape_id, shapes, vs, va);
        std::string_view previous;
        for (uint32_t i = 0; i < len; ++i) {
            uint64_t eoff = elem0 + uint64_t(i) * es;
            if (!verify_str_or_bytes_slot(eoff, true)) return false;
            std::string_view key = read_str16(img, eoff);
            if (i != 0 && key <= previous) {
                return fail(Status::ERR_DUPLICATE_MAP_KEY, eoff, "Map keys must be sorted and distinct");
            }
            previous = key;
            if (val_off > 16 && !bytes_all_zero(img + eoff + 16, val_off - 16)) {
                return fail(Status::ERR_NONZERO_PADDING, eoff + 16, "Non-zero padding in map entry");
            }
            if (!verify_slot(val_kind, Kind::NONE, shape_id, eoff + val_off, depth)) return false;
            uint64_t tail = uint64_t(val_off) + vs;
            if (es > tail && !bytes_all_zero(img + eoff + tail, es - tail)) {
                return fail(Status::ERR_NONZERO_PADDING, eoff + tail, "Non-zero tail padding in map entry");
            }
        }
        return true;
    }

    bool verify_any(uint64_t off, uint32_t depth) {
        if (depth > limits.max_depth) return fail(Status::ERR_OVERLAP_OWNERSHIP, off, "Maximum depth exceeded");
        uint8_t raw_k = img[off];
        uint8_t raw_ek = img[off + 1];
        if (raw_k > static_cast<uint8_t>(Kind::UNION) || raw_ek > static_cast<uint8_t>(Kind::UNION)) {
            return fail(Status::ERR_BAD_ANY_SLOT, off, "Unknown kind or element_kind in any slot");
        }
        Kind k = static_cast<Kind>(raw_k);
        Kind ek = static_cast<Kind>(raw_ek);
        uint16_t sid = load_u16(img + off + 2);
        uint32_t alen = load_u32(img + off + 4);

        if (k == Kind::NONE) {
            if (!bytes_all_zero(img + off, 16)) return fail(Status::ERR_BAD_ANY_SLOT, off, "Non-zero bytes in null any slot");
            return true;
        }
        if (spec::kind_is_scalar(k)) {
            if (ek != Kind::NONE || sid != 0 || alen != 0) {
                return fail(Status::ERR_BAD_ANY_SLOT, off, "Unused header bytes non-zero in scalar any slot");
            }
            uint32_t sz = spec::kind_fixed_size(k);
            if (k == Kind::BOOL && img[off + 8] > 1u) return fail(Status::ERR_INVALID_BOOL, off + 8, "Boolean in any slot > 1");
            if (sz < 8 && !bytes_all_zero(img + off + 8 + sz, 8 - sz)) {
                return fail(Status::ERR_BAD_ANY_SLOT, off + 8 + sz, "Non-zero trailing bytes in scalar any slot");
            }
            return true;
        }
        if (k == Kind::STR || k == Kind::BYTES) {
            if (ek != Kind::NONE || sid != 0) return fail(Status::ERR_BAD_ANY_SLOT, off, "Non-zero unused bytes in str/bytes any slot");
            bool is_utf8 = (k == Kind::STR);
            if (alen <= spec::ANY_STR_INLINE_MAX) {
                if (alen < spec::ANY_STR_INLINE_MAX &&
                    !bytes_all_zero(img + off + 8 + alen, spec::ANY_STR_INLINE_MAX - alen)) {
                    return fail(Status::ERR_NONZERO_PADDING, off + 8 + alen, "Non-zero tail in inline any str");
                }
                if (is_utf8) {
                    uint64_t bad = 0;
                    if (!validate_utf8(img + off + 8, alen, &bad)) {
                        return fail(Status::ERR_INVALID_UTF8, off + 8 + bad, "Invalid UTF-8 in inline any str");
                    }
                }
                return true;
            }
            uint32_t ref = load_u32(img + off + 12);
            if (ref == 0) return fail(Status::ERR_BAD_REF, off + 12, "Zero ref in long any str");
            uint64_t at = uint64_t(ref) * 8ULL;
            uint64_t padded = align_up(alen, 8ULL);
            if (at < spec::HDR_SIZE_BYTES || at > img_len || padded > img_len - at) {
                return fail(Status::ERR_BAD_STRING_BOUNDS, off, "Long any str out of bounds");
            }
            if (load_u32(img + off + 8) != load_u32(img + at)) {
                return fail(Status::ERR_PREFIX_MISMATCH, off + 8, "Long any str 4-byte prefix mismatch");
            }
            if (!owned.claim(at, padded)) return fail(Status::ERR_OVERLAP_OWNERSHIP, at, "Overlapping any str ownership");
            if (padded > alen && !bytes_all_zero(img + at + alen, padded - alen)) {
                return fail(Status::ERR_NONZERO_PADDING, at + alen, "Non-zero tail after long any str");
            }
            if (is_utf8) {
                uint64_t bad = 0;
                if (!validate_utf8(img + at, alen, &bad)) return fail(Status::ERR_INVALID_UTF8, at + bad, "Invalid UTF-8 in long any str");
            }
            return true;
        }
        if (k == Kind::REF) {
            if (ek != Kind::NONE || alen != 0 || load_u32(img + off + 12) != 0) {
                return fail(Status::ERR_BAD_ANY_SLOT, off, "Unused bytes non-zero in ref any slot");
            }
            if (sid == 0 || sid > shapes.size() || (shapes[sid - 1].flags & spec::SFLAG_UNION) != 0u) {
                return fail(Status::ERR_INVALID_SHAPE, off + 2, "Bad ref shape id");
            }
            return verify_slot(Kind::REF, Kind::NONE, sid, off + 8, depth);
        }
        if (k == Kind::UNION) {
            if (ek != Kind::NONE || alen != 0) {
                return fail(Status::ERR_BAD_ANY_SLOT, off, "Unused bytes non-zero in union any slot");
            }
            if (sid == 0 || sid > shapes.size() || (shapes[sid - 1].flags & spec::SFLAG_UNION) == 0u) {
                return fail(Status::ERR_INVALID_SHAPE, off + 2, "Bad union shape id");
            }
            return verify_slot(Kind::UNION, Kind::NONE, sid, off + 8, depth);
        }
        if (k == Kind::ARRAY || k == Kind::MAP) {
            if (alen != 0 || load_u32(img + off + 12) != 0) {
                return fail(Status::ERR_BAD_ANY_SLOT, off, "Unused bytes non-zero in container any slot");
            }
            bool needs_sid = (ek == Kind::STRUCT || ek == Kind::REF || ek == Kind::UNION);
            if ((!needs_sid && sid != 0) || (needs_sid && (sid == 0 || sid > shapes.size()))) {
                return fail(Status::ERR_BAD_ANY_SLOT, off + 2, "Invalid shape id in container any slot");
            }
            if ((ek == Kind::STRUCT || ek == Kind::REF) && (shapes[sid - 1].flags & spec::SFLAG_UNION) != 0u) {
                return fail(Status::ERR_INVALID_SHAPE, off + 2, "Union shape referenced by STRUCT/REF container");
            }
            if (ek == Kind::UNION && (shapes[sid - 1].flags & spec::SFLAG_UNION) == 0u) {
                return fail(Status::ERR_INVALID_SHAPE, off + 2, "Non-union shape referenced by UNION container");
            }
            uint32_t ref = load_u32(img + off + 8);
            if (ref == 0) return fail(Status::ERR_BAD_REF, off + 8, "Zero container ref in any slot");
            return (k == Kind::ARRAY) ? verify_array(ek, sid, ref, off + 8, depth)
                                      : verify_map(ek, sid, ref, off + 8, depth);
        }
        return fail(Status::ERR_BAD_ANY_SLOT, off, "Disallowed kind in any slot");
    }
};

bool parse_owned_shapes(const uint8_t* image, size_t len, std::vector<ShapeDef>& out_shapes,
                        Error& err, OwnershipBitmap& owned) {
    out_shapes.clear();
    if (len < spec::HDR_SIZE_BYTES) {
        err = make_err(Status::ERR_BAD_LENGTH, 0, "Image smaller than 64-byte header");
        return false;
    }
    uint32_t sc = load_u32(image + spec::HDR_OFF_SHAPE_COUNT);
    uint32_t sref = load_u32(image + spec::HDR_OFF_SHAPE_TABLE_REF);
    if (sc == 0) {
        if (sref != 0) {
            err = make_err(Status::ERR_BAD_SHAPE_TABLE, spec::HDR_OFF_SHAPE_TABLE_REF,
                           "shape_count is 0 but shape_table_ref is non-zero");
            return false;
        }
        return true;
    }
    if (sc > spec::MAX_SHAPES) {
        err = make_err(Status::ERR_BAD_SHAPE_TABLE, spec::HDR_OFF_SHAPE_COUNT, "Shape count exceeds 65535");
        return false;
    }
    uint64_t soff = uint64_t(sref) * 8ULL;
    uint64_t sbytes = uint64_t(sc) * spec::SHAPE_SIZE_BYTES;
    if (sref == 0 || soff < spec::HDR_SIZE_BYTES || soff > len || sbytes > len - soff) {
        err = make_err(Status::ERR_BAD_SHAPE_TABLE, spec::HDR_OFF_SHAPE_TABLE_REF, "Shape table out of bounds");
        return false;
    }
    if (!owned.claim(soff, sbytes)) {
        err = make_err(Status::ERR_OVERLAP_OWNERSHIP, soff, "Overlapping shape table");
        return false;
    }

    out_shapes.resize(sc);
    for (uint32_t i = 0; i < sc; ++i) {
        uint64_t sh = soff + uint64_t(i) * spec::SHAPE_SIZE_BYTES;
        ShapeDef& s = out_shapes[i];
        s.fingerprint     = load_u64(image + sh + spec::SHAPE_OFF_FINGERPRINT);
        s.row_size        = load_u32(image + sh + spec::SHAPE_OFF_ROW_SIZE);
        uint16_t fc       = load_u16(image + sh + spec::SHAPE_OFF_FIELD_COUNT);
        s.optional_count  = load_u16(image + sh + spec::SHAPE_OFF_OPTIONAL_COUNT);
        s.presence_offset = load_u32(image + sh + spec::SHAPE_OFF_PRESENCE_OFFSET);
        uint32_t fref     = load_u32(image + sh + spec::SHAPE_OFF_FIELDS_REF);
        uint32_t nref     = load_u32(image + sh + spec::SHAPE_OFF_NAME_REF);
        uint16_t nlen     = load_u16(image + sh + spec::SHAPE_OFF_NAME_LENGTH);
        uint8_t apow      = image[sh + spec::SHAPE_OFF_ALIGNMENT_POW2];
        s.flags           = image[sh + spec::SHAPE_OFF_FLAGS];

        if (apow > 6u) {
            err = make_err(Status::ERR_INVALID_SHAPE, sh + spec::SHAPE_OFF_ALIGNMENT_POW2, "Alignment > 64");
            return false;
        }
        s.alignment = static_cast<uint8_t>(1u << apow);
        if ((s.flags & ~spec::SFLAG_KNOWN_MASK) != 0u) {
            err = make_err(Status::ERR_INVALID_SHAPE, sh + spec::SHAPE_OFF_FLAGS, "Unknown shape flag");
            return false;
        }
        if (s.row_size == 0 || s.row_size > len || (s.row_size % s.alignment) != 0) {
            err = make_err(Status::ERR_INVALID_SHAPE, sh + spec::SHAPE_OFF_ROW_SIZE,
                           "Row size is out of bounds or misaligned");
            return false;
        }
        if (s.optional_count > spec::MAX_OPTIONAL_FIELDS) {
            err = make_err(Status::ERR_INVALID_SHAPE, sh + spec::SHAPE_OFF_OPTIONAL_COUNT, "Too many optional fields");
            return false;
        }
        if (nlen > 0) {
            uint64_t noff = uint64_t(nref) * 8ULL;
            uint64_t npad = align_up(nlen, 8ULL);
            if (nref == 0 || noff < spec::HDR_SIZE_BYTES || noff > len || npad > len - noff) {
                err = make_err(Status::ERR_INVALID_SHAPE, sh + spec::SHAPE_OFF_NAME_REF, "Shape name out of bounds");
                return false;
            }
            if (!owned.claim(noff, npad)) {
                err = make_err(Status::ERR_OVERLAP_OWNERSHIP, noff, "Overlapping shape name");
                return false;
            }
            if (npad > nlen && !bytes_all_zero(image + noff + nlen, npad - nlen)) {
                err = make_err(Status::ERR_NONZERO_PADDING, noff + nlen, "Non-zero padding after shape name");
                return false;
            }
            uint64_t bad = 0;
            if (!validate_utf8(image + noff, nlen, &bad)) {
                err = make_err(Status::ERR_INVALID_UTF8, noff + bad, "Invalid UTF-8 in shape name");
                return false;
            }
            s.name.assign(reinterpret_cast<const char*>(image + noff), nlen);
        }
        if (fc > 0) {
            uint64_t foff = uint64_t(fref) * 8ULL;
            uint64_t fbytes = uint64_t(fc) * spec::FIELD_SIZE_BYTES;
            if (fref == 0 || foff < spec::HDR_SIZE_BYTES || foff > len || fbytes > len - foff) {
                err = make_err(Status::ERR_INVALID_SHAPE, sh + spec::SHAPE_OFF_FIELDS_REF, "Field table out of bounds");
                return false;
            }
            if (!owned.claim(foff, fbytes)) {
                err = make_err(Status::ERR_OVERLAP_OWNERSHIP, foff, "Overlapping field table");
                return false;
            }
            s.fields.resize(fc);
            for (uint16_t j = 0; j < fc; ++j) {
                uint64_t fe = foff + uint64_t(j) * spec::FIELD_SIZE_BYTES;
                FieldDef& f = s.fields[j];
                uint32_t fnref = load_u32(image + fe + spec::FIELD_OFF_NAME_REF);
                uint16_t fnlen = load_u16(image + fe + spec::FIELD_OFF_NAME_LENGTH);
                uint8_t raw_kind = image[fe + spec::FIELD_OFF_KIND];
                uint8_t raw_ek   = image[fe + spec::FIELD_OFF_ELEMENT_KIND];
                if (raw_kind == 0u || raw_kind > static_cast<uint8_t>(Kind::UNION) ||
                    raw_ek > static_cast<uint8_t>(Kind::UNION)) {
                    err = make_err(Status::ERR_INVALID_SHAPE, fe, "Invalid field kind or element_kind");
                    return false;
                }
                f.kind      = static_cast<Kind>(raw_kind);
                f.elem_kind = static_cast<Kind>(raw_ek);
                if (f.kind != Kind::ARRAY && f.kind != Kind::MAP && f.kind != Kind::FIXED_ARRAY &&
                    f.elem_kind != Kind::NONE) {
                    err = make_err(Status::ERR_INVALID_SHAPE, fe, "Non-zero element_kind on non-container field");
                    return false;
                }
                f.offset    = load_u32(image + fe + spec::FIELD_OFF_OFFSET);
                f.aux       = load_u16(image + fe + spec::FIELD_OFF_AUX);
                f.presence  = load_u16(image + fe + spec::FIELD_OFF_PRESENCE);

                if (fnlen == 0) {
                    err = make_err(Status::ERR_INVALID_SHAPE, fe, "Empty field name");
                    return false;
                }
                uint64_t fnoff = uint64_t(fnref) * 8ULL;
                uint64_t fnpad = align_up(fnlen, 8ULL);
                if (fnref == 0 || fnoff < spec::HDR_SIZE_BYTES || fnoff > len || fnpad > len - fnoff) {
                    err = make_err(Status::ERR_INVALID_SHAPE, fe, "Field name out of bounds");
                    return false;
                }
                if (!owned.claim(fnoff, fnpad)) {
                    err = make_err(Status::ERR_OVERLAP_OWNERSHIP, fnoff, "Overlapping field name");
                    return false;
                }
                if (fnpad > fnlen && !bytes_all_zero(image + fnoff + fnlen, fnpad - fnlen)) {
                    err = make_err(Status::ERR_NONZERO_PADDING, fnoff + fnlen, "Non-zero padding after field name");
                    return false;
                }
                uint64_t bad = 0;
                if (!validate_utf8(image + fnoff, fnlen, &bad)) {
                    err = make_err(Status::ERR_INVALID_UTF8, fnoff + bad, "Invalid UTF-8 in field name");
                    return false;
                }
                f.name.assign(reinterpret_cast<const char*>(image + fnoff), fnlen);
                if (j > 0 && !(s.fields[j - 1].name < f.name)) {
                    err = make_err(Status::ERR_INVALID_SHAPE, fe, "Field names not strictly sorted and distinct");
                    return false;
                }
            }
        }
    }
    return true;
}

bool valid_by_value_depth(const std::vector<ShapeDef>& shapes, uint32_t max_depth) {
    if (max_depth == 0u) return shapes.empty();
    struct Frame {
        size_t shape;
        size_t next_field = 0;
        uint32_t height = 1;
    };
    constexpr uint32_t visiting = UINT32_MAX - 1;
    constexpr uint32_t unseen = UINT32_MAX;
    std::vector<uint32_t> height(shapes.size(), unseen);
    std::vector<Frame> stack;
    for (size_t start = 0; start < shapes.size(); ++start) {
        if (height[start] != unseen) continue;
        height[start] = visiting;
        stack.push_back({start, 0, 1});
        while (!stack.empty()) {
            auto& frame = stack.back();
            if (frame.height > max_depth) return false;
            const auto& fields = shapes[frame.shape].fields;
            if (frame.next_field == fields.size()) {
                uint32_t completed = frame.height;
                height[frame.shape] = completed;
                stack.pop_back();
                if (!stack.empty()) {
                    stack.back().height = std::max(stack.back().height, completed + 1u);
                }
                continue;
            }
            const auto& field = fields[frame.next_field++];
            if (field.kind != Kind::STRUCT) continue;
            if (field.aux == 0u || field.aux > shapes.size()) return false;
            const size_t child = field.aux - 1u;
            if (height[child] == visiting) return false;
            if (height[child] == unseen) {
                if (stack.size() >= max_depth) return false;
                height[child] = visiting;
                stack.push_back({child, 0, 1});
                continue;
            }
            frame.height = std::max(frame.height, height[child] + 1u);
            if (frame.height > max_depth) return false;
        }
    }
    return true;
}

bool field_uses_shape(const FieldDef& field) noexcept {
    Kind k = (field.kind == Kind::ARRAY || field.kind == Kind::MAP) ? field.elem_kind : field.kind;
    return k == Kind::STRUCT || k == Kind::REF || k == Kind::UNION;
}

uint64_t description_cost(const std::vector<ShapeDef>& shapes, uint16_t root, uint64_t budget) {
    std::vector<uint8_t> seen(shapes.size(), 0);
    std::vector<uint16_t> queue;
    seen[root - 1u] = 1;
    queue.push_back(root);
    uint64_t cost = 0;
    for (size_t idx = 0; idx < queue.size(); ++idx) {
        const ShapeDef& s = shapes[queue[idx] - 1u];
        cost += 32ULL + uint64_t(s.name.size()) * 4ULL;
        if (cost > budget) return budget + 1ULL;
        for (const auto& f : s.fields) {
            cost += 16ULL + uint64_t(f.name.size()) * 4ULL;
            if (cost > budget) return budget + 1ULL;
            if (field_uses_shape(f) && f.aux >= 1u && f.aux <= shapes.size() && !seen[f.aux - 1u]) {
                seen[f.aux - 1u] = 1;
                queue.push_back(f.aux);
            }
        }
    }
    return cost;
}

bool fingerprints_match(const std::vector<ShapeDef>& shapes) {
    constexpr uint64_t kBudget = 32ULL * 1024ULL * 1024ULL;
    uint64_t remaining = kBudget;
    for (size_t i = 0; i < shapes.size(); ++i) {
        uint16_t sid = static_cast<uint16_t>(i + 1u);
        uint64_t cost = description_cost(shapes, sid, remaining);
        if (cost > remaining) return false;
        remaining -= cost;
        if (shapes[i].fingerprint != compute_shape_fingerprint(shapes, sid)) return false;
    }
    return true;
}

bool collect_padding(std::vector<Span>& fields, uint32_t row_size, std::vector<Span>& gaps) {
    std::sort(fields.begin(), fields.end(), [](Span a, Span b) { return a.start < b.start; });
    uint32_t end = 0;
    for (const auto span : fields) {
        if (span.start < end) return false;
        if (span.start > end) gaps.push_back({end, span.start});
        end = span.end;
    }
    if (end < row_size) gaps.push_back({end, row_size});
    return true;
}

} // namespace

bool parse_shapes(const uint8_t* image, size_t len, std::vector<ShapeDef>& out_shapes, Error& err) {
    if (!image || len < spec::HDR_SIZE_BYTES) {
        err = make_err(Status::ERR_BAD_LENGTH, 0, "Null image or buffer shorter than 64-byte header");
        return false;
    }
    if (len > spec::MAX_IMAGE_BYTES) {
        err = make_err(Status::ERR_BAD_LENGTH, spec::HDR_OFF_IMAGE_LENGTH, "Image exceeds format limit");
        return false;
    }
    OwnershipBitmap owned(len);
    owned.claim(0, spec::HDR_SIZE_BYTES);
    return parse_owned_shapes(image, len, out_shapes, err, owned);
}

Error verify_block(
    const uint8_t* image,
    size_t len,
    const Limits& limits,
    bool require_digest,
    bool verify_fingerprints
) {
    if (!image || len < spec::HDR_SIZE_BYTES) {
        return make_err(Status::ERR_BAD_LENGTH, 0, "Buffer shorter than 64-byte header");
    }
    if (std::memcmp(image + spec::HDR_OFF_MAGIC, spec::MAGIC_ASCII, 8) != 0) {
        return make_err(Status::ERR_BAD_MAGIC, 0, "Magic is not RKSTRUCT");
    }
    uint16_t major = load_u16(image + spec::HDR_OFF_MAJOR);
    const auto minor = load_u16(image + spec::HDR_OFF_MINOR);
    if (major != spec::MAJOR_VERSION || minor > spec::MINOR_VERSION || minor + 1 < spec::MINOR_VERSION) {
        return make_err(Status::ERR_UNSUPPORTED_VERSION, spec::HDR_OFF_MAJOR, "Unsupported major version");
    }
    uint32_t features = load_u32(image + spec::HDR_OFF_FEATURES);
    if ((features & ~available_features(minor)) != 0u) {
        return make_err(Status::ERR_UNKNOWN_FEATURE, spec::HDR_OFF_FEATURES, "Unknown feature bit in header");
    }
    uint64_t img_len = load_u64(image + spec::HDR_OFF_IMAGE_LENGTH);
    if (img_len < spec::HDR_SIZE_BYTES || (img_len & 7ULL) != 0ULL ||
        img_len > len || img_len > limits.max_bytes || img_len > spec::MAX_IMAGE_BYTES) {
        return make_err(Status::ERR_BAD_LENGTH, spec::HDR_OFF_IMAGE_LENGTH, "Invalid image_length");
    }
    if (verify_fingerprints && img_len != len) {
        return make_err(Status::ERR_BAD_LENGTH, spec::HDR_OFF_IMAGE_LENGTH, "Trailing bytes after image_length");
    }
    if ((features & spec::FEAT_CANONICAL_DIGEST) == 0u) {
        if (require_digest) {
            return make_err(Status::ERR_DIGEST_MISMATCH, spec::HDR_OFF_DIGEST, "Canonical digest required");
        }
        if (!bytes_all_zero(image + spec::HDR_OFF_DIGEST, 16)) {
            return make_err(Status::ERR_NONZERO_RESERVED, spec::HDR_OFF_DIGEST, "Reserved header bytes non-zero");
        }
    } else {
        auto expected = compute_block_digest128(image, static_cast<size_t>(img_len));
        if (std::memcmp(image + spec::HDR_OFF_DIGEST, expected.data(), 16) != 0) {
            return make_err(Status::ERR_DIGEST_MISMATCH, spec::HDR_OFF_DIGEST, "Rev 4 128-bit canonical digest mismatch");
        }
    }

    uint32_t shape_count = load_u32(image + spec::HDR_OFF_SHAPE_COUNT);
    if (shape_count > limits.max_shapes || shape_count > spec::MAX_SHAPES) {
        return make_err(Status::ERR_BAD_SHAPE_TABLE, spec::HDR_OFF_SHAPE_COUNT, "Shape count exceeds caller limit");
    }

    VerifyCtx ctx(image, img_len, features, limits);
    ctx.owned.claim(0, spec::HDR_SIZE_BYTES);

    if (!parse_owned_shapes(image, static_cast<size_t>(img_len), ctx.shapes, ctx.err, ctx.owned)) return ctx.err;
    ctx.padding.resize(ctx.shapes.size());

    for (uint32_t i = 0; i < ctx.shapes.size(); ++i) {
        const ShapeDef& s = ctx.shapes[i];
        if ((s.flags & spec::SFLAG_UNION) != 0u) {
            if (s.row_size != 8u || s.alignment != 4u || s.optional_count != 0u || s.fields.empty()) {
                return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "Malformed union shape");
            }
            for (const auto& f : s.fields) {
                if (f.kind != Kind::REF || f.elem_kind != Kind::NONE || f.offset != 0u || f.presence != 0u ||
                    f.aux == 0u || f.aux > ctx.shapes.size() ||
                    (ctx.shapes[f.aux - 1].flags & spec::SFLAG_UNION) != 0u) {
                    return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "Malformed union arm");
                }
            }
            continue;
        }
        std::vector<Span> spans;
        spans.reserve(s.fields.size() + 1);
        uint32_t pres_bytes = (s.optional_count + 7u) / 8u;
        if (pres_bytes > 0) {
            if (uint64_t(s.presence_offset) + pres_bytes > s.row_size) {
                return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "Presence bytes outside row");
            }
            spans.push_back({s.presence_offset, s.presence_offset + pres_bytes});
        }
        std::vector<uint8_t> opt_seen(s.optional_count, 0);
        uint32_t opt_found = 0;
        for (const auto& f : s.fields) {
            if (f.kind == Kind::NONE) {
                return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "Null kind in field");
            }
            if ((f.kind == Kind::ARRAY || f.kind == Kind::MAP) && !valid_array_or_map_elem(f.elem_kind)) {
                return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "Invalid elem kind");
            }
            if ((f.kind == Kind::STRUCT || f.kind == Kind::REF) &&
                (f.aux == 0 || f.aux > ctx.shapes.size() ||
                 (ctx.shapes[f.aux - 1].flags & spec::SFLAG_UNION) != 0u)) {
                return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "Bad field shape id");
            }
            if (f.kind == Kind::UNION &&
                (f.aux == 0 || f.aux > ctx.shapes.size() || (ctx.shapes[f.aux - 1].flags & spec::SFLAG_UNION) == 0u)) {
                return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "Bad union field shape id");
            }
            if ((f.kind == Kind::ARRAY || f.kind == Kind::MAP) &&
                (f.elem_kind == Kind::STRUCT || f.elem_kind == Kind::REF) &&
                (f.aux == 0 || f.aux > ctx.shapes.size() ||
                 (ctx.shapes[f.aux - 1].flags & spec::SFLAG_UNION) != 0u)) {
                return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "Bad elem shape id");
            }
            if ((f.kind == Kind::ARRAY || f.kind == Kind::MAP) && f.elem_kind == Kind::UNION &&
                (f.aux == 0 || f.aux > ctx.shapes.size() || (ctx.shapes[f.aux - 1].flags & spec::SFLAG_UNION) == 0u)) {
                return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "Bad union elem shape id");
            }
            uint32_t fs = 0, fa = 0;
            if (!slot_size_align(f.kind, f.elem_kind, f.aux, ctx.shapes, fs, fa)) {
                return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "Invalid field layout");
            }
            if (fa > s.alignment || (f.offset % fa) != 0 || uint64_t(f.offset) + fs > s.row_size) {
                return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "Field misaligned or exceeds row_size");
            }
            spans.push_back({f.offset, f.offset + fs});
            uint16_t opt1 = f.presence & 0x7FFFu;
            if (opt1 > 0) {
                if (opt1 > s.optional_count || opt_seen[opt1 - 1]) {
                    return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "Invalid or duplicate optional bit index");
                }
                opt_seen[opt1 - 1] = 1;
                ++opt_found;
            }
        }
        if (opt_found != s.optional_count) {
            return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "optional_count does not match field entries");
        }
        if (!collect_padding(spans, s.row_size, ctx.padding[i])) {
            return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "Overlapping fields or presence bytes");
        }
    }
    if (!valid_by_value_depth(ctx.shapes, ctx.limits.max_depth)) {
        return make_err(Status::ERR_SHAPE_CYCLE, spec::HDR_OFF_SHAPE_TABLE_REF, "Cyclic or excessively deep by-value shape");
    }
    if (!fingerprints_match(ctx.shapes)) {
        return make_err(Status::ERR_INVALID_SHAPE, spec::HDR_OFF_SHAPE_TABLE_REF, "Canonical shape fingerprint mismatch");
    }

    if (!ctx.verify_any(spec::HDR_OFF_ROOT_ANY, 0)) return ctx.err;
    return {};
}

bool WireProfile::accepts(const uint8_t* image, size_t len, const Limits& limits) const {
    return image && len >= spec::HDR_SIZE_BYTES &&
           load_u16(image + spec::HDR_OFF_MINOR) == minor &&
           load_u32(image + spec::HDR_OFF_FEATURES) == features &&
           verify_block(image, len, limits, (features & spec::FEAT_CANONICAL_DIGEST) != 0, true).ok();
}

Error verify_external_block(const uint8_t* image, size_t len, const Limits& limits) {
    return verify_block(image, len, limits, /*require_digest=*/true, /*verify_fingerprints=*/true);
}

} // namespace reaktor::struct_v4
