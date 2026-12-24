#include "reaktor_struct/delta.hpp"
#include "reaktor_struct/crypto.hpp"
#include "reaktor_struct/memory.hpp"

#include <cstring>

namespace reaktor::struct_v4 {

namespace {

inline Error make_err(Status code, uint64_t off, std::string msg) {
    return Error{code, off, {}, std::move(msg)};
}
inline void append_u16(std::vector<uint8_t>& v, uint16_t x) {
    v.push_back(uint8_t(x & 0xFFu));
    v.push_back(uint8_t((x >> 8) & 0xFFu));
}
inline void append_u32(std::vector<uint8_t>& v, uint32_t x) {
    for (int i = 0; i < 4; ++i) v.push_back(uint8_t((x >> (i * 8)) & 0xFFu));
}

} // namespace

std::vector<uint8_t> RsDelta::encode() const {
    std::vector<uint8_t> out;
    out.reserve(64);
    for (char c : spec::DELTA_MAGIC) out.push_back(static_cast<uint8_t>(c));
    out.insert(out.end(), base_digest.begin(), base_digest.end());
    out.insert(out.end(), new_digest.begin(), new_digest.end());
    append_u32(out, static_cast<uint32_t>(patches.size()));
    for (const auto& p : patches) {
        append_u32(out, p.offset_8b);
        append_u16(out, static_cast<uint16_t>(p.bytes.size()));
        out.insert(out.end(), p.bytes.begin(), p.bytes.end());
    }
    return out;
}

Error RsDelta::decode(const uint8_t* data, size_t len, RsDelta& out) {
    if (len < 44 || std::memcmp(data, spec::DELTA_MAGIC, 8) != 0) {
        return make_err(Status::ERR_INVALID_DELTA, 0, "Invalid RS_DELTA header");
    }
    RsDelta parsed;
    std::memcpy(parsed.base_digest.data(), data + 8, 16);
    std::memcpy(parsed.new_digest.data(), data + 24, 16);
    uint32_t cnt = load_u32(data + 40);
    size_t pos = 44;
    if (cnt > (len - pos) / 6) return make_err(Status::ERR_INVALID_DELTA, pos, "Invalid delta entry count");
    parsed.patches.reserve(cnt);
    for (uint32_t i = 0; i < cnt; ++i) {
        if (len - pos < 6) return make_err(Status::ERR_INVALID_DELTA, pos, "Truncated delta entry");
        uint32_t off8 = load_u32(data + pos);
        uint16_t plen = load_u16(data + pos + 4);
        pos += 6;
        if (plen > len - pos) return make_err(Status::ERR_INVALID_DELTA, pos, "Truncated delta payload");
        DeltaPatchEntry e;
        e.offset_8b = off8;
        e.bytes.assign(data + pos, data + pos + plen);
        parsed.patches.push_back(std::move(e));
        pos += plen;
    }
    if (pos != len) return make_err(Status::ERR_INVALID_DELTA, pos, "Trailing delta bytes");
    out = std::move(parsed);
    return {};
}

Error apply_delta_in_place(uint8_t* image, size_t len, const RsDelta& delta) {
    if (len < spec::HDR_SIZE_BYTES) return make_err(Status::ERR_INVALID_DELTA, 0, "Image too short");
    auto cur_digest = compute_block_digest128(image, len);
    if (cur_digest != delta.base_digest) {
        return make_err(Status::ERR_DIGEST_MISMATCH, spec::HDR_OFF_DIGEST, "RS_DELTA base_digest mismatch");
    }
    for (const auto& p : delta.patches) {
        uint64_t off = uint64_t(p.offset_8b) * 8ULL;
        if (off < spec::HDR_SIZE_BYTES || off > len || p.bytes.size() > len - off) {
            return make_err(Status::ERR_INVALID_DELTA, off, "RS_DELTA patch out of bounds");
        }
    }
    std::vector<uint8_t> candidate(image, image + len);
    for (const auto& p : delta.patches) {
        if (p.bytes.empty()) continue;
        uint64_t off = uint64_t(p.offset_8b) * 8ULL;
        std::memcpy(candidate.data() + off, p.bytes.data(), p.bytes.size());
    }
    auto after_digest = compute_block_digest128(candidate.data(), len);
    if (after_digest != delta.new_digest) {
        return make_err(Status::ERR_DIGEST_MISMATCH, spec::HDR_OFF_DIGEST, "RS_DELTA post-apply digest mismatch");
    }
    if ((load_u32(image + spec::HDR_OFF_FEATURES) & spec::FEAT_CANONICAL_DIGEST) != 0u) {
        std::memcpy(candidate.data() + spec::HDR_OFF_DIGEST, after_digest.data(), 16);
    }
    std::memcpy(image, candidate.data(), len);
    return {};
}

std::optional<RsDelta> RsDelta::diff(const uint8_t* old_img, size_t old_len,
                                     const uint8_t* new_img, size_t new_len) {
    if (old_len != new_len || old_len < spec::HDR_SIZE_BYTES || (old_len & 7u) != 0u) {
        return std::nullopt;
    }
    if (std::memcmp(old_img, new_img, spec::HDR_OFF_DIGEST) != 0) {
        return std::nullopt;
    }
    RsDelta out;
    size_t pos = spec::HDR_SIZE_BYTES;
    size_t total_bytes = 44;
    while (pos < new_len) {
        if (std::memcmp(old_img + pos, new_img + pos, 8) == 0) {
            pos += 8;
            continue;
        }
        size_t start = pos;
        while (pos < new_len && (pos - start) < 65520 && std::memcmp(old_img + pos, new_img + pos, 8) != 0) {
            pos += 8;
        }
        DeltaPatchEntry entry;
        entry.offset_8b = static_cast<uint32_t>(start >> 3);
        entry.bytes.assign(new_img + start, new_img + pos);
        total_bytes += 6 + entry.bytes.size();
        if (total_bytes >= new_len) return std::nullopt;
        out.patches.push_back(std::move(entry));
    }
    out.base_digest = compute_block_digest128(old_img, old_len);
    out.new_digest = compute_block_digest128(new_img, new_len);
    return out;
}

} // namespace reaktor::struct_v4
