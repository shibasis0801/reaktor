#pragma once

#include "reaktor_struct/builder.hpp"
#include "reaktor_struct/dynamic.hpp"
#include "reaktor_struct/evolution.hpp"
#include "reaktor_struct/memory.hpp"
#include "reaktor_struct/schema.hpp"
#include "reaktor_struct/verify.hpp"

#include <algorithm>
#include <array>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <map>
#include <memory>
#include <optional>
#include <span>
#include <stdexcept>
#include <string>
#include <string_view>
#include <type_traits>
#include <unordered_map>
#include <unordered_set>
#include <variant>
#include <vector>

#if defined(__cpp_impl_reflection) && __cpp_impl_reflection >= 202506L
#include <meta>
#define REAKTOR_HAS_P2996_REFLECTION 1
#elif defined(__cpp_reflection) && __has_include(<meta>)
#include <meta>
#define REAKTOR_HAS_P2996_REFLECTION 1
#else
#define REAKTOR_HAS_P2996_REFLECTION 0
#endif

namespace reaktor::struct_v4 {

#if REAKTOR_HAS_P2996_REFLECTION

namespace reflect_detail {

template <typename T> struct is_optional : std::false_type {};
template <typename T> struct is_optional<std::optional<T>> : std::true_type { using value_type = T; };

template <typename T> struct is_smart_ptr : std::false_type {};
template <typename T> struct is_smart_ptr<std::unique_ptr<T>> : std::true_type {
    using value_type = T;
    static constexpr bool is_shared = false;
};
template <typename T> struct is_smart_ptr<std::shared_ptr<T>> : std::true_type {
    using value_type = T;
    static constexpr bool is_shared = true;
};

template <typename T>
constexpr bool is_nullable_wrapper_v = is_optional<std::remove_cvref_t<T>>::value || is_smart_ptr<std::remove_cvref_t<T>>::value;

template <typename T> struct unwrap_nullable { using type = std::remove_cvref_t<T>; };
template <typename T> struct unwrap_nullable<std::optional<T>> { using type = std::remove_cvref_t<T>; };
template <typename T> struct unwrap_nullable<std::unique_ptr<T>> { using type = std::remove_cvref_t<T>; };
template <typename T> struct unwrap_nullable<std::shared_ptr<T>> { using type = std::remove_cvref_t<T>; };

template <typename T> struct is_vector : std::false_type {};
template <typename T, typename A> struct is_vector<std::vector<T, A>> : std::true_type { using value_type = T; };

template <typename T> struct is_std_array : std::false_type {};
template <typename T, size_t N> struct is_std_array<std::array<T, N>> : std::true_type {
    using value_type = T;
    static constexpr size_t extent = N;
};

template <typename T> struct is_string_map : std::false_type {};
template <typename V, typename C, typename A>
struct is_string_map<std::map<std::string, V, C, A>> : std::true_type { using value_type = V; };
template <typename V, typename H, typename E, typename A>
struct is_string_map<std::unordered_map<std::string, V, H, E, A>> : std::true_type { using value_type = V; };

template <typename T> struct is_generic_map : std::false_type {};
template <typename K, typename V, typename C, typename A>
struct is_generic_map<std::map<K, V, C, A>> : std::bool_constant<!std::is_same_v<std::remove_cvref_t<K>, std::string>> {
    using key_type = K;
    using value_type = V;
};
template <typename K, typename V, typename H, typename E, typename A>
struct is_generic_map<std::unordered_map<K, V, H, E, A>> : std::bool_constant<!std::is_same_v<std::remove_cvref_t<K>, std::string>> {
    using key_type = K;
    using value_type = V;
};

template <typename T> struct is_variant : std::false_type {};
template <typename... Ts> struct is_variant<std::variant<Ts...>> : std::true_type {
    static constexpr size_t size = sizeof...(Ts);
};

template <typename T>
constexpr bool is_duration_v = std::is_same_v<std::remove_cvref_t<T>, std::chrono::nanoseconds>;

template <typename T>
constexpr bool is_embedded_struct_v = std::is_same_v<std::remove_cvref_t<T>, Struct>;

template <typename T>
constexpr bool is_bytes_v = std::is_same_v<std::remove_cvref_t<T>, std::vector<uint8_t>>;

template <typename T>
constexpr bool is_string_v =
    std::is_same_v<std::remove_cvref_t<T>, std::string> ||
    std::is_same_v<std::remove_cvref_t<T>, std::string_view>;

template <typename T>
constexpr bool is_reflected_struct_v =
    std::is_class_v<std::remove_cvref_t<T>> &&
    !is_embedded_struct_v<T> &&
    !is_duration_v<T> &&
    !is_string_v<T> &&
    !is_bytes_v<T> &&
    !is_optional<std::remove_cvref_t<T>>::value &&
    !is_smart_ptr<std::remove_cvref_t<T>>::value &&
    !is_vector<std::remove_cvref_t<T>>::value &&
    !is_std_array<std::remove_cvref_t<T>>::value &&
    !is_string_map<std::remove_cvref_t<T>>::value &&
    !is_generic_map<std::remove_cvref_t<T>>::value &&
    !is_variant<std::remove_cvref_t<T>>::value;

// Canonical cross-language type name (matches Kotlin K2 & TS @reaktor/compiler bit-for-bit)
template <typename Raw>
std::string canonical_type_name();

template <typename... Ts>
std::vector<std::string> sorted_variant_names_impl(std::variant<Ts...>*) {
    std::vector<std::string> names{canonical_type_name<Ts>()...};
    std::sort(names.begin(), names.end());
    return names;
}

template <typename Raw>
std::string canonical_type_name() {
    using T = std::remove_cvref_t<Raw>;
    if constexpr (std::is_same_v<T, bool>) return "Bool";
    else if constexpr (std::is_same_v<T, int8_t>) return "I8";
    else if constexpr (std::is_same_v<T, int16_t>) return "I16";
    else if constexpr (std::is_same_v<T, int32_t>) return "I32";
    else if constexpr (std::is_same_v<T, int64_t> || is_duration_v<T>) return "I64";
    else if constexpr (std::is_same_v<T, uint8_t>) return "U8";
    else if constexpr (std::is_same_v<T, uint16_t>) return "U16";
    else if constexpr (std::is_same_v<T, uint32_t>) return "U32";
    else if constexpr (std::is_same_v<T, uint64_t>) return "U64";
    else if constexpr (std::is_same_v<T, float>) return "F32";
    else if constexpr (std::is_same_v<T, double>) return "F64";
    else if constexpr (is_string_v<T>) return "Str";
    else if constexpr (is_bytes_v<T>) return "Bytes";
    else if constexpr (is_embedded_struct_v<T>) return "Struct";
    else if constexpr (is_variant<T>::value) {
        auto names = sorted_variant_names_impl(static_cast<T*>(nullptr));
        std::string out = "Union<";
        for (size_t i = 0; i < names.size(); ++i) {
            if (i > 0) out.push_back('|');
            out += names[i];
        }
        out.push_back('>');
        return out;
    } else if constexpr (is_generic_map<T>::value) {
        return "MapEntry_" + canonical_type_name<typename is_generic_map<T>::key_type>() + "_" +
               canonical_type_name<typename is_generic_map<T>::value_type>();
    } else if constexpr (std::meta::has_identifier(std::meta::dealias(std::meta::remove_cvref(^^Raw)))) {
        return std::string(std::meta::identifier_of(std::meta::dealias(std::meta::remove_cvref(^^Raw))));
    } else if constexpr (std::meta::has_template_arguments(std::meta::dealias(std::meta::remove_cvref(^^Raw)))) {
        constexpr auto r = std::meta::dealias(std::meta::remove_cvref(^^Raw));
        std::string out(std::meta::identifier_of(std::meta::template_of(r)));
        template for (constexpr auto arg : std::define_static_array(std::meta::template_arguments_of(r))) {
            if constexpr (std::meta::is_type(arg)) {
                using ArgT = typename[:arg:];
                out.push_back('_');
                out += canonical_type_name<ArgT>();
            }
        }
        return out;
    } else {
        return "Struct";
    }
}

struct RegState {
    std::unordered_map<std::string, uint16_t> by_name;
    std::unordered_set<std::string> visiting;
};

template <typename Raw>
Kind kind_of_non_opt(const RegState& st) noexcept {
    using T = std::remove_cvref_t<Raw>;
    if constexpr (std::is_same_v<T, bool>) return Kind::BOOL;
    else if constexpr (std::is_same_v<T, int8_t>) return Kind::I8;
    else if constexpr (std::is_same_v<T, int16_t>) return Kind::I16;
    else if constexpr (std::is_same_v<T, int32_t>) return Kind::I32;
    else if constexpr (std::is_same_v<T, int64_t> || is_duration_v<T>) return Kind::I64;
    else if constexpr (std::is_same_v<T, uint8_t>) return Kind::U8;
    else if constexpr (std::is_same_v<T, uint16_t>) return Kind::U16;
    else if constexpr (std::is_same_v<T, uint32_t>) return Kind::U32;
    else if constexpr (std::is_same_v<T, uint64_t>) return Kind::U64;
    else if constexpr (std::is_same_v<T, float>) return Kind::F32;
    else if constexpr (std::is_same_v<T, double>) return Kind::F64;
    else if constexpr (std::is_enum_v<T>) return Kind::I32;
    else if constexpr (is_string_v<T>) return Kind::STR;
    else if constexpr (is_bytes_v<T>) return Kind::BYTES;
    else if constexpr (is_embedded_struct_v<T>) return Kind::ANY;
    else if constexpr (is_variant<T>::value) return Kind::UNION;
    else if constexpr (is_vector<T>::value) return Kind::ARRAY;
    else if constexpr (is_std_array<T>::value) return Kind::FIXED_ARRAY;
    else if constexpr (is_string_map<T>::value) return Kind::MAP;
    else if constexpr (is_generic_map<T>::value) return Kind::ARRAY;
    else if constexpr (is_reflected_struct_v<T>) {
        if (st.visiting.count(canonical_type_name<T>())) return Kind::REF;
        return Kind::STRUCT;
    } else return Kind::NONE;
}

template <typename Raw>
Kind elem_kind_of_non_opt(const RegState& st) noexcept {
    using T = std::remove_cvref_t<Raw>;
    if constexpr (is_vector<T>::value && !is_bytes_v<T>) {
        return kind_of_non_opt<typename is_vector<T>::value_type>(st);
    } else if constexpr (is_std_array<T>::value) {
        return kind_of_non_opt<typename is_std_array<T>::value_type>(st);
    } else if constexpr (is_string_map<T>::value) {
        return kind_of_non_opt<typename is_string_map<T>::value_type>(st);
    } else if constexpr (is_generic_map<T>::value) {
        return Kind::STRUCT;
    } else {
        return Kind::NONE;
    }
}

template <typename T>
uint16_t register_shape_rec(BlockBuilder& b, RegState& st);

template <typename K, typename V>
uint16_t register_map_entry_shape(BlockBuilder& b, RegState& st) {
    std::string ename = "MapEntry_" + canonical_type_name<K>() + "_" + canonical_type_name<V>();
    if (auto it = st.by_name.find(ename); it != st.by_name.end()) return it->second;
    uint16_t sid = b.reserve_shape(ename, 0);
    st.by_name.emplace(ename, sid);
    st.visiting.insert(ename);
    std::vector<FieldDef> fields;
    FieldDef fk;
    fk.name = "key";
    fk.kind = kind_of_non_opt<K>(st);
    fk.elem_kind = elem_kind_of_non_opt<K>(st);
    fk.aux = 0;
    fk.presence = 0;
    fields.push_back(std::move(fk));

    FieldDef fv;
    fv.name = "value";
    fv.kind = kind_of_non_opt<V>(st);
    fv.elem_kind = elem_kind_of_non_opt<V>(st);
    if constexpr (is_reflected_struct_v<V> || is_variant<V>::value) {
        fv.aux = register_shape_rec<V>(b, st);
    } else {
        fv.aux = 0;
    }
    fv.presence = 0;
    fields.push_back(std::move(fv));

    st.visiting.erase(ename);
    b.finalize_reserved_shape(sid, std::move(fields));
    return sid;
}

template <typename Raw>
uint16_t register_field_aux(BlockBuilder& b, RegState& st) {
    using T = std::remove_cvref_t<Raw>;
    if constexpr (is_reflected_struct_v<T> || is_variant<T>::value) {
        return register_shape_rec<T>(b, st);
    } else if constexpr (is_vector<T>::value && !is_bytes_v<T>) {
        using E = typename is_vector<T>::value_type;
        if constexpr (is_reflected_struct_v<E> || is_variant<E>::value) return register_shape_rec<E>(b, st);
        else return 0;
    } else if constexpr (is_std_array<T>::value) {
        return static_cast<uint16_t>(is_std_array<T>::extent);
    } else if constexpr (is_string_map<T>::value) {
        using V = typename is_string_map<T>::value_type;
        if constexpr (is_reflected_struct_v<V> || is_variant<V>::value) return register_shape_rec<V>(b, st);
        else return 0;
    } else if constexpr (is_generic_map<T>::value) {
        return register_map_entry_shape<typename is_generic_map<T>::key_type, typename is_generic_map<T>::value_type>(b, st);
    } else {
        return 0;
    }
}

template <typename... Ts>
uint16_t register_variant_shape(BlockBuilder& b, RegState& st, std::variant<Ts...>*) {
    std::string uname = canonical_type_name<std::variant<Ts...>>();
    if (auto it = st.by_name.find(uname); it != st.by_name.end()) return it->second;
    uint16_t sid = b.reserve_shape(uname, spec::SFLAG_UNION);
    st.by_name.emplace(uname, sid);
    st.visiting.insert(uname);

    std::vector<FieldDef> variants;
    variants.reserve(sizeof...(Ts));
    auto add_arm = [&]<typename Arm>() {
        uint16_t arm_sid = register_shape_rec<Arm>(b, st);
        FieldDef fd;
        fd.name = canonical_type_name<Arm>();
        fd.kind = Kind::REF;
        fd.elem_kind = Kind::NONE;
        fd.aux = arm_sid;
        fd.presence = 0;
        variants.push_back(std::move(fd));
    };
    (add_arm.template operator()<Ts>(), ...);

    st.visiting.erase(uname);
    b.finalize_reserved_shape(sid, std::move(variants));
    return sid;
}

template <typename T>
uint16_t register_shape_rec(BlockBuilder& b, RegState& st) {
    using CleanT = std::remove_cvref_t<T>;
    if constexpr (is_variant<CleanT>::value) {
        return register_variant_shape(b, st, static_cast<CleanT*>(nullptr));
    } else {
        std::string sname = canonical_type_name<CleanT>();
        if (auto it = st.by_name.find(sname); it != st.by_name.end()) return it->second;

        uint16_t sid = b.reserve_shape(sname, 0);
        st.by_name.emplace(sname, sid);
        st.visiting.insert(sname);

        std::vector<FieldDef> fields;
        uint16_t opt_idx = 0;

        constexpr auto ctx = std::meta::access_context::current();
        template for (constexpr auto m : std::define_static_array(std::meta::nonstatic_data_members_of(^^CleanT, ctx))) {
            using FieldT = typename[:std::meta::remove_cvref(std::meta::type_of(m)):];
            FieldDef fd;
            fd.name = std::string(std::meta::identifier_of(m));
            if constexpr (is_nullable_wrapper_v<FieldT>) {
                using Inner = typename unwrap_nullable<FieldT>::type;
                fd.kind = kind_of_non_opt<Inner>(st);
                fd.elem_kind = elem_kind_of_non_opt<Inner>(st);
                fd.aux = register_field_aux<Inner>(b, st);
                fd.presence = ++opt_idx;
            } else {
                fd.kind = kind_of_non_opt<FieldT>(st);
                fd.elem_kind = elem_kind_of_non_opt<FieldT>(st);
                fd.aux = register_field_aux<FieldT>(b, st);
                fd.presence = 0;
            }
            fields.push_back(std::move(fd));
        }

        st.visiting.erase(sname);
        b.finalize_reserved_shape(sid, std::move(fields));
        return sid;
    }
}

inline const FieldDef* find_field(const ShapeDef& s, std::string_view name) noexcept {
    auto it = std::lower_bound(s.fields.begin(), s.fields.end(), name,
        [](const FieldDef& f, std::string_view key) { return f.name < key; });
    if (it != s.fields.end() && it->name == name) return &(*it);
    return nullptr;
}

inline const FieldDef& require_field(const ShapeDef& s, std::string_view name) {
    if (const FieldDef* f = find_field(s, name)) return *f;
    throw std::runtime_error("reaktor-struct missing required field: " + std::string(name));
}

template <typename T>
void write_struct_row(BlockBuilder& b, uint64_t row_off, uint16_t shape_id, const T& value);

template <typename... Ts>
void write_variant_slot(BlockBuilder& b, uint64_t slot_off, uint16_t union_sid, const std::variant<Ts...>& value) {
    const ShapeDef ushape = b.shapes()[union_sid - 1];
    std::visit([&]<typename Arm>(const Arm& arm) {
        using CleanArm = std::remove_cvref_t<Arm>;
        std::string aname = canonical_type_name<CleanArm>();
        uint32_t tag = 0;
        uint16_t arm_sid = 0;
        for (size_t i = 0; i < ushape.fields.size(); ++i) {
            if (ushape.fields[i].name == aname) {
                tag = static_cast<uint32_t>(i + 1);
                arm_sid = ushape.fields[i].aux;
                break;
            }
        }
        const uint32_t row_sz = b.shapes()[arm_sid - 1].row_size;
        const uint8_t align = b.shapes()[arm_sid - 1].alignment;
        uint64_t row_off = b.alloc_heap(row_sz, align);
        write_struct_row<CleanArm>(b, row_off, arm_sid, arm);
        b.write_union_slot(slot_off, tag, static_cast<uint32_t>(row_off >> 3));
    }, value);
}

template <typename Raw>
void write_value(BlockBuilder& b, uint64_t slot_off, Kind wire_kind, uint16_t aux_shape_id, const Raw& val) {
    using T = std::remove_cvref_t<Raw>;
    if constexpr (std::is_same_v<T, bool>) {
        b.data()[slot_off] = val ? 1 : 0;
    } else if constexpr (std::is_same_v<T, int8_t>) {
        b.data()[slot_off] = static_cast<uint8_t>(val);
    } else if constexpr (std::is_same_v<T, uint8_t>) {
        b.data()[slot_off] = val;
    } else if constexpr (std::is_same_v<T, int16_t>) {
        store_u16(b.data() + slot_off, static_cast<uint16_t>(val));
    } else if constexpr (std::is_same_v<T, uint16_t>) {
        store_u16(b.data() + slot_off, val);
    } else if constexpr (std::is_same_v<T, int32_t>) {
        store_i32(b.data() + slot_off, val);
    } else if constexpr (std::is_same_v<T, uint32_t>) {
        store_u32(b.data() + slot_off, val);
    } else if constexpr (std::is_same_v<T, int64_t>) {
        store_i64(b.data() + slot_off, val);
    } else if constexpr (is_duration_v<T>) {
        store_i64(b.data() + slot_off, static_cast<int64_t>(val.count()));
    } else if constexpr (std::is_same_v<T, uint64_t>) {
        store_u64(b.data() + slot_off, val);
    } else if constexpr (std::is_same_v<T, float>) {
        store_f32(b.data() + slot_off, val);
    } else if constexpr (std::is_same_v<T, double>) {
        store_f64(b.data() + slot_off, val);
    } else if constexpr (std::is_enum_v<T>) {
        store_i32(b.data() + slot_off, static_cast<int32_t>(val));
    } else if constexpr (is_string_v<T>) {
        b.write_str16(slot_off, val);
    } else if constexpr (is_bytes_v<T>) {
        b.write_bytes16(slot_off, std::span<const uint8_t>(val.data(), val.size()));
    } else if constexpr (is_embedded_struct_v<T>) {
        b.copy_any_from(val.data(), spec::HDR_OFF_ROOT_ANY, val.shapes(), slot_off);
    } else if constexpr (is_variant<T>::value) {
        write_variant_slot(b, slot_off, aux_shape_id, val);
    } else if constexpr (is_reflected_struct_v<T>) {
        if (wire_kind == Kind::REF) {
            const uint32_t row_sz = b.shapes()[aux_shape_id - 1].row_size;
            const uint8_t align = b.shapes()[aux_shape_id - 1].alignment;
            uint64_t row_off = b.alloc_heap(row_sz, align);
            store_u32(b.data() + slot_off, static_cast<uint32_t>(row_off >> 3));
            write_struct_row<T>(b, row_off, aux_shape_id, val);
        } else {
            write_struct_row<T>(b, slot_off, aux_shape_id, val);
        }
    } else if constexpr (is_vector<T>::value) {
        using E = typename is_vector<T>::value_type;
        Kind ek = wire_kind;
        uint32_t es = 0, ea = 0;
        slot_size_align(ek, Kind::NONE, aux_shape_id, b.shapes(), es, ea);
        auto [elem0, ref] = b.alloc_array(static_cast<uint32_t>(val.size()), es, ea, static_cast<uint32_t>(val.size()));
        store_u32(b.data() + slot_off, ref);
        for (size_t i = 0; i < val.size(); ++i) {
            write_value(b, elem0 + uint64_t(i) * es, ek, aux_shape_id, val[i]);
        }
    } else if constexpr (is_std_array<T>::value) {
        using E = typename is_std_array<T>::value_type;
        Kind ek = wire_kind;
        uint32_t es = spec::kind_fixed_size(ek);
        for (size_t i = 0; i < val.size(); ++i) {
            write_value(b, slot_off + uint64_t(i) * es, ek, 0, val[i]);
        }
    } else if constexpr (is_string_map<T>::value) {
        using V = typename is_string_map<T>::value_type;
        Kind vk = wire_kind;
        uint32_t vo = 0, es = 0, ea = 0;
        map_entry_layout(vk, aux_shape_id, b.shapes(), vo, es, ea);
        auto [elem0, ref] = b.alloc_array(static_cast<uint32_t>(val.size()), es, ea, static_cast<uint32_t>(val.size()));
        store_u32(b.data() + slot_off, ref);
        std::vector<const typename T::value_type*> sorted;
        sorted.reserve(val.size());
        for (const auto& entry : val) sorted.push_back(&entry);
        std::sort(sorted.begin(), sorted.end(), [](const auto* a, const auto* b) { return a->first < b->first; });
        size_t i = 0;
        for (const auto* entry : sorted) {
            const auto& [k, v] = *entry;
            uint64_t eoff = elem0 + uint64_t(i++) * es;
            b.write_str16(eoff, k);
            write_value(b, eoff + vo, vk, aux_shape_id, v);
        }
    } else if constexpr (is_generic_map<T>::value) {
        const ShapeDef entry_shape = b.shapes()[aux_shape_id - 1];
        const FieldDef& fk = require_field(entry_shape, "key");
        const FieldDef& fv = require_field(entry_shape, "value");
        auto [elem0, ref] = b.alloc_array(static_cast<uint32_t>(val.size()), entry_shape.row_size, entry_shape.alignment, static_cast<uint32_t>(val.size()));
        store_u32(b.data() + slot_off, ref);
        size_t i = 0;
        for (const auto& [k, v] : val) {
            uint64_t eoff = elem0 + uint64_t(i++) * entry_shape.row_size;
            write_value(b, eoff + fk.offset, fk.kind, fk.aux, k);
            write_value(b, eoff + fv.offset, fv.kind, fv.aux, v);
        }
    }
}

template <typename T>
void write_struct_row(BlockBuilder& b, uint64_t row_off, uint16_t shape_id, const T& value) {
    const ShapeDef shape = b.shapes()[shape_id - 1];
    constexpr auto ctx = std::meta::access_context::current();
    template for (constexpr auto m : std::define_static_array(std::meta::nonstatic_data_members_of(^^T, ctx))) {
        using FieldT = typename[:std::meta::remove_cvref(std::meta::type_of(m)):];
        constexpr std::string_view fname = std::meta::identifier_of(m);
        const FieldDef& fd = require_field(shape, fname);
        Kind wk = (fd.kind == Kind::ARRAY || fd.kind == Kind::FIXED_ARRAY || fd.kind == Kind::MAP) ? fd.elem_kind : fd.kind;
        if constexpr (is_optional<FieldT>::value) {
            const auto& opt = value.[:m:];
            if (opt.has_value()) {
                uint16_t bit = static_cast<uint16_t>((fd.presence & 0x7FFFu) - 1u);
                b.data()[row_off + shape.presence_offset + (bit >> 3)] |= static_cast<uint8_t>(1u << (bit & 7u));
                write_value(b, row_off + fd.offset, wk, fd.aux, *opt);
            }
        } else if constexpr (is_smart_ptr<FieldT>::value) {
            const auto& ptr = value.[:m:];
            if (ptr != nullptr) {
                uint16_t bit = static_cast<uint16_t>((fd.presence & 0x7FFFu) - 1u);
                b.data()[row_off + shape.presence_offset + (bit >> 3)] |= static_cast<uint8_t>(1u << (bit & 7u));
                write_value(b, row_off + fd.offset, wk, fd.aux, *ptr);
            }
        } else {
            write_value(b, row_off + fd.offset, wk, fd.aux, value.[:m:]);
        }
    }
}

template <typename T>
T read_struct_row(const uint8_t* img, uint64_t row_off, uint16_t shape_id, const std::vector<ShapeDef>& shapes);

template <typename... Ts>
std::variant<Ts...> read_variant_slot(
    const uint8_t* img, uint64_t slot_off, uint16_t union_sid, const std::vector<ShapeDef>& shapes
) {
    if (union_sid == 0 || union_sid > shapes.size()) {
        throw std::runtime_error("reaktor-struct invalid union shape id");
    }
    const ShapeDef& ushape = shapes[union_sid - 1];
    if ((ushape.flags & spec::SFLAG_UNION) == 0u) {
        throw std::runtime_error("reaktor-struct expected union shape");
    }
    uint32_t tag = load_u32(img + slot_off);
    if (tag == 0 || tag > ushape.fields.size()) {
        throw std::runtime_error("reaktor-struct union tag out of bounds");
    }
    uint64_t row_off = uint64_t(load_u32(img + slot_off + 4)) * 8ULL;
    const FieldDef& arm_fd = ushape.fields[tag - 1];
    std::string_view wire_arm_name = arm_fd.name;
    uint16_t wire_arm_sid = arm_fd.aux;

    std::optional<std::variant<Ts...>> result;
    auto try_arm = [&]<typename Arm>() {
        if (!result.has_value() && canonical_type_name<Arm>() == wire_arm_name) {
            result.emplace(read_struct_row<Arm>(img, row_off, wire_arm_sid, shapes));
        }
    };
    (try_arm.template operator()<Ts>(), ...);
    if (!result.has_value()) {
        throw std::runtime_error("reaktor-struct unknown union arm: " + std::string(wire_arm_name));
    }
    return std::move(*result);
}

template <typename Raw>
Raw read_value(
    const uint8_t* img, uint64_t slot_off, Kind wire_kind, Kind wire_ek, uint16_t aux_shape_id,
    const std::vector<ShapeDef>& shapes
) {
    using T = std::remove_cvref_t<Raw>;
    if constexpr (std::is_same_v<T, bool>) {
        if (wire_kind != Kind::BOOL) throw std::runtime_error("reaktor-struct wire kind mismatch for bool");
        return img[slot_off] != 0;
    } else if constexpr (std::is_same_v<T, int8_t>) {
        if (wire_kind != Kind::I8) throw std::runtime_error("reaktor-struct wire kind mismatch for int8_t");
        return static_cast<int8_t>(img[slot_off]);
    } else if constexpr (std::is_same_v<T, uint8_t>) {
        if (wire_kind != Kind::U8) throw std::runtime_error("reaktor-struct wire kind mismatch for uint8_t");
        return img[slot_off];
    } else if constexpr (std::is_same_v<T, int16_t>) {
        if (wire_kind == Kind::I8) return static_cast<int16_t>(static_cast<int8_t>(img[slot_off]));
        if (wire_kind == Kind::I16) return static_cast<int16_t>(load_u16(img + slot_off));
        throw std::runtime_error("reaktor-struct wire kind mismatch for int16_t");
    } else if constexpr (std::is_same_v<T, uint16_t>) {
        if (wire_kind == Kind::U8) return static_cast<uint16_t>(img[slot_off]);
        if (wire_kind == Kind::U16) return load_u16(img + slot_off);
        throw std::runtime_error("reaktor-struct wire kind mismatch for uint16_t");
    } else if constexpr (std::is_same_v<T, int32_t>) {
        if (wire_kind == Kind::I8) return static_cast<int32_t>(static_cast<int8_t>(img[slot_off]));
        if (wire_kind == Kind::I16) return static_cast<int32_t>(static_cast<int16_t>(load_u16(img + slot_off)));
        if (wire_kind == Kind::I32) return load_i32(img + slot_off);
        throw std::runtime_error("reaktor-struct wire kind mismatch for int32_t");
    } else if constexpr (std::is_same_v<T, uint32_t>) {
        if (wire_kind == Kind::U8) return static_cast<uint32_t>(img[slot_off]);
        if (wire_kind == Kind::U16) return static_cast<uint32_t>(load_u16(img + slot_off));
        if (wire_kind == Kind::U32) return load_u32(img + slot_off);
        throw std::runtime_error("reaktor-struct wire kind mismatch for uint32_t");
    } else if constexpr (std::is_same_v<T, int64_t>) {
        if (wire_kind == Kind::I8) return static_cast<int64_t>(static_cast<int8_t>(img[slot_off]));
        if (wire_kind == Kind::I16) return static_cast<int64_t>(static_cast<int16_t>(load_u16(img + slot_off)));
        if (wire_kind == Kind::I32) return static_cast<int64_t>(load_i32(img + slot_off));
        if (wire_kind == Kind::I64) return load_i64(img + slot_off);
        throw std::runtime_error("reaktor-struct wire kind mismatch for int64_t");
    } else if constexpr (is_duration_v<T>) {
        if (wire_kind != Kind::I64) throw std::runtime_error("reaktor-struct wire kind mismatch for duration");
        return std::chrono::nanoseconds(load_i64(img + slot_off));
    } else if constexpr (std::is_same_v<T, uint64_t>) {
        if (wire_kind == Kind::U8) return static_cast<uint64_t>(img[slot_off]);
        if (wire_kind == Kind::U16) return static_cast<uint64_t>(load_u16(img + slot_off));
        if (wire_kind == Kind::U32) return static_cast<uint64_t>(load_u32(img + slot_off));
        if (wire_kind == Kind::U64) return load_u64(img + slot_off);
        throw std::runtime_error("reaktor-struct wire kind mismatch for uint64_t");
    } else if constexpr (std::is_same_v<T, float>) {
        if (wire_kind != Kind::F32) throw std::runtime_error("reaktor-struct wire kind mismatch for float");
        return load_f32(img + slot_off);
    } else if constexpr (std::is_same_v<T, double>) {
        if (wire_kind == Kind::F32) return static_cast<double>(load_f32(img + slot_off));
        if (wire_kind == Kind::F64) return load_f64(img + slot_off);
        throw std::runtime_error("reaktor-struct wire kind mismatch for double");
    } else if constexpr (std::is_enum_v<T>) {
        if (wire_kind != Kind::I32) throw std::runtime_error("reaktor-struct wire kind mismatch for enum");
        return static_cast<T>(load_i32(img + slot_off));
    } else if constexpr (std::is_same_v<T, std::string>) {
        if (wire_kind != Kind::STR) throw std::runtime_error("reaktor-struct wire kind mismatch for std::string");
        return std::string(read_str16(img, slot_off));
    } else if constexpr (std::is_same_v<T, std::string_view>) {
        if (wire_kind != Kind::STR) throw std::runtime_error("reaktor-struct wire kind mismatch for std::string_view");
        return read_str16(img, slot_off);
    } else if constexpr (is_bytes_v<T>) {
        if (wire_kind != Kind::BYTES) throw std::runtime_error("reaktor-struct wire kind mismatch for bytes");
        uint32_t n = load_u32(img + slot_off);
        const uint8_t* src = (n <= spec::STR_INLINE_MAX)
            ? (img + slot_off + 4)
            : (img + uint64_t(load_u32(img + slot_off + 12)) * 8ULL);
        return std::vector<uint8_t>(src, src + n);
    } else if constexpr (is_embedded_struct_v<T>) {
        if (wire_kind != Kind::ANY) throw std::runtime_error("reaktor-struct wire kind mismatch for embedded Struct");
        BlockBuilder b(spec::FEAT_CANONICAL_DIGEST, 256);
        b.copy_any_from(img, slot_off, shapes, spec::HDR_OFF_ROOT_ANY);
        auto bytes = b.finish();
        return *Struct::open(bytes, false);
    } else if constexpr (is_variant<T>::value) {
        if (wire_kind != Kind::UNION) throw std::runtime_error("reaktor-struct wire kind mismatch for std::variant");
        return read_variant_slot_helper<T>(img, slot_off, aux_shape_id, shapes);
    } else if constexpr (is_reflected_struct_v<T>) {
        if (wire_kind == Kind::REF) {
            uint32_t ref = load_u32(img + slot_off);
            if (ref == 0) throw std::runtime_error("reaktor-struct zero ref in struct slot");
            return read_struct_row<T>(img, uint64_t(ref) * 8ULL, aux_shape_id, shapes);
        }
        if (wire_kind == Kind::STRUCT) {
            return read_struct_row<T>(img, slot_off, aux_shape_id, shapes);
        }
        throw std::runtime_error("reaktor-struct wire kind mismatch for struct");
    } else if constexpr (is_vector<T>::value) {
        if (wire_kind != Kind::ARRAY) throw std::runtime_error("reaktor-struct wire kind mismatch for std::vector");
        using E = typename is_vector<T>::value_type;
        Kind ek = wire_ek;
        uint32_t es = 0, ea = 0;
        if (!slot_size_align(ek, Kind::NONE, aux_shape_id, shapes, es, ea) || es == 0) {
            throw std::runtime_error("reaktor-struct invalid array element layout");
        }
        uint32_t ref = load_u32(img + slot_off);
        if (ref == 0) return {};
        uint64_t elem0 = uint64_t(ref) * 8ULL;
        uint32_t len = load_u32(img + elem0 - spec::ARR_SIZE_BYTES);
        std::vector<E> out;
        out.reserve(len);
        for (uint32_t i = 0; i < len; ++i) {
            out.push_back(read_value<E>(img, elem0 + uint64_t(i) * es, ek, Kind::NONE, aux_shape_id, shapes));
        }
        return out;
    } else if constexpr (is_std_array<T>::value) {
        using E = typename is_std_array<T>::value_type;
        T out{};
        if (wire_kind != Kind::FIXED_ARRAY || aux_shape_id != out.size()) {
            throw std::runtime_error("reaktor-struct wire kind or length mismatch for std::array");
        }
        uint32_t es = spec::kind_fixed_size(wire_ek);
        for (size_t i = 0; i < out.size(); ++i) {
            out[i] = read_value<E>(img, slot_off + uint64_t(i) * es, wire_ek, Kind::NONE, 0, shapes);
        }
        return out;
    } else if constexpr (is_string_map<T>::value) {
        if (wire_kind != Kind::MAP) throw std::runtime_error("reaktor-struct wire kind mismatch for string map");
        using V = typename is_string_map<T>::value_type;
        uint32_t vo = 0, es = 0, ea = 0;
        if (!map_entry_layout(wire_ek, aux_shape_id, shapes, vo, es, ea)) {
            throw std::runtime_error("reaktor-struct invalid map entry layout");
        }
        uint32_t ref = load_u32(img + slot_off);
        if (ref == 0) return {};
        uint64_t elem0 = uint64_t(ref) * 8ULL;
        uint32_t len = load_u32(img + elem0 - spec::ARR_SIZE_BYTES);
        T out;
        for (uint32_t i = 0; i < len; ++i) {
            uint64_t eoff = elem0 + uint64_t(i) * es;
            std::string k(read_str16(img, eoff));
            out.emplace(std::move(k), read_value<V>(img, eoff + vo, wire_ek, Kind::NONE, aux_shape_id, shapes));
        }
        return out;
    } else if constexpr (is_generic_map<T>::value) {
        if (wire_kind != Kind::ARRAY || wire_ek != Kind::STRUCT ||
            aux_shape_id == 0 || aux_shape_id > shapes.size()) {
            throw std::runtime_error("reaktor-struct wire kind mismatch for generic map");
        }
        using K = typename is_generic_map<T>::key_type;
        using V = typename is_generic_map<T>::value_type;
        const ShapeDef& eshape = shapes[aux_shape_id - 1];
        const FieldDef& fk = require_field(eshape, "key");
        const FieldDef& fv = require_field(eshape, "value");
        uint32_t ref = load_u32(img + slot_off);
        if (ref == 0) return {};
        uint64_t elem0 = uint64_t(ref) * 8ULL;
        uint32_t len = load_u32(img + elem0 - spec::ARR_SIZE_BYTES);
        T out;
        for (uint32_t i = 0; i < len; ++i) {
            uint64_t eoff = elem0 + uint64_t(i) * eshape.row_size;
            out.emplace(
                read_value<K>(img, eoff + fk.offset, fk.kind, fk.elem_kind, fk.aux, shapes),
                read_value<V>(img, eoff + fv.offset, fv.kind, fv.elem_kind, fv.aux, shapes)
            );
        }
        return out;
    }
}

template <typename V> struct variant_reader;
template <typename... Ts>
struct variant_reader<std::variant<Ts...>> {
    static std::variant<Ts...> read(const uint8_t* img, uint64_t slot_off, uint16_t union_sid, const std::vector<ShapeDef>& shapes) {
        return read_variant_slot<Ts...>(img, slot_off, union_sid, shapes);
    }
};

template <typename V>
V read_variant_slot_helper(const uint8_t* img, uint64_t slot_off, uint16_t union_sid, const std::vector<ShapeDef>& shapes) {
    return variant_reader<V>::read(img, slot_off, union_sid, shapes);
}

template <typename T>
T read_struct_row(const uint8_t* img, uint64_t row_off, uint16_t shape_id, const std::vector<ShapeDef>& shapes) {
    if (shape_id == 0 || shape_id > shapes.size()) {
        throw std::runtime_error("reaktor-struct invalid struct shape id");
    }
    const ShapeDef& shape = shapes[shape_id - 1];
    if ((shape.flags & spec::SFLAG_UNION) != 0u) {
        throw std::runtime_error("reaktor-struct expected struct shape, got union");
    }
    T out{}; // Preserves all C++ NSDMI default member initializers during schema evolution!
    constexpr auto ctx = std::meta::access_context::current();
    template for (constexpr auto m : std::define_static_array(std::meta::nonstatic_data_members_of(^^T, ctx))) {
        using FieldT = typename[:std::meta::remove_cvref(std::meta::type_of(m)):];
        constexpr std::string_view fname = std::meta::identifier_of(m);
        const FieldDef* fd = find_field(shape, fname);
        if (!fd) {
            // Field absent in older wire block -> keep C++ default initializer (or nullopt/nullptr)
            if constexpr (is_optional<FieldT>::value) out.[:m:] = std::nullopt;
            else if constexpr (is_smart_ptr<FieldT>::value) out.[:m:] = nullptr;
        } else {
            uint16_t opt1 = fd->presence & 0x7FFFu;
            bool present = (opt1 == 0) ||
                (((img[row_off + shape.presence_offset + ((opt1 - 1u) >> 3)] >> ((opt1 - 1u) & 7u)) & 1u) != 0u);
            if constexpr (is_optional<FieldT>::value) {
                using Inner = typename is_optional<FieldT>::value_type;
                if (present) out.[:m:] = read_value<Inner>(img, row_off + fd->offset, fd->kind, fd->elem_kind, fd->aux, shapes);
                else out.[:m:] = std::nullopt;
            } else if constexpr (is_smart_ptr<FieldT>::value) {
                using Inner = typename is_smart_ptr<FieldT>::value_type;
                if (present) {
                    auto val = read_value<Inner>(img, row_off + fd->offset, fd->kind, fd->elem_kind, fd->aux, shapes);
                    if constexpr (is_smart_ptr<FieldT>::is_shared) out.[:m:] = std::make_shared<Inner>(std::move(val));
                    else out.[:m:] = std::make_unique<Inner>(std::move(val));
                } else {
                    out.[:m:] = nullptr;
                }
            } else if (present) {
                out.[:m:] = read_value<FieldT>(img, row_off + fd->offset, fd->kind, fd->elem_kind, fd->aux, shapes);
            }
        }
    }
    return out;
}

} // namespace reflect_detail

/** Registers `T` and all transitive nested structs/unions onto `BlockBuilder`, returning `T`'s 1-based shape id. */
template <typename T>
uint16_t register_shapes(BlockBuilder& b) {
    reflect_detail::RegState st;
    return reflect_detail::register_shape_rec<T>(b, st);
}

/** Computes the canonical Rev 4.1 64-bit SHA-256 shape fingerprint matching Kotlin & TypeScript bit-for-bit. */
template <typename T>
uint64_t fingerprint_of() {
    BlockBuilder b(0u, 256);
    uint16_t sid = register_shapes<T>(b);
    return compute_shape_fingerprint(b.shapes(), sid);
}

/** Encodes any C++26 struct, `std::variant`, or `Struct` into a verified Rev 4.1 `RKSTRUCT` block. */
template <typename T>
std::vector<uint8_t> encode(const T& value, uint32_t features = spec::FEAT_CANONICAL_DIGEST) {
    using CleanT = std::remove_cvref_t<T>;
    if constexpr (std::is_same_v<CleanT, Struct>) {
        return std::vector<uint8_t>(value.data(), value.data() + value.size());
    } else if constexpr (reflect_detail::is_variant<CleanT>::value) {
        BlockBuilder b(features, 512);
        uint16_t sid = register_shapes<CleanT>(b);
        reflect_detail::write_variant_slot(b, spec::HDR_OFF_ROOT_ANY + 8, sid, value);
        uint32_t tag = load_u32(b.data() + spec::HDR_OFF_ROOT_ANY + 8);
        uint32_t row_ref = load_u32(b.data() + spec::HDR_OFF_ROOT_ANY + 12);
        b.set_root_union(sid, tag, row_ref);
        return b.finish();
    } else {
        BlockBuilder b(features, 512);
        uint16_t sid = register_shapes<CleanT>(b);
        const uint32_t row_sz = b.shapes()[sid - 1].row_size;
        const uint8_t align = b.shapes()[sid - 1].alignment;
        uint64_t row_off = b.alloc_heap(row_sz, align);
        b.set_root_ref(sid, static_cast<uint32_t>(row_off >> 3));
        reflect_detail::write_struct_row<CleanT>(b, row_off, sid, value);
        return b.finish();
    }
}

/** Verifies and decodes a Rev 4.1 `RKSTRUCT` block into `T` (struct, `std::variant`, or `Struct`) with schema evolution. */
template <typename T>
std::optional<T> decode(const uint8_t* data, size_t len, Error* out_err = nullptr) {
    using CleanT = std::remove_cvref_t<T>;
    if constexpr (std::is_same_v<CleanT, Struct>) {
        return Struct::open(data, len, true, out_err);
    } else {
        Error err = verify_block(data, len);
        if (!err.ok()) {
            if (out_err) *out_err = std::move(err);
            return std::nullopt;
        }
        std::vector<ShapeDef> shapes;
        if (!parse_shapes(data, len, shapes, err)) {
            if (out_err) *out_err = std::move(err);
            return std::nullopt;
        }
        Kind root_kind = static_cast<Kind>(data[spec::HDR_OFF_ROOT_ANY]);
        uint16_t sid = load_u16(data + spec::HDR_OFF_ROOT_ANY + 2);
        try {
            if constexpr (reflect_detail::is_variant<CleanT>::value) {
                if (root_kind != Kind::UNION || sid == 0 || sid > shapes.size() ||
                    (shapes[sid - 1].flags & spec::SFLAG_UNION) == 0u) {
                    if (out_err) *out_err = Error{Status::ERR_INVALID_SHAPE, spec::HDR_OFF_ROOT_ANY, {}, "Expected UNION root"};
                    return std::nullopt;
                }
                return reflect_detail::read_variant_slot_helper<CleanT>(data, spec::HDR_OFF_ROOT_ANY + 8, sid, shapes);
            } else {
                if (root_kind != Kind::REF || sid == 0 || sid > shapes.size() ||
                    (shapes[sid - 1].flags & spec::SFLAG_UNION) != 0u) {
                    if (out_err) *out_err = Error{Status::ERR_INVALID_SHAPE, spec::HDR_OFF_ROOT_ANY, {}, "Expected REF root"};
                    return std::nullopt;
                }
                uint64_t row_off = uint64_t(load_u32(data + spec::HDR_OFF_ROOT_ANY + 8)) * 8ULL;
                return reflect_detail::read_struct_row<CleanT>(data, row_off, sid, shapes);
            }
        } catch (const std::exception& e) {
            if (out_err) *out_err = Error{Status::ERR_INVALID_SHAPE, spec::HDR_OFF_ROOT_ANY, {}, e.what()};
            return std::nullopt;
        }
    }
}

template <typename T>
std::optional<T> decode(std::span<const uint8_t> bytes, Error* out_err = nullptr) {
    return decode<T>(bytes.data(), bytes.size(), out_err);
}

/** Encodes a contiguous vector/span of `T` into a Rev 4.1 root `ARRAY<STRUCT|UNION>` block. */
template <typename T>
std::vector<uint8_t> encode_list(std::span<const T> items, uint32_t features = spec::FEAT_CANONICAL_DIGEST) {
    using CleanT = std::remove_cvref_t<T>;
    BlockBuilder b(features, 256 + items.size() * 64);
    uint16_t sid = register_shapes<CleanT>(b);
    if constexpr (reflect_detail::is_variant<CleanT>::value) {
        auto [elem0, aref] = b.alloc_array(static_cast<uint32_t>(items.size()), 8, 4, static_cast<uint32_t>(items.size()));
        b.set_root_array(Kind::UNION, sid, aref);
        for (size_t i = 0; i < items.size(); ++i) {
            reflect_detail::write_variant_slot(b, elem0 + uint64_t(i) * 8, sid, items[i]);
        }
    } else {
        const uint32_t row_sz = b.shapes()[sid - 1].row_size;
        const uint8_t align = b.shapes()[sid - 1].alignment;
        auto [elem0, aref] = b.alloc_array(static_cast<uint32_t>(items.size()), row_sz, align, static_cast<uint32_t>(items.size()));
        b.set_root_array(Kind::STRUCT, sid, aref);
        for (size_t i = 0; i < items.size(); ++i) {
            reflect_detail::write_struct_row<CleanT>(b, elem0 + uint64_t(i) * row_sz, sid, items[i]);
        }
    }
    return b.finish();
}

template <typename T>
std::optional<std::vector<T>> decode_list(const uint8_t* data, size_t len, Error* out_err = nullptr) {
    using CleanT = std::remove_cvref_t<T>;
    Error err = verify_block(data, len);
    if (!err.ok()) {
        if (out_err) *out_err = std::move(err);
        return std::nullopt;
    }
    std::vector<ShapeDef> shapes;
    if (!parse_shapes(data, len, shapes, err)) {
        if (out_err) *out_err = std::move(err);
        return std::nullopt;
    }
    Kind root_kind = static_cast<Kind>(data[spec::HDR_OFF_ROOT_ANY]);
    Kind elem_kind = static_cast<Kind>(data[spec::HDR_OFF_ROOT_ANY + 1]);
    uint16_t sid = load_u16(data + spec::HDR_OFF_ROOT_ANY + 2);
    if (root_kind != Kind::ARRAY || sid == 0 || sid > shapes.size()) {
        if (out_err) *out_err = Error{Status::ERR_INVALID_SHAPE, spec::HDR_OFF_ROOT_ANY, {}, "Expected ARRAY root with valid shape id"};
        return std::nullopt;
    }
    uint64_t elem0 = uint64_t(load_u32(data + spec::HDR_OFF_ROOT_ANY + 8)) * 8ULL;
    uint32_t count = load_u32(data + elem0 - spec::ARR_SIZE_BYTES);
    std::vector<CleanT> out;
    out.reserve(count);
    try {
        if constexpr (reflect_detail::is_variant<CleanT>::value) {
            if (elem_kind != Kind::UNION || (shapes[sid - 1].flags & spec::SFLAG_UNION) == 0u) {
                if (out_err) *out_err = Error{Status::ERR_INVALID_SHAPE, spec::HDR_OFF_ROOT_ANY, {}, "Expected ARRAY<UNION> root"};
                return std::nullopt;
            }
            for (uint32_t i = 0; i < count; ++i) {
                out.push_back(reflect_detail::read_variant_slot_helper<CleanT>(data, elem0 + uint64_t(i) * 8, sid, shapes));
            }
        } else {
            if ((elem_kind != Kind::STRUCT && elem_kind != Kind::REF) ||
                (shapes[sid - 1].flags & spec::SFLAG_UNION) != 0u) {
                if (out_err) *out_err = Error{Status::ERR_INVALID_SHAPE, spec::HDR_OFF_ROOT_ANY, {}, "Expected ARRAY<STRUCT|REF> root"};
                return std::nullopt;
            }
            if (elem_kind == Kind::REF) {
                for (uint32_t i = 0; i < count; ++i) {
                    uint64_t row_off = uint64_t(load_u32(data + elem0 + uint64_t(i) * 4)) * 8ULL;
                    out.push_back(reflect_detail::read_struct_row<CleanT>(data, row_off, sid, shapes));
                }
            } else {
                uint32_t stride = shapes[sid - 1].row_size;
                for (uint32_t i = 0; i < count; ++i) {
                    out.push_back(reflect_detail::read_struct_row<CleanT>(data, elem0 + uint64_t(i) * stride, sid, shapes));
                }
            }
        }
    } catch (const std::exception& e) {
        if (out_err) *out_err = Error{Status::ERR_INVALID_SHAPE, spec::HDR_OFF_ROOT_ANY, {}, e.what()};
        return std::nullopt;
    }
    return out;
}

/**
 * Zero-copy typed view over a verified Rev 4.1 `RKSTRUCT` block.
 * Access any member directly via `view.get<^^MyStruct::field>()` — returns `std::string_view`
 * for `std::string` fields with zero heap allocation!
 */
template <typename T>
class ReflectedView {
public:
    static std::optional<ReflectedView<T>> open(const uint8_t* data, size_t len, Error* out_err = nullptr) {
        Error err = verify_block(data, len);
        if (!err.ok()) {
            if (out_err) *out_err = std::move(err);
            return std::nullopt;
        }
        std::vector<ShapeDef> shapes;
        if (!parse_shapes(data, len, shapes, err)) {
            if (out_err) *out_err = std::move(err);
            return std::nullopt;
        }
        Kind root_kind = static_cast<Kind>(data[spec::HDR_OFF_ROOT_ANY]);
        uint16_t sid = load_u16(data + spec::HDR_OFF_ROOT_ANY + 2);
        if (root_kind != Kind::REF || sid == 0 || sid > shapes.size() ||
            (shapes[sid - 1].flags & spec::SFLAG_UNION) != 0u) {
            if (out_err) *out_err = Error{Status::ERR_INVALID_SHAPE, spec::HDR_OFF_ROOT_ANY, {}, "Expected REF root for ReflectedView"};
            return std::nullopt;
        }
        uint64_t row_off = uint64_t(load_u32(data + spec::HDR_OFF_ROOT_ANY + 8)) * 8ULL;
        return ReflectedView<T>(data, row_off, sid, std::move(shapes));
    }

