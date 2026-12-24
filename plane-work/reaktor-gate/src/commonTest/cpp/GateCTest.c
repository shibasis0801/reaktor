#include "reaktor/gate/rgate.h"

int main(void) {
    uint32_t result = 99;
    if (rgate_abi_version() != RGATE_ABI_VERSION || rgate_spec_fingerprint() == 0) return 1;
    if (rgate_covers(RGATE_EFFECT_LIVE_READ, RGATE_EFFECT_READ_ONLY, &result) != RGATE_OK || result != 1) return 2;
    if (rgate_covers(RGATE_EFFECT_LIVE_READ, RGATE_EFFECT_SOURCE_WRITE, &result) != RGATE_OK || result != 0) return 3;
    if (rgate_covers(UINT32_MAX, RGATE_EFFECT_READ_ONLY, &result) != RGATE_INVALID_ARGUMENT || result != 0) return 4;
    if (rgate_covers(RGATE_EFFECT_READ_ONLY, RGATE_EFFECT_READ_ONLY, 0) != RGATE_INVALID_ARGUMENT) return 5;
    return 0;
}
