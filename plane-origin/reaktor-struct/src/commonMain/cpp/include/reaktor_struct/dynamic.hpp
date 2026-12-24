#pragma once

#include "reaktor_struct/builder.hpp"
#include "reaktor_struct/memory.hpp"
#include "reaktor_struct/schema.hpp"
#include "reaktor_struct/verify.hpp"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <optional>
#include <span>
#include <sstream>
#include <string>
#include <string_view>
#include <vector>

namespace reaktor::struct_v4 {

class Struct;

/**
 * Zero-copy, schema-less handle into any verified Rev 4 `RKSTRUCT` block.
 *
 * Uses the block's embedded ShapeTable (sorted by unsigned UTF-8 field names) for O(log F)
 * binary-search field lookup without needing compiled C++ structs or external schemas.
 */
class Value {
public:
    enum class Tag : uint8_t { Null, Scalar, Str, Bytes, Row, Array, Map };

    Value() noexcept = default;

    bool is_null() const noexcept { return tag_ == Tag::Null; }
    Tag tag() const noexcept { return tag_; }
    Kind kind() const noexcept { return kind_; }

    std::string_view shape_name() const noexcept;
    uint64_t shape_fingerprint() const noexcept;
    size_t size() const noexcept;
    std::vector<std::string_view> keys() const;

    bool has(std::string_view field_name) const noexcept;
    Value operator[](std::string_view field_name) const noexcept;
    Value operator[](size_t index) const noexcept;

    std::optional<bool> as_bool() const noexcept;
    std::optional<int64_t> as_i64() const noexcept;
    std::optional<uint64_t> as_u64() const noexcept;
    std::optional<double> as_f64() const noexcept;
    std::optional<std::string_view> as_str() const noexcept;
    std::optional<std::span<const uint8_t>> as_bytes() const noexcept;

    std::string to_json() const;

private:
    friend class Struct;

    const Struct* doc_ = nullptr;
    Tag tag_ = Tag::Null;
    Kind kind_ = Kind::NONE;
    Kind elem_kind_ = Kind::NONE;
    uint16_t shape_id_ = 0;
    uint64_t offset_ = 0;
    uint32_t count_or_len_ = 0;
    bool is_any_str_ = false;

    void append_json(std::string& out) const;
};

class Struct {
public:
    static std::optional<Struct> open(
        const uint8_t* data,
        size_t len,
        bool verify = true,
        Error* out_err = nullptr
    ) {
        if (verify) {
            Error err = verify_block(data, len);
            if (!err.ok()) {
                if (out_err) *out_err = std::move(err);
                return std::nullopt;
            }
        }
        std::vector<ShapeDef> shapes;
        Error perr;
        if (!parse_shapes(data, len, shapes, perr)) {
            if (out_err) *out_err = std::move(perr);
            return std::nullopt;
        }
        Struct ds;
        ds.owned_.assign(data, data + len);
        ds.data_ = ds.owned_.data();
        ds.len_ = ds.owned_.size();
        ds.shapes_ = std::move(shapes);
        ds.features_ = load_u32(ds.data_ + spec::HDR_OFF_FEATURES);
        return ds;
    }

    static std::optional<Struct> open(
        std::span<const uint8_t> bytes,
        bool verify = true,
        Error* out_err = nullptr
    ) {
        return open(bytes.data(), bytes.size(), verify, out_err);
    }

    Struct() = default;
    Struct(const Struct& other)
        : owned_(other.owned_), data_(owned_.data()), len_(owned_.size()),
          shapes_(other.shapes_), features_(other.features_) {}
    Struct& operator=(const Struct& other) {
        if (this != &other) {
            owned_ = other.owned_;
            data_ = owned_.data();
            len_ = owned_.size();
            shapes_ = other.shapes_;
            features_ = other.features_;
        }
        return *this;
    }
    Struct(Struct&& other) noexcept
        : owned_(std::move(other.owned_)), data_(owned_.data()), len_(owned_.size()),
          shapes_(std::move(other.shapes_)), features_(other.features_) {
        other.data_ = nullptr;
        other.len_ = 0;
    }
    Struct& operator=(Struct&& other) noexcept {
        if (this != &other) {
            owned_ = std::move(other.owned_);
            data_ = owned_.data();
            len_ = owned_.size();
            shapes_ = std::move(other.shapes_);
            features_ = other.features_;
            other.data_ = nullptr;
            other.len_ = 0;
        }
        return *this;
    }

