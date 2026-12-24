#pragma once

#include "reaktor_struct/schema.hpp"

#include <cstddef>
#include <cstdint>
#include <span>
#include <string>
#include <string_view>
#include <unordered_map>
#include <utility>
#include <vector>

namespace reaktor::struct_v4 {

class BlockBuilder {
public:
    explicit BlockBuilder(uint32_t features = spec::FEAT_CANONICAL_DIGEST, size_t initial_cap = 4096);

    explicit BlockBuilder(WireProfile profile, size_t initial_cap = 4096);

    uint16_t add_shape(ShapeDef shape);
    uint16_t reserve_shape(std::string name, uint8_t flags = 0u);
    void finalize_reserved_shape(uint16_t shape_id, std::vector<FieldDef> fields);
    void write_shape_table();
    uint64_t alloc_heap(uint64_t size, uint64_t align = 8);
    void write_str16(uint64_t slot_offset, std::string_view s);
    void write_bytes16(uint64_t slot_offset, std::span<const uint8_t> b);
    std::pair<uint64_t, uint32_t> alloc_array(uint32_t length, uint32_t elem_size,
                                              uint32_t elem_align, uint32_t capacity = 0);
    void set_root_array(Kind elem_kind, uint16_t shape_id, uint32_t array_ref);
    void set_root_ref(uint16_t shape_id, uint32_t row_ref);
    void set_root_union(uint16_t union_shape_id, uint32_t tag, uint32_t row_ref);
    void set_root_map(Kind val_kind, uint16_t shape_id, uint32_t map_ref);
    void write_union_slot(uint64_t slot_offset, uint32_t tag, uint32_t row_ref);
    void copy_any_from(const uint8_t* src_img, uint64_t src_any_off,
                       const std::vector<ShapeDef>& src_shapes, uint64_t dst_any_off);
    std::vector<uint8_t> finish();

    uint8_t* data() noexcept { return buf_.data(); }
    const uint8_t* data() const noexcept { return buf_.data(); }
    size_t size() const noexcept { return cursor_; }
    const std::vector<ShapeDef>& shapes() const noexcept { return shapes_; }

private:
    struct TransparentStringHash {
        using is_transparent = void;
        size_t operator()(std::string_view sv) const noexcept { return std::hash<std::string_view>{}(sv); }
        size_t operator()(const std::string& s) const noexcept { return std::hash<std::string_view>{}(s); }
    };

    void ensure_capacity(size_t needed);
    uint64_t alloc_heap_for_copy(uint64_t size, uint64_t align = 8);

    uint32_t features_;
    std::vector<uint8_t> buf_;
    size_t cursor_ = spec::HDR_SIZE_BYTES;
    bool shapes_written_ = false;
    std::vector<ShapeDef> shapes_;
    std::unordered_map<std::string, uint32_t, TransparentStringHash, std::equal_to<>> intern_pool_;
};

std::string_view read_str16(const uint8_t* image, uint64_t slot_offset) noexcept;

} // namespace reaktor::struct_v4
