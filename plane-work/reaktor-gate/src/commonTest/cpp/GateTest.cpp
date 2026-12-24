#include "reaktor/gate/rgate.h"
#include <cstdint>

int main() {
    rgate_seat_policy policy{RGATE_SEAT_FULL_ACCESS, RGATE_EFFECT_READ_ONLY, RGATE_EFFECT_READ_ONLY, 0};
    std::uint32_t result = 99;
    constexpr auto effect = RGATE_EFFECT_NON_PRODUCTION_WRITE;
    constexpr auto action = RGATE_PRODUCTION_APP_STORE_RELEASE;
    constexpr auto hardware = RGATE_PROOF_DESKTOP_TOUCH_ID;
    if (rgate_decide(&policy, effect, action, hardware, 0, &result) != RGATE_OK || result != RGATE_ACCESS_ASK) return 1;
    if (rgate_decide(&policy, effect, action, hardware, 1, &result) != RGATE_OK || result != RGATE_ACCESS_ALLOWED) return 2;
    if (rgate_decide(&policy, effect, action, hardware, 2, &result) != RGATE_INVALID_ARGUMENT || result != 0) return 3;
    if (rgate_decide(nullptr, effect, action, hardware, 1, &result) != RGATE_INVALID_ARGUMENT) return 4;
    policy.prohibited = 1u << RGATE_EFFECT_LIVE_READ;
    if (rgate_decide(&policy, effect, action, hardware, 1, &result) != RGATE_OK || result != RGATE_ACCESS_REFUSED) return 5;
    if (rgate_approval_step(RGATE_STATE_APPROVED, RGATE_EVENT_USE, &result) != RGATE_OK || result != RGATE_STATE_USED) return 6;
    if (rgate_approval_step(result, RGATE_EVENT_USE, &result) != RGATE_NO_TRANSITION || result != RGATE_STATE_USED) return 7;
    return 0;
}
