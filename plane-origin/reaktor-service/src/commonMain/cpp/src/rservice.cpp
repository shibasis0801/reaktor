#include "reaktor/service/rservice.h"

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <expected>
#include <span>

namespace reaktor::service {
namespace {

template <class T>
using Result = std::expected<T, rservice_status>;

constexpr std::array<std::uint32_t, 4> kRefusals{408, 429, 501, 503};

constexpr std::array<std::uint32_t, 5> kNeedsAPerson{
    RSERVICE_EFFECT_PRODUCTION_REVERSIBLE_WRITE, RSERVICE_EFFECT_CREDENTIAL_WRITE, RSERVICE_EFFECT_DATA_MIGRATION,
    RSERVICE_EFFECT_DESTRUCTIVE, RSERVICE_EFFECT_UNKNOWN_REMOTE_EFFECT};

/* What Unicode table 3-7 allows after a lead byte: the range of the next byte and how many bytes follow. */
struct Lead {
    std::uint8_t low;
    std::uint8_t high;
    std::size_t following;
};

constexpr Result<Lead> lead(std::uint8_t byte) noexcept {
    if (byte >= 0xC2 && byte <= 0xDF) return Lead{0x80, 0xBF, 1};
    if (byte == 0xE0) return Lead{0xA0, 0xBF, 2};
    if ((byte >= 0xE1 && byte <= 0xEC) || byte == 0xEE || byte == 0xEF) return Lead{0x80, 0xBF, 2};
    if (byte == 0xED) return Lead{0x80, 0x9F, 2};
    if (byte == 0xF0) return Lead{0x90, 0xBF, 3};
    if (byte >= 0xF1 && byte <= 0xF3) return Lead{0x80, 0xBF, 3};
    if (byte == 0xF4) return Lead{0x80, 0x8F, 3};
    return std::unexpected(RSERVICE_INVALID_ARGUMENT);
}

constexpr bool well_formed(std::span<const std::uint8_t> bytes) noexcept {
    std::size_t at = 0;
    while (at < bytes.size()) {
        const std::uint8_t byte = bytes[at++];
        if (byte < 0x80) continue;
        const auto sequence = lead(byte);
        if (!sequence || bytes.size() - at < sequence->following) return false;
        if (bytes[at] < sequence->low || bytes[at] > sequence->high) return false;
        for (std::size_t next = 1; next < sequence->following; ++next) {
            if ((bytes[at + next] & 0xC0U) != 0x80U) return false;
        }
        at += sequence->following;
    }
    return true;
}

constexpr std::uint32_t fnv1a(std::span<const std::uint8_t> bytes) noexcept {
    std::uint32_t hash = RSERVICE_FNV_OFFSET_BASIS;
    for (const std::uint8_t byte : bytes) {
        hash ^= byte;
        hash *= RSERVICE_FNV_PRIME;
    }
    return hash;
}

Result<std::uint32_t> op_id(const std::uint8_t *utf8, std::uint32_t length) noexcept {
    if (utf8 == nullptr && length != 0) return std::unexpected(RSERVICE_INVALID_ARGUMENT);
    const std::span<const std::uint8_t> bytes(utf8, length);
    if (!well_formed(bytes)) return std::unexpected(RSERVICE_INVALID_ARGUMENT);
    return fnv1a(bytes);
}

constexpr std::uint32_t classify(std::uint32_t status) noexcept {
    if (status >= 200 && status <= 299) return RSERVICE_OUTCOME_SUCCESS;
    if (std::ranges::find(kRefusals, status) != kRefusals.end()) return RSERVICE_OUTCOME_FAILURE;
    if (status >= 400 && status <= 499) return RSERVICE_OUTCOME_REJECTION;
    return RSERVICE_OUTCOME_UNKNOWN;
}

constexpr Result<std::uint32_t> may_retry(std::uint32_t kind, std::uint32_t status, std::uint32_t not_executed,
                                          std::uint32_t retriable) noexcept {
    if (kind > RSERVICE_KIND_CONTRACT_DRIFT || not_executed > 1 || retriable > 1) {
        return std::unexpected(RSERVICE_INVALID_ARGUMENT);
    }
    if (kind == RSERVICE_KIND_UNAVAILABLE) return (status != 501 && (not_executed == 1 || retriable == 1)) ? 1U : 0U;
    if (kind == RSERVICE_KIND_OUTCOME_UNKNOWN) return retriable;
    return 0U;
}

constexpr bool admits(std::uint32_t exposure, std::uint32_t effect) noexcept {
    if (exposure == RSERVICE_EXPOSURE_READ) {
        return effect == RSERVICE_EFFECT_READ_ONLY || effect == RSERVICE_EFFECT_LIVE_READ;
    }
    if (exposure == RSERVICE_EXPOSURE_ACT) return std::ranges::find(kNeedsAPerson, effect) == kNeedsAPerson.end();
    return true;
}

constexpr Result<std::uint32_t> visibility(std::uint32_t exposure, std::uint32_t effect) noexcept {
    if (exposure > RSERVICE_EXPOSURE_ACT || effect >= RSERVICE_EFFECT_COUNT) {
        return std::unexpected(RSERVICE_INVALID_ARGUMENT);
    }
    if (!admits(exposure, effect)) return RSERVICE_VISIBILITY_REFUSED;
    if (exposure == RSERVICE_EXPOSURE_HIDDEN) return RSERVICE_VISIBILITY_UNLISTED;
    if (exposure == RSERVICE_EXPOSURE_CONFIRM) return RSERVICE_VISIBILITY_CONFIRMED;
    return RSERVICE_VISIBILITY_CALLABLE;
}

rservice_status emit(const Result<std::uint32_t> &result, std::uint32_t *out) noexcept {
    if (out == nullptr) return RSERVICE_INVALID_ARGUMENT;
    if (!result) return result.error();
    *out = *result;
    return RSERVICE_OK;
}

static_assert(fnv1a({}) == RSERVICE_FNV_OFFSET_BASIS);
static_assert(classify(503) == RSERVICE_OUTCOME_FAILURE && classify(404) == RSERVICE_OUTCOME_REJECTION);

}  // namespace
}  // namespace reaktor::service

using namespace reaktor::service;

uint32_t rservice_abi_version(void) noexcept { return RSERVICE_ABI_VERSION; }

uint64_t rservice_spec_fingerprint(void) noexcept { return RSERVICE_SPEC_FINGERPRINT; }

rservice_status rservice_op_id(const uint8_t *utf8, uint32_t length, uint32_t *op_id_out) noexcept {
    return emit(op_id(utf8, length), op_id_out);
}

rservice_status rservice_classify(uint32_t status, uint32_t *outcome) noexcept {
    return emit(classify(status), outcome);
}

rservice_status rservice_may_retry(uint32_t kind, uint32_t status, uint32_t not_executed, uint32_t retriable,
                                   uint32_t *allowed) noexcept {
    return emit(may_retry(kind, status, not_executed, retriable), allowed);
}

rservice_status rservice_mcp_visibility(uint32_t exposure, uint32_t effect, uint32_t *visibility_out) noexcept {
    return emit(visibility(exposure, effect), visibility_out);
}
