#pragma once
#include <stdint.h>
#include <span>
#include <stdexcept>
#include <vector>

namespace rffi_sdk {
// BEGIN RFD1
inline constexpr uint64_t ServiceHash = 0xf28e90691cccd775ULL;
inline constexpr uint64_t ContractHash = 0xbc83468f523923aaULL;
inline constexpr uint32_t Op_echo = 0x05abc90fu;
inline constexpr uint32_t Op_timed = 0x2c49abb9u;
inline constexpr uint32_t Op_Ze7Za9Zba = 0x76c57594u;
inline constexpr uint32_t Op_watch = 0x7bd149adu;
inline bool supported(uint32_t op) { return op == Op_echo || op == Op_Ze7Za9Zba; }
// END RFD1

using Bytes = std::vector<uint8_t>;
using View = std::span<const uint8_t>;

struct RemoteFailure : std::runtime_error {
    const uint32_t status;
    explicit RemoteFailure(uint32_t s) : std::runtime_error("RFFI remote error"), status(s) {}
};

class Binding {
    uint32_t limit;
    static void check(bool ok) {
        if (!ok) throw std::invalid_argument("invalid RFFI contract or envelope");
    }
    static void put(Bytes& dst, uint32_t word) {
        for (int i = 0; i < 4; ++i) dst.push_back(static_cast<uint8_t>(word >> (8 * i)));
    }
    static uint32_t get(View src, int offset) {
        uint32_t word = 0;
        for (int i = 0; i < 4; ++i) word |= uint32_t(src[offset+i]) << (8 * i);
        return word;
    }
    Bytes encode(uint8_t kind, uint32_t call, uint32_t value, View payload) const {
        check(call && payload.size() <= limit - 16);
        Bytes bytes{'R', 'F', kind, 0};
        bytes.reserve(16 + payload.size());
        put(bytes, call);
        put(bytes, value);
        put(bytes, static_cast<uint32_t>(payload.size()));
        bytes.insert(bytes.end(), payload.begin(), payload.end());
        return bytes;
    }
    uint32_t decode(uint8_t kind, uint32_t call, View bytes) const {
        check(call && bytes.size() >= 16 && bytes.size() <= limit);
        check(get(bytes, 0) == (0x4652u | (uint32_t(kind) << 16)) && get(bytes, 4) == call);
        check(get(bytes, 12) == bytes.size() - 16);
        return get(bytes, 8);
    }
    static void require_op(uint32_t op) {
        if (!supported(op)) throw std::domain_error("unsupported RFFI operation or required capability");
    }
public:
    Binding(uint64_t service, uint64_t contract, uint32_t max_bytes) : limit(max_bytes) {
        check(service == ServiceHash && contract == ContractHash && limit >= 64 && limit <= 16777216);
    }
    Bytes request(uint32_t op, uint32_t call, View payload) const {
        require_op(op);
        return encode(0x11, call, op, payload);
    }
    Bytes read_request(uint32_t op, uint32_t call, View frame) const {
        require_op(op);
        check(decode(0x11, call, frame) == op);
        return Bytes(frame.begin() + 16, frame.end());
    }
    Bytes answer(uint32_t call, View payload) const { return encode(0x12, call, 0, payload); }
    Bytes read_answer(uint32_t call, View frame) const {
        if (auto status = decode(0x12, call, frame)) throw RemoteFailure(status);
        return Bytes(frame.begin() + 16, frame.end());
    }
};
} // namespace rffi_sdk
