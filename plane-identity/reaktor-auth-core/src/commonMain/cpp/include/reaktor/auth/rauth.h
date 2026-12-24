#ifndef REAKTOR_AUTH_RAUTH_H
#define REAKTOR_AUTH_RAUTH_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#define RAUTH_NOEXCEPT noexcept
#else
#define RAUTH_NOEXCEPT
#endif

#define RAUTH_ABI_VERSION 1u
#define RAUTH_SPEC_FINGERPRINT UINT64_C(0x6a6acd0c576c3f7d)
#define RAUTH_MAX_DELEGATION_DEPTH 4u
#define RAUTH_DEFAULT_FGA_MAX_DEPTH 25u
#define RAUTH_MAX_FGA_DEPTH 256u
#define RAUTH_SHA256_BYTES 32u

typedef uint32_t rauth_status;

enum rauth_status_code {
    RAUTH_OK = 0u,
    RAUTH_ERR_INVALID_ARGUMENT = 1u,
    RAUTH_ERR_DEPTH_EXCEEDED = 2u,
    RAUTH_ERR_CYCLE_DETECTED = 3u,
    RAUTH_ERR_BUFFER_TOO_SMALL = 4u,
    RAUTH_ERR_INTERNAL = 5u
};

enum rauth_principal_kind {
    RAUTH_PRINCIPAL_USER = 0u,
    RAUTH_PRINCIPAL_SERVICE = 1u,
    RAUTH_PRINCIPAL_AGENT = 2u,
    RAUTH_PRINCIPAL_DEVICE = 3u,
    RAUTH_PRINCIPAL_ACTOR = 4u,
    RAUTH_PRINCIPAL_COUNT = 5u
};

enum rauth_deny_reason {
    RAUTH_DENY_NONE = 0u,
    RAUTH_DENY_UNAUTHENTICATED = 1u,
    RAUTH_DENY_PRINCIPAL_KIND = 2u,
    RAUTH_DENY_TENANT_MISMATCH = 3u,
    RAUTH_DENY_RESOURCE_MISMATCH = 4u,
    RAUTH_DENY_CAPABILITY_MISSING = 5u,
    RAUTH_DENY_CEILING_EXCEEDED = 6u,
    RAUTH_DENY_DELEGATION_DEPTH = 7u,
    RAUTH_DENY_MAY_ACT = 8u,
    RAUTH_DENY_AUDIENCE_MISMATCH = 9u,
    RAUTH_DENY_EXPIRY_EXCEEDED = 10u
};

enum rauth_fga_subject_kind {
    RAUTH_FGA_SUBJECT_OBJECT = 0u,
    RAUTH_FGA_SUBJECT_WILDCARD = 1u,
    RAUTH_FGA_SUBJECT_USERSET = 2u
};

enum rauth_fga_rewrite_kind {
    RAUTH_FGA_REWRITE_DIRECT = 0u,
    RAUTH_FGA_REWRITE_COMPUTED = 1u,
    RAUTH_FGA_REWRITE_FROM = 2u,
    RAUTH_FGA_REWRITE_UNION = 3u,
    RAUTH_FGA_REWRITE_INTERSECTION = 4u,
    RAUTH_FGA_REWRITE_EXCLUSION = 5u
};

enum rauth_fga_verdict {
    RAUTH_FGA_DENIED = 0u,
    RAUTH_FGA_ALLOWED = 1u,
    RAUTH_FGA_CYCLE = 2u,
    RAUTH_FGA_DEPTH_EXCEEDED = 3u,
    RAUTH_FGA_UNDEFINED = 4u
};

typedef struct rauth_resource_ref {
    const char *type;
    const char *id;
    const char *app_id;
    const char *tenant_id;
    const char *context_id;
} rauth_resource_ref;

typedef struct rauth_delegation_check {
    uint32_t prior_depth;
    uint32_t subject_kind;
    uint32_t actor_kind;
    uint32_t has_may_act;
    uint32_t may_act_allowed;
    int32_t may_act_max_depth;
    uint32_t audience_matched;
    int64_t parent_exp_ms;
    int64_t now_ms;
    int64_t requested_ttl_ms;
} rauth_delegation_check;

typedef struct rauth_delegation_result {
    uint32_t allowed;
    uint32_t deny_reason;
    uint32_t next_depth;
    int64_t effective_exp_ms;
} rauth_delegation_result;

typedef struct rauth_fga_tuple {
    uint32_t target_obj;
    uint32_t relation;
    uint32_t subject_kind;
    uint32_t subject_obj;
    uint32_t subject_type;
    uint32_t subject_relation;
} rauth_fga_tuple;

typedef struct rauth_fga_rule {
    uint32_t relation;
    uint32_t kind;
    uint32_t arg_a;
    uint32_t arg_b;
} rauth_fga_rule;

uint32_t rauth_abi_version(void) RAUTH_NOEXCEPT;
uint64_t rauth_spec_fingerprint(void) RAUTH_NOEXCEPT;

/* Text inputs are NUL-terminated UTF-8. Optional fields alone may be NULL. */
rauth_status rauth_capability_covers(
    const char *held,
    const char *required,
    uint32_t *covered
) RAUTH_NOEXCEPT;

rauth_status rauth_capability_meet(
    const char *left,
    const char *right,
    char *out_buf,
    size_t out_cap,
    size_t *out_len,
    uint32_t *has_meet
) RAUTH_NOEXCEPT;

rauth_status rauth_ceiling_covers(
    const char *const *scopes,
    size_t scope_count,
    const char *permission,
    uint32_t *covered
) RAUTH_NOEXCEPT;

/* The output is a sequence of NUL-terminated scopes. out_len counts the terminators. */
rauth_status rauth_ceiling_narrow(
    const char *const *left_scopes,
    size_t left_count,
    const char *const *right_scopes,
    size_t right_count,
    char *out_buf,
    size_t out_cap,
    size_t *out_len
) RAUTH_NOEXCEPT;

rauth_status rauth_resource_matches(
    const rauth_resource_ref *bound_list,
    size_t bound_count,
    const char *const *capabilities,
    size_t capability_count,
    const char *ctx_app_id,
    const char *ctx_tenant_id,
    const char *ctx_context_id,
    const rauth_resource_ref *required,
    uint32_t *matched
) RAUTH_NOEXCEPT;

rauth_status rauth_check_delegation(
    const rauth_delegation_check *request,
    rauth_delegation_result *result
) RAUTH_NOEXCEPT;

/* Unresolved membership cannot establish an exclusion. Nonpositive max_depth requests the default. */
rauth_status rauth_fga_check(
    const rauth_fga_rule *rules,
    size_t rule_count,
    const rauth_fga_tuple *tuples,
    size_t tuple_count,
    uint32_t target_obj,
    uint32_t relation,
    uint32_t subject_obj,
    uint32_t subject_type,
    int32_t max_depth,
    uint32_t *verdict
) RAUTH_NOEXCEPT;

/* SHA-256 of canonical policy bytes. The caller provides RAUTH_SHA256_BYTES bytes of output. */
rauth_status rauth_policy_digest(const uint8_t *input, size_t input_len, uint8_t *out) RAUTH_NOEXCEPT;

#ifdef __cplusplus
}
#endif

#undef RAUTH_NOEXCEPT
#endif
