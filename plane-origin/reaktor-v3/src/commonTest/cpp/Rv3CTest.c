#include "reaktor/v3/rv3.h"

#include <assert.h>

_Static_assert(sizeof(rv3_hold) == 24, "hold layout");
_Static_assert(sizeof(rv3_attestation_candidate) == 40, "candidate layout");
_Static_assert(offsetof(rv3_attestation_candidate, at_revision) == 32, "candidate revision offset");
_Static_assert(sizeof(rv3_attestation_rank_result) == 16, "rank layout");
_Static_assert(sizeof(rv3_scope_node) == 16, "scope layout");
_Static_assert(sizeof(rv3_grant_link) == 24, "link layout");
_Static_assert(sizeof(rv3_grant_attenuation_req) == 80, "grant layout");
_Static_assert(sizeof(rv3_grant_attenuation_res) == 16, "grant result layout");
_Static_assert(sizeof(rv3_resource_entry) == 16, "resource layout");
_Static_assert(sizeof(rv3_snapshot_hold) == 32, "snapshot hold layout");
_Static_assert(sizeof(rv3_admit_request) == 64, "admission layout");
_Static_assert(offsetof(rv3_admit_request, failed_laws) == 56, "failed laws offset");

int main(void) {
    assert(rv3_abi_version() == RV3_ABI_VERSION);
    assert(rv3_spec_fingerprint() == RV3_SPEC_FINGERPRINT);
    rv3_snapshot_handle base = rv3_snapshot_create(NULL, 0, NULL, 0, NULL, 0, 42);
    rv3_snapshot_handle next = 0;
    const rv3_admit_request request = {0};
    uint32_t clause = RV3_CLAUSE_GUARD;
    assert(base != 0 && rv3_snapshot_admit(base, &request, &next, &clause) == RV3_OK);
    assert(clause == RV3_CLAUSE_VALIDITY && rv3_snapshot_revision(next) == 43);
    rv3_snapshot_release(next);
    rv3_snapshot_release(base);
    return 0;
}
