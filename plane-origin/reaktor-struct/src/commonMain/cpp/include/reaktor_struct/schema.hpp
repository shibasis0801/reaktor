#pragma once

#include "reaktor_struct/spec.hpp"

#include <cstddef>
#include <cstdint>
#include <optional>
#include <string>
#include <utility>
#include <vector>

namespace reaktor::struct_v4 {

using spec::Kind;
using spec::Status;

struct Error {
    Status code = Status::OK;
    uint64_t byte_offset = 0;
    std::string field_name;
    std::string message;
    bool ok() const noexcept { return code == Status::OK; }
};

struct Limits {
    uint64_t max_bytes = 256ULL * 1024ULL * 1024ULL;
    uint32_t max_shapes = spec::MAX_SHAPES;
    uint32_t max_depth = 64;
};

struct FieldDef {
    std::string name;
    Kind kind = Kind::NONE;
    Kind elem_kind = Kind::NONE;
    uint32_t offset = 0;
    uint16_t aux = 0;
    uint16_t presence = 0;
};

struct ShapeDef {
    std::string name;
    uint32_t row_size = 0;
    uint8_t alignment = 1;
    uint8_t flags = 0;
    uint16_t optional_count = 0;
    uint32_t presence_offset = 0;
    uint64_t fingerprint = 0;
    std::vector<FieldDef> fields;

    void validate_declaration() const;
    void finalize_layout(const std::vector<ShapeDef>& all_shapes);
};

struct WireProfile {
    uint16_t minor;
    uint32_t features;

    bool accepts(const uint8_t* image, size_t len, const Limits& limits = {}) const;
};

struct WireOffer {
    uint16_t major = spec::MAJOR_VERSION;
    uint16_t minor = spec::MINOR_VERSION;
    uint32_t supported = spec::FEAT_KNOWN_MASK;
    uint32_t required = spec::FEAT_CANONICAL_DIGEST;

    std::optional<WireProfile> negotiate(WireOffer peer) const noexcept;
};

constexpr uint32_t available_features(uint16_t minor) noexcept {
    return minor == spec::MINOR_VERSION ? spec::FEAT_KNOWN_MASK : spec::FEAT_CANONICAL_DIGEST;
}

std::string field_key(uint32_t tag);
ShapeDef tagged_shape(std::string name, std::vector<std::pair<uint32_t, FieldDef>> fields,
                      const std::vector<ShapeDef>& shapes = {});

bool slot_size_align(Kind kind, Kind elem_kind, uint16_t aux,
                     const std::vector<ShapeDef>& shapes,
                     uint32_t& out_size, uint32_t& out_align) noexcept;
bool valid_array_or_map_elem(Kind ek) noexcept;
bool map_entry_layout(Kind val_kind, uint16_t val_shape_id,
                      const std::vector<ShapeDef>& shapes,
                      uint32_t& out_val_off, uint32_t& out_entry_size, uint32_t& out_entry_align) noexcept;

std::vector<uint8_t> encode_canonical_description(const std::vector<ShapeDef>& shapes, uint16_t root_shape_id);
uint64_t compute_shape_fingerprint(const std::vector<ShapeDef>& shapes, uint16_t root_shape_id);
bool parse_shapes(const uint8_t* image, size_t len, std::vector<ShapeDef>& out_shapes, Error& err);

} // namespace reaktor::struct_v4
