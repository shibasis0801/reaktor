#ifndef REAKTOR_V3_RV3_H
#define REAKTOR_V3_RV3_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#define RV3_NOEXCEPT noexcept
#else
#define RV3_NOEXCEPT
#endif

#define RV3_ABI_VERSION 1u
#define RV3_SPEC_FINGERPRINT UINT64_C(0xfe2a309b8cfb4809)

typedef uint32_t rv3_status;

enum rv3_status_code {
    RV3_OK = 0u,
    RV3_ERR_INVALID_ARGUMENT = 1u,
    RV3_ERR_CAPACITY_EXCEEDED = 2u,
    RV3_ERR_CYCLE_DETECTED = 3u,
    RV3_ERR_INVALID_HOLD = 4u,
    RV3_ERR_AUTHORITY_DENIED = 5u,
    RV3_ERR_LAW_DENIED = 6u,
    RV3_ERR_INTERNAL = 7u
};

enum rv3_state {
    RV3_STATE_PROPOSED = 0u,
    RV3_STATE_CONDITIONAL = 1u,
    RV3_STATE_ACTIVE = 2u,
    RV3_STATE_DISCHARGED = 3u,
    RV3_STATE_VIOLATED = 4u,
    RV3_STATE_RELEASED = 5u,
    RV3_STATE_CANCELLED = 6u,
    RV3_STATE_DECLINED = 7u
};

enum rv3_clause {
    RV3_CLAUSE_VALIDITY = 0u,
    RV3_CLAUSE_FRESHNESS = 1u,
    RV3_CLAUSE_AUTHORITY = 2u,
    RV3_CLAUSE_LEASE = 3u,
    RV3_CLAUSE_GUARD = 4u
};

enum rv3_truth {
    RV3_TRUTH_HOLDS = 0u,
    RV3_TRUTH_FAILS = 1u,
    RV3_TRUTH_UNKNOWN = 2u
};

enum rv3_independence {
    RV3_INDEP_SELF = 0u,
    RV3_INDEP_RELATED = 1u,
    RV3_INDEP_INDEPENDENT = 2u,
    RV3_INDEP_MECHANICAL = 3u
};

enum rv3_right_bit {
    RV3_RIGHT_WRITE = 1u << 0,
    RV3_RIGHT_DECIDE = 1u << 1,
    RV3_RIGHT_ACCEPT = 1u << 2,
    RV3_RIGHT_RESERVE = 1u << 3,
    RV3_RIGHT_ACT_FOR = 1u << 4,
    RV3_RIGHT_ATTEST = 1u << 5,
    RV3_RIGHT_READ = 1u << 6
};

enum rv3_grant_reason {
    RV3_GRANT_OK = 0u,
    RV3_GRANT_RIGHTS_ESCALATION = 1u,
    RV3_GRANT_SCOPE_ESCAPE = 2u,
    RV3_GRANT_EXPIRY_ESCALATION = 3u,
    RV3_GRANT_RULE_RELAXATION = 4u,
    RV3_GRANT_NEGATIVE_BUDGET = 5u,
    RV3_GRANT_BUDGET_EXCEEDED = 6u,
    RV3_GRANT_PARENT_NOT_LIVE = 7u
};

enum rv3_failed_law {
    RV3_FAIL_FRESHNESS = 1u << RV3_CLAUSE_FRESHNESS,
    RV3_FAIL_AUTHORITY = 1u << RV3_CLAUSE_AUTHORITY,
    RV3_FAIL_LEASE = 1u << RV3_CLAUSE_LEASE,
    RV3_FAIL_GUARD = 1u << RV3_CLAUSE_GUARD
};

#define RV3_NO_PARENT INT64_MIN

enum rv3_grant_link_flag {
    RV3_GRANT_REVOKED = 1u,
    RV3_GRANT_CONDITION_FAILED = 2u
};

typedef struct rv3_hold {
    int64_t amount;
    int64_t from;
    int64_t until;
} rv3_hold;

typedef struct rv3_attestation_candidate {
    int32_t slot;
    uint32_t stored_independence;
    uint32_t rederived_independence;
    uint32_t verdict;
    uint32_t withdrawn;
    uint32_t stale;
    uint32_t verifier_eligible;
    int64_t at_revision;
} rv3_attestation_candidate;

typedef struct rv3_attestation_rank_result {
    uint32_t verdict;
    uint32_t effective_independence;
    int32_t winning_slot;
    uint32_t found;
} rv3_attestation_rank_result;

typedef struct rv3_scope_node {
    int32_t id;
    int64_t parent_id;
} rv3_scope_node;

typedef struct rv3_grant_link {
    int32_t id;
    uint32_t flags;
    int64_t parent_id;
    int64_t expiry;
} rv3_grant_link;