    const uint8_t* data() const noexcept { return data_; }
    size_t size() const noexcept { return len_; }
    uint32_t features() const noexcept { return features_; }
    const std::vector<ShapeDef>& shapes() const noexcept { return shapes_; }

    Value root() const noexcept { return decode_any_slot(spec::HDR_OFF_ROOT_ANY); }
    Value operator[](std::string_view field_name) const noexcept { return root()[field_name]; }
    Value operator[](size_t index) const noexcept { return root()[index]; }
    std::string to_json() const { return root().to_json(); }

    Value decode_any_slot(uint64_t off) const noexcept {
        Kind k = static_cast<Kind>(data_[off]);
        Kind ek = static_cast<Kind>(data_[off + 1]);
        uint16_t sid = load_u16(data_ + off + 2);
        uint32_t alen = load_u32(data_ + off + 4);
        Value v;
        v.doc_ = this;
        v.kind_ = k;
        if (k == Kind::NONE) return Value{};
        if (spec::kind_is_scalar(k)) {
            v.tag_ = Value::Tag::Scalar;
            v.offset_ = off + 8;
            return v;
        }
        if (k == Kind::STR) {
            v.tag_ = Value::Tag::Str;
            v.offset_ = off;
            v.count_or_len_ = alen;
            v.is_any_str_ = true;
            return v;
        }
        if (k == Kind::BYTES) {
            v.tag_ = Value::Tag::Bytes;
            v.offset_ = off;
            v.count_or_len_ = alen;
            v.is_any_str_ = true;
            return v;
        }
        if (k == Kind::REF) {
            uint32_t ref = load_u32(data_ + off + 8);
            if (ref == 0) return Value{};
            v.tag_ = Value::Tag::Row;
            v.kind_ = Kind::STRUCT;
            v.shape_id_ = sid;
            v.offset_ = uint64_t(ref) * 8ULL;
            return v;
        }
        if (k == Kind::UNION) {
            uint32_t tag = load_u32(data_ + off + 8);
            uint32_t ref = load_u32(data_ + off + 12);
            if (tag == 0 || ref == 0 || sid == 0 || sid > shapes_.size()) return Value{};
            const auto& u = shapes_[sid - 1];
            if (tag > u.fields.size()) return Value{};
            v.tag_ = Value::Tag::Row;
            v.kind_ = Kind::STRUCT;
            v.shape_id_ = u.fields[tag - 1].aux;
            v.offset_ = uint64_t(ref) * 8ULL;
            return v;
        }
        if (k == Kind::ARRAY) {
            uint32_t ref = load_u32(data_ + off + 8);
            if (ref == 0) return Value{};
            uint64_t e0 = uint64_t(ref) * 8ULL;
            v.tag_ = Value::Tag::Array;
            v.elem_kind_ = ek;
            v.shape_id_ = sid;
            v.offset_ = e0;
            v.count_or_len_ = load_u32(data_ + e0 - spec::ARR_SIZE_BYTES);
            return v;
        }
        if (k == Kind::MAP) {
            uint32_t ref = load_u32(data_ + off + 8);
            if (ref == 0) return Value{};
            uint64_t e0 = uint64_t(ref) * 8ULL;
            v.tag_ = Value::Tag::Map;
            v.elem_kind_ = ek;
            v.shape_id_ = sid;
            v.offset_ = e0;
            v.count_or_len_ = load_u32(data_ + e0 - spec::ARR_SIZE_BYTES);
            return v;
        }
        return Value{};
    }