    template <std::meta::info Member>
    auto get() const {
        using FieldT = typename[:std::meta::remove_cvref(std::meta::type_of(Member)):];
        constexpr std::string_view fname = std::meta::identifier_of(Member);
        const ShapeDef& s = shapes_[shape_id_ - 1];
        const FieldDef& fd = reflect_detail::require_field(s, fname);
        if constexpr (std::is_same_v<FieldT, std::string>) {
            return read_str16(data_, row_off_ + fd.offset);
        } else if constexpr (reflect_detail::is_optional<FieldT>::value) {
            using Inner = typename reflect_detail::is_optional<FieldT>::value_type;
            uint16_t bit = static_cast<uint16_t>((fd.presence & 0x7FFFu) - 1u);
            bool present = ((data_[row_off_ + s.presence_offset + (bit >> 3)] >> (bit & 7u)) & 1u) != 0u;
            if (!present) return std::optional<Inner>{std::nullopt};
            return std::optional<Inner>{reflect_detail::read_value<Inner>(data_, row_off_ + fd.offset, fd.kind, fd.elem_kind, fd.aux, shapes_)};
        } else {
            return reflect_detail::read_value<FieldT>(data_, row_off_ + fd.offset, fd.kind, fd.elem_kind, fd.aux, shapes_);
        }
    }

