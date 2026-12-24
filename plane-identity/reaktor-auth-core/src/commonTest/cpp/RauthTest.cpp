#include "reaktor/auth/rauth.h"

#include <cassert>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

namespace {

void test_abi_and_fingerprint() {
    assert(rauth_abi_version() == RAUTH_ABI_VERSION);
    assert(rauth_spec_fingerprint() == RAUTH_SPEC_FINGERPRINT);
}

void test_trap1_wildcard_read_never_escalates() {
    uint32_t cov = 99;
    assert(rauth_capability_covers("*:read", "billing:read", &cov) == RAUTH_OK && cov == 1);
    assert(rauth_capability_covers("*:read", "billing:write", &cov) == RAUTH_OK && cov == 0);
    assert(rauth_capability_covers("*:read", "billing:admin", &cov) == RAUTH_OK && cov == 0);
    assert(rauth_capability_covers("*:read", "*", &cov) == RAUTH_OK && cov == 0);
    assert(rauth_capability_covers("*:read", "*:*", &cov) == RAUTH_OK && cov == 0);
    assert(rauth_capability_covers("*:*", "billing:admin", &cov) == RAUTH_OK && cov == 1);
    assert(rauth_capability_covers("*", "billing:admin@env:prod", &cov) == RAUTH_OK && cov == 1);
    assert(rauth_capability_covers("data:write@env:dev", "data:read@env:dev/store:main", &cov) == RAUTH_OK && cov == 1);
    assert(rauth_capability_covers("data:write@env:dev/store:main", "data:read@env:dev", &cov) == RAUTH_OK && cov == 0);

    char buf[128];
    size_t len = 0;
    uint32_t has_meet = 0;
    assert(rauth_capability_meet("*:read", "billing:write@env:prod", buf, sizeof(buf), &len, &has_meet) == RAUTH_OK);
    assert(has_meet == 1);
    assert(std::string(buf, len) == "billing:read@env:prod");

    const char *ceil_read[] = {"*:read"};
    assert(rauth_ceiling_covers(ceil_read, 1, "billing:write", &cov) == RAUTH_OK && cov == 0);
    assert(rauth_ceiling_covers(ceil_read, 1, "billing:read", &cov) == RAUTH_OK && cov == 1);

    const char *ceil_scoped_star[] = {"*@env:dev"};
    assert(rauth_ceiling_covers(ceil_scoped_star, 1, "billing:write@env:prod", &cov) == RAUTH_OK && cov == 0);
    assert(rauth_ceiling_covers(ceil_scoped_star, 1, "billing:write@env:dev", &cov) == RAUTH_OK && cov == 1);
}

void test_trap2_resource_matcher_enforces_type_and_id() {
    rauth_resource_ref bound{"document", "doc-1", "app-a", "tenant-a", nullptr};
    rauth_resource_ref req_match{"document", "doc-1", "app-a", "tenant-a", nullptr};
    rauth_resource_ref req_wrong_id{"document", "doc-2", "app-a", "tenant-a", nullptr};
    rauth_resource_ref req_wrong_type{"secret", "doc-1", "app-a", "tenant-a", nullptr};
    rauth_resource_ref req_wrong_tenant{"document", "doc-1", "app-a", "tenant-b", nullptr};

    uint32_t matched = 99;
    assert(rauth_resource_matches(&bound, 1, nullptr, 0, "app-a", "tenant-a", nullptr, &req_match, &matched) == RAUTH_OK && matched == 1);
    assert(rauth_resource_matches(&bound, 1, nullptr, 0, "app-a", "tenant-a", nullptr, &req_wrong_id, &matched) == RAUTH_OK && matched == 0);
    assert(rauth_resource_matches(&bound, 1, nullptr, 0, "app-a", "tenant-a", nullptr, &req_wrong_type, &matched) == RAUTH_OK && matched == 0);
    assert(rauth_resource_matches(&bound, 1, nullptr, 0, "app-a", "tenant-a", nullptr, &req_wrong_tenant, &matched) == RAUTH_OK && matched == 0);
    assert(rauth_resource_matches(nullptr, 0, nullptr, 0, "app-a", "tenant-a", nullptr, &req_match, &matched) == RAUTH_OK && matched == 0);

    const char *caps[] = {"files:read@env:prod/document:doc-1"};
    assert(rauth_resource_matches(nullptr, 0, caps, 1, "app-a", "tenant-a", nullptr, &req_match, &matched) == RAUTH_OK && matched == 1);
    assert(rauth_resource_matches(nullptr, 0, caps, 1, "app-a", "tenant-a", nullptr, &req_wrong_id, &matched) == RAUTH_OK && matched == 0);
}

void test_trap3_and_trap4_delegation_and_ceiling_narrowing() {
    rauth_delegation_check ok_req{
        .prior_depth = 3,
        .subject_kind = RAUTH_PRINCIPAL_AGENT,
        .actor_kind = RAUTH_PRINCIPAL_SERVICE,
        .has_may_act = 1,
        .may_act_allowed = 1,
        .may_act_max_depth = 4,
        .audience_matched = 1,
        .parent_exp_ms = 5000,
        .now_ms = 1000,
        .requested_ttl_ms = 10000
    };
    rauth_delegation_result res{};
    assert(rauth_check_delegation(&ok_req, &res) == RAUTH_OK);
    assert(res.allowed == 1);
    assert(res.next_depth == 4);
    assert(res.effective_exp_ms == 5000);

    rauth_delegation_check too_deep = ok_req;
    too_deep.prior_depth = 4;
    assert(rauth_check_delegation(&too_deep, &res) == RAUTH_OK);
    assert(res.allowed == 0 && res.deny_reason == RAUTH_DENY_DELEGATION_DEPTH);

    rauth_delegation_check denied_may_act = ok_req;
    denied_may_act.may_act_allowed = 0;
    assert(rauth_check_delegation(&denied_may_act, &res) == RAUTH_OK);
    assert(res.allowed == 0 && res.deny_reason == RAUTH_DENY_MAY_ACT);

    rauth_delegation_check bad_aud = ok_req;
    bad_aud.audience_matched = 0;
    assert(rauth_check_delegation(&bad_aud, &res) == RAUTH_OK);
    assert(res.allowed == 0 && res.deny_reason == RAUTH_DENY_AUDIENCE_MISMATCH);

    rauth_delegation_check bad_kind = ok_req;
    bad_kind.subject_kind = 99;
    assert(rauth_check_delegation(&bad_kind, &res) == RAUTH_OK);
    assert(res.allowed == 0 && res.deny_reason == RAUTH_DENY_PRINCIPAL_KIND);

    const char *parent_ceil[] = {"data:write@env:dev", "metrics:read"};
    const char *child_ceil[] = {"data:admin@env:dev/store:s1", "billing:admin"};
    char narrowed[256];
    size_t len = 0;
    assert(rauth_ceiling_narrow(parent_ceil, 2, child_ceil, 2, narrowed, sizeof(narrowed), &len) == RAUTH_OK);
    assert(len == std::strlen("data:write@env:dev/store:s1") + 1);
    assert(std::string(narrowed) == "data:write@env:dev/store:s1");
}

void test_fga_cycle_safe_evaluation() {
    // Relation 1 = member (direct), Relation 2 = viewer (computed -> 1), Relation 3 = loop_a -> 4, Relation 4 = loop_b -> 3
    // Relation 5 = allowed_not_blocked (exclusion: 2 but not 6), Relation 6 = blocked (direct)
    const rauth_fga_rule rules[] = {
        {1, RAUTH_FGA_REWRITE_DIRECT, 0, 0},
        {2, RAUTH_FGA_REWRITE_COMPUTED, 1, 0},
        {3, RAUTH_FGA_REWRITE_COMPUTED, 4, 0},
        {4, RAUTH_FGA_REWRITE_COMPUTED, 3, 0},
        {5, RAUTH_FGA_REWRITE_EXCLUSION, 2, 6},
        {6, RAUTH_FGA_REWRITE_DIRECT, 0, 0}
    };
    const rauth_fga_tuple tuples[] = {
        {100, 1, RAUTH_FGA_SUBJECT_OBJECT, 42, 1, 0},
        {100, 6, RAUTH_FGA_SUBJECT_OBJECT, 99, 1, 0}
    };
    uint32_t verdict = 99;
    assert(rauth_fga_check(rules, 6, tuples, 2, 100, 2, 42, 1, 25, &verdict) == RAUTH_OK && verdict == RAUTH_FGA_ALLOWED);
    assert(rauth_fga_check(rules, 6, tuples, 2, 100, 3, 42, 1, 25, &verdict) == RAUTH_OK && verdict == RAUTH_FGA_CYCLE);
    assert(rauth_fga_check(rules, 6, tuples, 2, 100, 5, 42, 1, 25, &verdict) == RAUTH_OK && verdict == RAUTH_FGA_ALLOWED);
    assert(rauth_fga_check(rules, 6, tuples, 2, 100, 5, 99, 1, 25, &verdict) == RAUTH_OK && verdict == RAUTH_FGA_DENIED);
}

}  // namespace

int main() {
    test_abi_and_fingerprint();
    test_trap1_wildcard_read_never_escalates();
    test_trap2_resource_matcher_enforces_type_and_id();
    test_trap3_and_trap4_delegation_and_ceiling_narrowing();
    test_fga_cycle_safe_evaluation();
    std::puts("rauth_cpp_test: all assertions passed");
    return 0;
}