    Value decode_slot(Kind k, Kind ek, uint16_t aux, uint64_t slot_off) const noexcept {
        Value v;
        v.doc_ = this;
        v.kind_ = k;
        if (k == Kind::NONE) return Value{};
        if (spec::kind_is_scalar(k)) {
            v.tag_ = Value::Tag::Scalar;
            v.offset_ = slot_off;
            return v;
        }
        if (k == Kind::STR) {
            v.tag_ = Value::Tag::Str;
            v.offset_ = slot_off;
            return v;
        }
        if (k == Kind::BYTES) {
            v.tag_ = Value::Tag::Bytes;
            v.offset_ = slot_off;
            return v;
        }
        if (k == Kind::STRUCT) {
            v.tag_ = Value::Tag::Row;
            v.shape_id_ = aux;
            v.offset_ = slot_off;
            return v;
        }
        if (k == Kind::REF) {
            uint32_t ref = load_u32(data_ + slot_off);
            if (ref == 0) return Value{};
            v.tag_ = Value::Tag::Row;
            v.kind_ = Kind::STRUCT;
            v.shape_id_ = aux;
            v.offset_ = uint64_t(ref) * 8ULL;
            return v;
        }
        if (k == Kind::ARRAY) {
            uint32_t ref = load_u32(data_ + slot_off);
            if (ref == 0) return Value{};
            uint64_t e0 = uint64_t(ref) * 8ULL;
            v.tag_ = Value::Tag::Array;
            v.elem_kind_ = ek;
            v.shape_id_ = aux;
            v.offset_ = e0;
            v.count_or_len_ = load_u32(data_ + e0 - spec::ARR_SIZE_BYTES);
            return v;
        }
        if (k == Kind::FIXED_ARRAY) {
            v.tag_ = Value::Tag::Array;
            v.elem_kind_ = ek;
            v.shape_id_ = 0;
            v.offset_ = slot_off;
            v.count_or_len_ = aux;
            return v;
        }
        if (k == Kind::MAP) {
            uint32_t ref = load_u32(data_ + slot_off);
            if (ref == 0) return Value{};
            uint64_t e0 = uint64_t(ref) * 8ULL;
            v.tag_ = Value::Tag::Map;
            v.elem_kind_ = ek;
            v.shape_id_ = aux;
            v.offset_ = e0;
            v.count_or_len_ = load_u32(data_ + e0 - spec::ARR_SIZE_BYTES);
            return v;
        }
        if (k == Kind::ANY) return decode_any_slot(slot_off);
        if (k == Kind::UNION) {
            uint32_t tag = load_u32(data_ + slot_off);
            uint32_t ref = load_u32(data_ + slot_off + 4);
            if (tag == 0 || ref == 0 || aux == 0 || aux > shapes_.size()) return Value{};
            const auto& u = shapes_[aux - 1];
            if (tag > u.fields.size()) return Value{};
            v.tag_ = Value::Tag::Row;
            v.kind_ = Kind::STRUCT;
            v.shape_id_ = u.fields[tag - 1].aux;
            v.offset_ = uint64_t(ref) * 8ULL;
            return v;
        }
        return Value{};
    }

private:
    std::vector<uint8_t> owned_;
    const uint8_t* data_ = nullptr;
    size_t len_ = 0;
    std::vector<ShapeDef> shapes_;
    uint32_t features_ = 0;
};

namespace detail {
inline void append_json_escaped(std::string& out, std::string_view s) {
    out.push_back('"');
    for (unsigned char c : s) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out.push_back(static_cast<char>(c));
                }
        }
    }
    out.push_back('"');
}

inline const FieldDef* find_field_sorted(const ShapeDef& s, std::string_view name) noexcept {
    auto it = std::lower_bound(s.fields.begin(), s.fields.end(), name,
        [](const FieldDef& f, std::string_view key) { return f.name < key; });
    if (it != s.fields.end() && it->name == name) return &(*it);
    return nullptr;
}