    T materialize() const {
        return reflect_detail::read_struct_row<T>(data_, row_off_, shape_id_, shapes_);
    }

private:
    ReflectedView(const uint8_t* data, uint64_t row_off, uint16_t sid, std::vector<ShapeDef> shapes)
        : data_(data), row_off_(row_off), shape_id_(sid), shapes_(std::move(shapes)) {}

    const uint8_t* data_ = nullptr;
    uint64_t row_off_ = 0;
    uint16_t shape_id_ = 0;
    std::vector<ShapeDef> shapes_;
};

template <typename T>
std::optional<T> decode(const Struct& dyn, Error* out_err = nullptr) {
    if constexpr (std::is_same_v<std::remove_cvref_t<T>, Struct>) {
        return Struct::open(dyn.data(), dyn.size(), false, out_err);
    } else {
        return decode<T>(dyn.data(), dyn.size(), out_err);
    }
}

template <typename T>
std::optional<ReflectedView<T>> view(const uint8_t* data, size_t len, Error* out_err = nullptr) {
    return ReflectedView<T>::open(data, len, out_err);
}

template <typename T>
std::optional<ReflectedView<T>> view(std::span<const uint8_t> bytes, Error* out_err = nullptr) {
    return ReflectedView<T>::open(bytes.data(), bytes.size(), out_err);
}

#endif // REAKTOR_HAS_P2996_REFLECTION

} // namespace reaktor::struct_v4

#if !REAKTOR_HAS_P2996_REFLECTION
#include "reaktor_struct/reflect_fallback.hpp"
#endif