typedef struct rv3_grant_attenuation_req {
    uint32_t parent_rights_mask;
    uint32_t child_rights_mask;
    uint32_t parent_live;
    uint32_t scope_within;
    uint32_t parent_rule_is_authority;
    uint32_t rules_equal;
    int64_t parent_expiry;
    int64_t child_expiry;
    int64_t parent_budget;
    int64_t parent_spent;
    int64_t live_children_budget_sum;
    int64_t dead_children_spend_sum;
    int64_t child_requested_budget;
} rv3_grant_attenuation_req;

typedef struct rv3_grant_attenuation_res {
    uint32_t allowed;
    uint32_t reason;
    int64_t remaining_budget;
} rv3_grant_attenuation_res;

typedef struct rv3_resource_entry {
    int32_t id;
    int64_t capacity;
} rv3_resource_entry;

typedef struct rv3_snapshot_hold {
    int32_t resource_id;
    int32_t commitment_state;
    int64_t amount;
    int64_t from;
    int64_t until;
} rv3_snapshot_hold;

typedef struct rv3_admit_request {
    int64_t now;
    const rv3_scope_node *scope_writes;
    size_t scope_write_count;
    const rv3_resource_entry *resource_writes;
    size_t resource_write_count;
    const rv3_snapshot_hold *hold_writes;
    size_t hold_write_count;
    uint32_t failed_laws;
} rv3_admit_request;

/* A nonzero token owns one reference. Each retain returns a distinct token. */
typedef uint64_t rv3_snapshot_handle;

uint32_t rv3_abi_version(void) RV3_NOEXCEPT;
uint64_t rv3_spec_fingerprint(void) RV3_NOEXCEPT;

/* Peak load over [from, until), clamped at capacity with out_exceeded set on overflow. */
rv3_status rv3_sweep_peak_load(
    const rv3_hold *holds,
    size_t hold_count,
    int64_t from,
    int64_t until,
    int64_t capacity,
    int64_t *out_peak,
    uint32_t *out_exceeded
) RV3_NOEXCEPT;

/* Positive hold validation: amount > 0 && from < until */
rv3_status rv3_validate_hold(
    int64_t amount,
    int64_t from,
    int64_t until,
    uint32_t *out_valid
) RV3_NOEXCEPT;

/* Attestation ranking using minOf(stored, reDerived) and tie-breaking (effective, atRevision, slot). */
rv3_status rv3_attestation_rank(
    const rv3_attestation_candidate *candidates,
    size_t candidate_count,
    uint32_t min_independence,
    uint32_t require_fresh,
    rv3_attestation_rank_result *out
) RV3_NOEXCEPT;

/* Grant attenuation and live-chain budget ceiling enforcement. */
rv3_status rv3_grant_attenuate(
    const rv3_grant_attenuation_req *req,
    rv3_grant_attenuation_res *res
) RV3_NOEXCEPT;

/* Every link to a root must exist, be unexpired, unrevoked and pass its condition. */
rv3_status rv3_grant_chain_live(
    const rv3_grant_link *links,
    size_t link_count,
    int32_t head_id,
    int64_t now,
    uint32_t *out_live
) RV3_NOEXCEPT;

/* Cycle-free scope graph verification and within(scope, ancestor) traversal. */
rv3_status rv3_scope_cycle_check(
    const rv3_scope_node *nodes,
    size_t node_count,
    uint32_t *out_has_cycle
) RV3_NOEXCEPT;

rv3_status rv3_scope_within(
    const rv3_scope_node *nodes,
    size_t node_count,
    int32_t scope_id,
    int32_t ancestor_id,
    uint32_t *out_within
) RV3_NOEXCEPT;

/* Inputs are copied. A zero result indicates invalid buffers or allocation failure. */
rv3_snapshot_handle rv3_snapshot_create(
    const rv3_scope_node *scopes,
    size_t scope_count,
    const rv3_resource_entry *resources,
    size_t resource_count,
    const rv3_snapshot_hold *holds,
    size_t hold_count,
    uint64_t revision
) RV3_NOEXCEPT;

/* Operations may race release. A stale token stays invalid. */
rv3_snapshot_handle rv3_snapshot_retain(rv3_snapshot_handle handle) RV3_NOEXCEPT;
void rv3_snapshot_release(rv3_snapshot_handle handle) RV3_NOEXCEPT;
uint64_t rv3_snapshot_revision(rv3_snapshot_handle handle) RV3_NOEXCEPT;

rv3_status rv3_snapshot_admit(
    rv3_snapshot_handle base,
    const rv3_admit_request *request,
    rv3_snapshot_handle *out_next,
    uint32_t *out_refusal_clause
) RV3_NOEXCEPT;

#ifdef __cplusplus
}
#endif

#undef RV3_NOEXCEPT
#endif