inline bool is_field_present(const uint8_t* data, uint64_t row_off, const ShapeDef& s, const FieldDef& f) noexcept {
    uint16_t opt1 = f.presence & 0x7FFFu;
    if (opt1 == 0) return true;
    uint16_t bit = static_cast<uint16_t>(opt1 - 1u);
    uint8_t b = data[row_off + s.presence_offset + (bit >> 3)];
    return ((b >> (bit & 7u)) & 1u) != 0u;
}
} // namespace detail

inline std::string_view Value::shape_name() const noexcept {
    if (tag_ != Tag::Row || !doc_ || shape_id_ == 0 || shape_id_ > doc_->shapes().size()) return {};
    return doc_->shapes()[shape_id_ - 1].name;
}

inline uint64_t Value::shape_fingerprint() const noexcept {
    if (tag_ != Tag::Row || !doc_ || shape_id_ == 0 || shape_id_ > doc_->shapes().size()) return 0;
    return doc_->shapes()[shape_id_ - 1].fingerprint;
}

inline size_t Value::size() const noexcept {
    if (!doc_) return 0;
    if (tag_ == Tag::Array || tag_ == Tag::Map) return count_or_len_;
    if (tag_ == Tag::Row && shape_id_ >= 1 && shape_id_ <= doc_->shapes().size()) {
        return doc_->shapes()[shape_id_ - 1].fields.size();
    }
    return 0;
}

inline std::vector<std::string_view> Value::keys() const {
    std::vector<std::string_view> out;
    if (!doc_) return out;
    if (tag_ == Tag::Row && shape_id_ >= 1 && shape_id_ <= doc_->shapes().size()) {
        const auto& s = doc_->shapes()[shape_id_ - 1];
        out.reserve(s.fields.size());
        for (const auto& f : s.fields) out.push_back(f.name);
    } else if (tag_ == Tag::Map) {
        uint32_t vo = 0, es = 0, ea = 0;
        if (map_entry_layout(elem_kind_, shape_id_, doc_->shapes(), vo, es, ea)) {
            out.reserve(count_or_len_);
            for (uint32_t i = 0; i < count_or_len_; ++i) {
                out.push_back(read_str16(doc_->data(), offset_ + uint64_t(i) * es));
            }
        }
    }
    return out;
}

inline bool Value::has(std::string_view field_name) const noexcept {
    if (!doc_) return false;
    if (tag_ == Tag::Row && shape_id_ >= 1 && shape_id_ <= doc_->shapes().size()) {
        const auto& s = doc_->shapes()[shape_id_ - 1];
        const FieldDef* f = detail::find_field_sorted(s, field_name);
        return f != nullptr && detail::is_field_present(doc_->data(), offset_, s, *f);
    }
    if (tag_ == Tag::Map) {
        uint32_t vo = 0, es = 0, ea = 0;
        if (!map_entry_layout(elem_kind_, shape_id_, doc_->shapes(), vo, es, ea)) return false;
        for (uint32_t i = 0; i < count_or_len_; ++i) {
            if (read_str16(doc_->data(), offset_ + uint64_t(i) * es) == field_name) return true;
        }
    }
    return false;
}

inline Value Value::operator[](std::string_view field_name) const noexcept {
    if (!doc_) return {};
    if (tag_ == Tag::Row && shape_id_ >= 1 && shape_id_ <= doc_->shapes().size()) {
        const auto& s = doc_->shapes()[shape_id_ - 1];
        const FieldDef* f = detail::find_field_sorted(s, field_name);
        if (!f || !detail::is_field_present(doc_->data(), offset_, s, *f)) return {};
        return doc_->decode_slot(f->kind, f->elem_kind, f->aux, offset_ + f->offset);
    }
    if (tag_ == Tag::Map) {
        uint32_t vo = 0, es = 0, ea = 0;
        if (!map_entry_layout(elem_kind_, shape_id_, doc_->shapes(), vo, es, ea)) return {};
        for (uint32_t i = 0; i < count_or_len_; ++i) {
            uint64_t eoff = offset_ + uint64_t(i) * es;
            if (read_str16(doc_->data(), eoff) == field_name) {
                return doc_->decode_slot(elem_kind_, Kind::NONE, shape_id_, eoff + vo);
            }
        }
    }
    return {};
}

