#include "reaktor_struct/reaktor_struct.h"
#include "reaktor_struct/crypto.hpp"
#include "reaktor_struct/verify.hpp"

#include <algorithm>
#include <cstdio>
#include <limits>
#include <mutex>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace {
using namespace reaktor::struct_v4;

// Tokens are never dereferenced or recycled. A returned view cannot consume another borrow.
struct Block {
    std::vector<uint8_t> bytes;
    std::unordered_set<uint64_t> pins;
    uint32_t refs = 1;
    bool frozen = false;
};

std::mutex gate;
std::unordered_map<rs_block*, Block> blocks;
uintptr_t next_handle = 1;
uint64_t next_pin = 1;
constexpr auto invalid = static_cast<rs_status>(Status::ERR_BAD_LENGTH);

rs_status bad_length(rs_error* error) noexcept {
    if (error) {
        *error = {};
        error->code = invalid;
    }
    return invalid;
}

rs_status install(Block&& block, rs_block** result, rs_error* error) {
    std::lock_guard lock(gate);
    if (next_handle == 0) return bad_length(error);
    auto token = reinterpret_cast<rs_block*>(next_handle++);
    blocks.emplace(token, std::move(block));
    *result = token;
    return 0;
}

bool bounded(uint64_t n, uint64_t limit) noexcept {
    return n <= limit && n <= spec::MAX_IMAGE_BYTES && n <= PTRDIFF_MAX && n <= SIZE_MAX;
}
} // namespace

extern "C" {

rs_limits rs_default_limits(void) {
    Limits l;
    return rs_limits{l.max_bytes, l.max_shapes, l.max_depth};
}

rs_status rs_verify_bytes(const uint8_t* bytes, uint64_t length,
                          const rs_limits* limits, rs_error* out_error) try {
    const rs_limits l = limits ? *limits : rs_default_limits();
    if (!bytes || !bounded(length, l.max_bytes)) return bad_length(out_error);
    const Limits lim{l.max_bytes, std::min(l.max_shapes, spec::MAX_SHAPES), std::min(l.max_depth, 64u)};
    const Error err = verify_block(bytes, static_cast<size_t>(length), lim, false, true);
    if (out_error) {
        *out_error = {};
        out_error->code = static_cast<int32_t>(err.code);
        out_error->byte_offset = err.byte_offset;
        std::snprintf(out_error->field_name, sizeof(out_error->field_name), "%s", err.field_name.c_str());
        std::snprintf(out_error->message, sizeof(out_error->message), "%s", err.message.c_str());
    }
    return static_cast<rs_status>(err.code);
} catch (...) {
    return bad_length(out_error);
}

rs_status rs_verify_utf8(const uint8_t* bytes, uint64_t length, uint64_t* out_bad_offset) {
    if (out_bad_offset) *out_bad_offset = 0;
    if (!bounded(length, spec::MAX_IMAGE_BYTES) || (!bytes && length)) return invalid;
    if (length == 0) return 0;
    return validate_utf8(bytes, static_cast<size_t>(length), out_bad_offset)
        ? 0 : static_cast<rs_status>(Status::ERR_INVALID_UTF8);
}

rs_status rs_open(const uint8_t* bytes, uint64_t length, const rs_limits* limits,
                  rs_block** out_frozen, rs_error* out_error) try {
    if (!out_frozen) return bad_length(out_error);
    *out_frozen = nullptr;
    const rs_limits l = limits ? *limits : rs_default_limits();
    if (!bytes || length < spec::HDR_SIZE_BYTES || !bounded(length, l.max_bytes)) return bad_length(out_error);
    Block block;
    block.bytes.assign(bytes, bytes + length);
    const auto status = rs_verify_bytes(block.bytes.data(), length, &l, out_error);
    if (status) return status;
    block.frozen = true;
    return install(std::move(block), out_frozen, out_error);
} catch (...) {
    return bad_length(out_error);
}

rs_status rs_new(uint64_t capacity, rs_block** out_local) try {
    if (!out_local) return invalid;
    *out_local = nullptr;
    if (!bounded(capacity, Limits{}.max_bytes)) return invalid;
    Block block;
    block.bytes.resize(static_cast<size_t>(std::max<uint64_t>(capacity, spec::HDR_SIZE_BYTES)));
    return install(std::move(block), out_local, nullptr);
} catch (...) {
    return invalid;
}

rs_status rs_freeze(rs_block** local_io, rs_block** out_frozen) try {
    if (!out_frozen || local_io == out_frozen) return invalid;
    *out_frozen = nullptr;
    if (!local_io) return invalid;
    std::lock_guard lock(gate);
    auto it = blocks.find(*local_io);
    if (it == blocks.end() || !it->second.refs) return invalid;
    if (!it->second.pins.empty()) return static_cast<rs_status>(Status::ERR_BORROW_ACTIVE);
    if (it->second.frozen) return invalid;
    it->second.frozen = true;
    *out_frozen = *local_io;
    *local_io = nullptr;
    return 0;
} catch (...) {
    return invalid;
}

void rs_retain(rs_block* block) try {
    std::lock_guard lock(gate);
    auto it = blocks.find(block);
    if (it != blocks.end() && it->second.refs && it->second.refs < UINT32_MAX) ++it->second.refs;
} catch (...) {}

void rs_release(rs_block* block) try {
    std::lock_guard lock(gate);
    auto it = blocks.find(block);
    if (it == blocks.end() || !it->second.refs) return;
    if (--it->second.refs == 0 && it->second.pins.empty()) blocks.erase(it);
} catch (...) {}

rs_status rs_borrow(rs_block* block, rs_view* out_view) try {
    if (!out_view) return invalid;
    *out_view = {};
    std::lock_guard lock(gate);
    auto it = blocks.find(block);
    if (it == blocks.end() || !it->second.refs || !next_pin) return invalid;
    auto& owner = it->second;
    const auto pin = next_pin++;
    owner.pins.insert(pin);
    *out_view = {owner.bytes.data(), owner.bytes.size(), pin};
    return 0;
} catch (...) {
    return invalid;
}

void rs_return(rs_block* block, const rs_view* view) try {
    if (!view) return;
    std::lock_guard lock(gate);
    auto it = blocks.find(block);
    if (it == blocks.end()) return;
    auto& owner = it->second;
    if (view->base != owner.bytes.data() || view->length != owner.bytes.size()) return;
    if (owner.pins.erase(view->generation) && !owner.refs && owner.pins.empty()) blocks.erase(it);
} catch (...) {}

} // extern "C"
