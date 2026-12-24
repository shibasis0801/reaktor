#include "reaktor/auth/rauth.h"

_Static_assert(sizeof(void *) == 8, "64-bit Panama ABI");
_Static_assert(sizeof(rauth_resource_ref) == 40, "resource ABI");
_Static_assert(sizeof(rauth_delegation_check) == 56, "delegation request ABI");
_Static_assert(offsetof(rauth_delegation_check, parent_exp_ms) == 32, "delegation timestamp ABI");
_Static_assert(sizeof(rauth_delegation_result) == 24, "delegation result ABI");
_Static_assert(sizeof(rauth_fga_rule) == 16 && sizeof(rauth_fga_tuple) == 24, "FGA ABI");

int main(void) {
    uint32_t covered = 1;
    if (rauth_abi_version() != RAUTH_ABI_VERSION || rauth_spec_fingerprint() != RAUTH_SPEC_FINGERPRINT) return 1;
    if (rauth_capability_covers("*:read", "doc:write", &covered) != RAUTH_OK || covered) return 2;
    return 0;
}