inline Value Value::operator[](size_t index) const noexcept {
    if (!doc_ || tag_ != Tag::Array || index >= count_or_len_) return {};
    uint32_t es = 0, ea = 0;
    if (!slot_size_align(elem_kind_, Kind::NONE, shape_id_, doc_->shapes(), es, ea)) return {};
    return doc_->decode_slot(elem_kind_, Kind::NONE, shape_id_, offset_ + uint64_t(index) * es);
}

inline std::optional<bool> Value::as_bool() const noexcept {
    if (!doc_ || tag_ != Tag::Scalar || kind_ != Kind::BOOL) return std::nullopt;
    return doc_->data()[offset_] != 0;
}

inline std::optional<int64_t> Value::as_i64() const noexcept {
    if (!doc_ || tag_ != Tag::Scalar) return std::nullopt;
    const uint8_t* p = doc_->data() + offset_;
    switch (kind_) {
        case Kind::I8:  return static_cast<int8_t>(*p);
        case Kind::U8:  return static_cast<int64_t>(*p);
        case Kind::I16: return static_cast<int16_t>(load_u16(p));
        case Kind::U16: return static_cast<int64_t>(load_u16(p));
        case Kind::I32: return static_cast<int64_t>(load_i32(p));
        case Kind::U32: return static_cast<int64_t>(load_u32(p));
        case Kind::I64: return load_i64(p);
        case Kind::U64: return static_cast<int64_t>(load_u64(p));
        default: return std::nullopt;
    }
}

inline std::optional<uint64_t> Value::as_u64() const noexcept {
    if (!doc_ || tag_ != Tag::Scalar) return std::nullopt;
    const uint8_t* p = doc_->data() + offset_;
    switch (kind_) {
        case Kind::U8:  return *p;
        case Kind::U16: return load_u16(p);
        case Kind::U32: return load_u32(p);
        case Kind::U64: return load_u64(p);
        default: {
            auto v = as_i64();
            return v ? std::optional<uint64_t>(static_cast<uint64_t>(*v)) : std::nullopt;
        }
    }
}

inline std::optional<double> Value::as_f64() const noexcept {
    if (!doc_ || tag_ != Tag::Scalar) return std::nullopt;
    const uint8_t* p = doc_->data() + offset_;
    if (kind_ == Kind::F32) return static_cast<double>(load_f32(p));
    if (kind_ == Kind::F64) return load_f64(p);
    auto i = as_i64();
    return i ? std::optional<double>(static_cast<double>(*i)) : std::nullopt;
}

inline std::optional<std::string_view> Value::as_str() const noexcept {
    if (!doc_ || tag_ != Tag::Str) return std::nullopt;
    if (!is_any_str_) return read_str16(doc_->data(), offset_);
    if (count_or_len_ <= spec::ANY_STR_INLINE_MAX) {
        return std::string_view(reinterpret_cast<const char*>(doc_->data() + offset_ + 8), count_or_len_);
    }
    uint64_t at = uint64_t(load_u32(doc_->data() + offset_ + 12)) * 8ULL;
    return std::string_view(reinterpret_cast<const char*>(doc_->data() + at), count_or_len_);
}

