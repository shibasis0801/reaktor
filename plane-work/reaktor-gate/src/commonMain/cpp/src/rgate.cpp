#include "reaktor/gate/rgate.h"

#include <cstddef>
#include <iterator>
#include "gate_tables.hpp"

namespace {

using namespace reaktor::gate;

static_assert(sizeof(rgate_seat_policy) == 16);
static_assert(offsetof(rgate_seat_policy, prohibited) == 12);

constexpr std::uint32_t all_effects = (1u << std::size(coverage)) - 1u;

constexpr bool covers(std::uint32_t higher, std::uint32_t lower) noexcept {
    return (coverage[higher] & (1u << lower)) != 0u;
}

constexpr bool valid(const rgate_seat_policy &policy) noexcept {
    return policy.mode < std::size(seat_rules) && policy.allow < std::size(coverage) &&
        policy.ask < std::size(coverage) && (policy.prohibited & ~all_effects) == 0u;
}

constexpr std::uint32_t access(const rgate_seat_policy &policy, std::uint32_t effect) noexcept {
    if ((coverage[effect] & policy.prohibited) != 0u) return RGATE_ACCESS_REFUSED;
    switch (seat_rules[policy.mode]) {
        case 0: return RGATE_ACCESS_ALLOWED;
        case 1:
            if (covers(policy.allow, effect)) return RGATE_ACCESS_ALLOWED;
            if (covers(policy.ask, effect)) return RGATE_ACCESS_ASK;
            return RGATE_ACCESS_REFUSED;
        case 2: return covers(RGATE_EFFECT_READ_ONLY, effect) ? RGATE_ACCESS_ALLOWED : RGATE_ACCESS_REFUSED;
        default: return RGATE_ACCESS_REFUSED;
    }
}

} // namespace

uint32_t rgate_abi_version(void) noexcept {
    return RGATE_ABI_VERSION;
}

uint64_t rgate_spec_fingerprint(void) noexcept {
    return reaktor::gate::spec_fingerprint;
}

rgate_status rgate_covers(uint32_t higher, uint32_t lower, uint32_t *covered) noexcept {
    if (covered == nullptr || higher >= std::size(coverage) || lower >= std::size(coverage)) {
        return RGATE_INVALID_ARGUMENT;
    }
    *covered = covers(higher, lower) ? 1u : 0u;
    return RGATE_OK;
}

rgate_status rgate_decide(
    const rgate_seat_policy *policy, uint32_t effect, uint32_t production_action,
    uint32_t caller_proof, uint32_t verified, uint32_t *decision
) noexcept {
    if (policy == nullptr || decision == nullptr || !valid(*policy) || effect >= std::size(coverage) ||
        production_action >= std::size(required_evidence) || caller_proof >= std::size(proof_evidence) ||
        verified > 1u) {
        return RGATE_INVALID_ARGUMENT;
    }
    const auto seat_result = access(*policy, effect);
    const auto required = required_evidence[production_action];
    const auto proof = verified == 1u ? proof_evidence[caller_proof] : 0u;
    *decision = seat_result;
    if (seat_result != RGATE_ACCESS_REFUSED && (seat_result == RGATE_ACCESS_ASK || required != 0u)) {
        *decision = proof >= (required == 0u ? 1u : required) ? RGATE_ACCESS_ALLOWED : RGATE_ACCESS_ASK;
    }
    return RGATE_OK;
}

rgate_status rgate_approval_step(uint32_t state, uint32_t event, uint32_t *next_state) noexcept {
    if (next_state == nullptr || state >= std::size(approval_steps) || event >= std::size(approval_steps[0])) {
        return RGATE_INVALID_ARGUMENT;
    }
    const auto next = approval_steps[state][event];
    if (next < 0) return RGATE_NO_TRANSITION;
    *next_state = static_cast<uint32_t>(next);
    return RGATE_OK;
}