inline std::optional<std::span<const uint8_t>> Value::as_bytes() const noexcept {
    if (!doc_ || tag_ != Tag::Bytes) return std::nullopt;
    if (!is_any_str_) {
        uint32_t n = load_u32(doc_->data() + offset_);
        if (n <= spec::STR_INLINE_MAX) return std::span<const uint8_t>(doc_->data() + offset_ + 4, n);
        uint64_t at = uint64_t(load_u32(doc_->data() + offset_ + 12)) * 8ULL;
        return std::span<const uint8_t>(doc_->data() + at, n);
    }
    if (count_or_len_ <= spec::ANY_STR_INLINE_MAX) {
        return std::span<const uint8_t>(doc_->data() + offset_ + 8, count_or_len_);
    }
    uint64_t at = uint64_t(load_u32(doc_->data() + offset_ + 12)) * 8ULL;
    return std::span<const uint8_t>(doc_->data() + at, count_or_len_);
}

inline std::string Value::to_json() const {
    std::string out;
    append_json(out);
    return out;
}

inline void Value::append_json(std::string& out) const {
    switch (tag_) {
        case Tag::Null: out += "null"; return;
        case Tag::Scalar: {
            if (kind_ == Kind::BOOL) { out += (*as_bool() ? "true" : "false"); return; }
            if (kind_ == Kind::F32 || kind_ == Kind::F64) {
                std::ostringstream oss;
                oss << *as_f64();
                out += oss.str();
                return;
            }
            if (kind_ == Kind::U64) { out += std::to_string(*as_u64()); return; }
            out += std::to_string(*as_i64());
            return;
        }
        case Tag::Str: detail::append_json_escaped(out, *as_str()); return;
        case Tag::Bytes: {
            auto sp = *as_bytes();
            out.push_back('[');
            for (size_t i = 0; i < sp.size(); ++i) {
                if (i > 0) out.push_back(',');
                out += std::to_string(sp[i]);
            }
            out.push_back(']');
            return;
        }
        case Tag::Row: {
            const auto& s = doc_->shapes()[shape_id_ - 1];
            out.push_back('{');
            for (size_t i = 0; i < s.fields.size(); ++i) {
                if (i > 0) out.push_back(',');
                detail::append_json_escaped(out, s.fields[i].name);
                out.push_back(':');
                if (!detail::is_field_present(doc_->data(), offset_, s, s.fields[i])) {
                    out += "null";
                } else {
                    doc_->decode_slot(s.fields[i].kind, s.fields[i].elem_kind, s.fields[i].aux, offset_ + s.fields[i].offset)
                        .append_json(out);
                }
            }
            out.push_back('}');
            return;
        }
        case Tag::Array: {
            out.push_back('[');
            for (size_t i = 0; i < count_or_len_; ++i) {
                if (i > 0) out.push_back(',');
                (*this)[i].append_json(out);
            }
            out.push_back(']');
            return;
        }
        case Tag::Map: {
            uint32_t vo = 0, es = 0, ea = 0;
            map_entry_layout(elem_kind_, shape_id_, doc_->shapes(), vo, es, ea);
            out.push_back('{');
            for (uint32_t i = 0; i < count_or_len_; ++i) {
                if (i > 0) out.push_back(',');
                uint64_t eoff = offset_ + uint64_t(i) * es;
                detail::append_json_escaped(out, read_str16(doc_->data(), eoff));
                out.push_back(':');
                doc_->decode_slot(elem_kind_, Kind::NONE, shape_id_, eoff + vo).append_json(out);
            }
            out.push_back('}');
            return;
        }
    }
}

/// Consolidated schema-less open entry points (mirrors Kotlin/TS `Struct.open(bytes)`).
inline std::optional<Struct> open(
    const uint8_t* data,
    size_t len,
    bool verify = true,
    Error* out_err = nullptr
) {
    return Struct::open(data, len, verify, out_err);
}

inline std::optional<Struct> open(
    std::span<const uint8_t> bytes,
    bool verify = true,
    Error* out_err = nullptr
) {
    return Struct::open(bytes, verify, out_err);
}

inline std::vector<uint8_t> encode(const Struct& dyn) {
    return std::vector<uint8_t>(dyn.data(), dyn.data() + dyn.size());
}

} // namespace reaktor::struct_v4
