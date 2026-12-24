#include "reaktor/v3/rv3.h"

#include <cassert>
#include <cstddef>
#include <cstdio>
#include <functional>
#include <latch>
#include <limits>
#include <thread>
#include <vector>

namespace {

void test_abi_and_sweep_line() {
    assert(rv3_abi_version() == RV3_ABI_VERSION);
    assert(rv3_spec_fingerprint() == RV3_SPEC_FINGERPRINT);

    uint32_t valid = 99;
    assert(rv3_validate_hold(5, 10, 20, &valid) == RV3_OK && valid == 1);
    assert(rv3_validate_hold(0, 10, 20, &valid) == RV3_OK && valid == 0);
    assert(rv3_validate_hold(-1, 10, 20, &valid) == RV3_OK && valid == 0);
    assert(rv3_validate_hold(5, 20, 20, &valid) == RV3_OK && valid == 0);
    assert(rv3_validate_hold(5, 25, 20, &valid) == RV3_OK && valid == 0);

    const rv3_hold adjacent[] = {{5, 10, 20}, {5, 20, 30}};
    int64_t peak = -1;
    uint32_t exceeded = 99;
    assert(rv3_sweep_peak_load(adjacent, 2, 0, 40, 5, &peak, &exceeded) == RV3_OK);
    assert(exceeded == 0 && peak == 5);

    const rv3_hold overlap[] = {{5, 10, 25}, {4, 20, 30}};
    assert(rv3_sweep_peak_load(overlap, 2, 0, 40, 8, &peak, &exceeded) == RV3_OK);
    assert(exceeded == 1);
    assert(rv3_sweep_peak_load(overlap, 2, 0, 40, 9, &peak, &exceeded) == RV3_OK);
    assert(exceeded == 0 && peak == 9);
}

void test_independence_ranking() {
    const rv3_attestation_candidate cands[] = {
        {10, RV3_INDEP_MECHANICAL, RV3_INDEP_RELATED, RV3_TRUTH_HOLDS, 0, 0, 1, 100},
        {5, RV3_INDEP_INDEPENDENT, RV3_INDEP_MECHANICAL, RV3_TRUTH_HOLDS, 0, 0, 1, 50},
        {99, RV3_INDEP_MECHANICAL, RV3_INDEP_MECHANICAL, RV3_TRUTH_FAILS, 1, 0, 1, 999}
    };
    rv3_attestation_rank_result res{};
    assert(rv3_attestation_rank(cands, 3, RV3_INDEP_INDEPENDENT, 1, &res) == RV3_OK);
    assert(res.found == 1 && res.winning_slot == 5 && res.effective_independence == RV3_INDEP_INDEPENDENT);
    assert(res.verdict == RV3_TRUTH_HOLDS);
    assert(rv3_attestation_rank(cands, 3, RV3_INDEP_MECHANICAL, 1, &res) == RV3_OK);
    assert(!res.found && res.winning_slot == -1 && res.verdict == RV3_TRUTH_UNKNOWN);
    assert(res.effective_independence == RV3_INDEP_MECHANICAL);
}

void test_grant_attenuation() {
    rv3_grant_attenuation_req greq{
        .parent_rights_mask = RV3_RIGHT_WRITE | RV3_RIGHT_RESERVE,
        .child_rights_mask = RV3_RIGHT_WRITE | RV3_RIGHT_ACT_FOR,
        .parent_live = 1,
        .scope_within = 1,
        .parent_rule_is_authority = 1,
        .rules_equal = 1,
        .parent_expiry = 1000,
        .child_expiry = 900,
        .parent_budget = 100,
        .parent_spent = 20,
        .live_children_budget_sum = 30,
        .dead_children_spend_sum = 10,
        .child_requested_budget = 40
    };
    rv3_grant_attenuation_res gres{};
    assert(rv3_grant_attenuate(&greq, &gres) == RV3_OK);
    assert(gres.allowed == 1 && gres.reason == RV3_GRANT_OK && gres.remaining_budget == 0);

    rv3_grant_attenuation_req over = greq;
    over.child_requested_budget = 41;
    assert(rv3_grant_attenuate(&over, &gres) == RV3_OK);
    assert(gres.allowed == 0 && gres.reason == RV3_GRANT_BUDGET_EXCEEDED && gres.remaining_budget == 40);
}

void test_scope_cycles() {
    const rv3_scope_node tree[] = {{-1, RV3_NO_PARENT}, {1, -1}, {2, 1}};
    const rv3_scope_node cycle[] = {{0, RV3_NO_PARENT}, {1, 2}, {2, 1}};
    uint32_t flag = 99;
    assert(rv3_scope_cycle_check(tree, 3, &flag) == RV3_OK && flag == 0);
    assert(rv3_scope_cycle_check(cycle, 3, &flag) == RV3_OK && flag == 1);
    assert(rv3_scope_within(tree, 3, 2, -1, &flag) == RV3_OK && flag == 1);
    assert(rv3_scope_within(tree, 3, 5, 5, &flag) == RV3_OK && flag == 0);
    assert(rv3_scope_within(cycle, 3, 1, 2, &flag) == RV3_OK && flag == 0);
}

void test_live_chain() {
    rv3_grant_link links[] = {{-1, 0, RV3_NO_PARENT, 10}, {2, 0, -1, 20}};
    uint32_t live = 99;
    assert(rv3_grant_chain_live(links, 2, 2, 9, &live) == RV3_OK && live == 1);
    assert(rv3_grant_chain_live(links, 2, 2, 10, &live) == RV3_OK && live == 0);
    assert(rv3_grant_chain_live(links + 1, 1, 2, 5, &live) == RV3_OK && live == 0);
    links[0].flags = RV3_GRANT_CONDITION_FAILED;
    assert(rv3_grant_chain_live(links, 2, 2, 9, &live) == RV3_OK && live == 0);
    links[0].flags = RV3_GRANT_REVOKED;
    assert(rv3_grant_chain_live(links, 2, 2, 9, &live) == RV3_OK && live == 0);
    links[0].flags = 0;
    links[0].parent_id = 2;
    assert(rv3_grant_chain_live(links, 2, 2, 9, &live) == RV3_OK && live == 0);
}

void test_admission_laws_and_immutable_branches() {
    rv3_resource_entry resource{10, 10};
    const auto base = rv3_snapshot_create(nullptr, 0, &resource, 1, nullptr, 0, 1);
    resource.capacity = 0;
    rv3_snapshot_hold hold{10, RV3_STATE_ACTIVE, 6, 10, 20};
    rv3_admit_request request{5, nullptr, 0, nullptr, 0, &hold, 1, 0};
    rv3_snapshot_handle next = 0;
    uint32_t clause = 0;
    assert(rv3_snapshot_admit(base, &request, &next, &clause) == RV3_OK);
    hold.amount = 5;
    rv3_snapshot_handle other = 0;
    assert(rv3_snapshot_admit(base, &request, &other, &clause) == RV3_OK);
    assert(rv3_snapshot_revision(base) == 1 && rv3_snapshot_revision(next) == 2);
    rv3_snapshot_release(base);
    rv3_snapshot_release(other);

    const uint32_t denied = RV3_FAIL_AUTHORITY | RV3_FAIL_LEASE;
    request.failed_laws = denied | RV3_FAIL_GUARD;
    assert(rv3_snapshot_admit(next, &request, &other, &clause) == RV3_ERR_LAW_DENIED);
    assert(other == 0 && clause == RV3_CLAUSE_GUARD);
    request.failed_laws = denied;
    assert(rv3_snapshot_admit(next, &request, &other, &clause) == RV3_ERR_AUTHORITY_DENIED);
    assert(other == 0 && clause == RV3_CLAUSE_AUTHORITY);
    request.failed_laws = RV3_FAIL_LEASE;
    assert(rv3_snapshot_admit(next, &request, &other, &clause) == RV3_ERR_CAPACITY_EXCEEDED);
    hold.amount = 4;
    assert(rv3_snapshot_admit(next, &request, &other, &clause) == RV3_ERR_LAW_DENIED);
    assert(other == 0 && clause == RV3_CLAUSE_LEASE);
    rv3_snapshot_release(next);
}

void race_snapshot_reads(rv3_snapshot_handle base, std::latch &start) {
    assert(rv3_snapshot_revision(base) == 1);
    start.arrive_and_wait();
    const rv3_admit_request request{};
    for (int i = 0; i < 250; ++i) {
        const auto rev = rv3_snapshot_revision(base);
        assert(rev == 1 || rev == 0);
        const auto pin = rv3_snapshot_retain(base);
        if (pin) {
            assert(pin != base && rv3_snapshot_revision(pin) == 1);
            rv3_snapshot_release(pin);
        }
        rv3_snapshot_handle next = 0;
        uint32_t clause = 99;
        const auto status = rv3_snapshot_admit(base, &request, &next, &clause);
        assert(status == RV3_OK || status == RV3_ERR_INVALID_ARGUMENT);
        assert(next ? rv3_snapshot_revision(next) == 2 : status == RV3_ERR_INVALID_ARGUMENT);
        rv3_snapshot_release(next);
    }
}

void test_shared_handle_release() {
    const auto base = rv3_snapshot_create(nullptr, 0, nullptr, 0, nullptr, 0, 1);
    const auto pin = rv3_snapshot_retain(base);
    std::latch start(5);
    std::vector<std::thread> threads;
    for (int i = 0; i < 4; ++i) threads.emplace_back(race_snapshot_reads, base, std::ref(start));
    start.arrive_and_wait();
    rv3_snapshot_release(base);
    rv3_snapshot_release(base);
    for (auto &thread : threads) thread.join();
    for (int i = 0; i < 250; ++i) {
        const auto other = rv3_snapshot_create(nullptr, 0, nullptr, 0, nullptr, 0, 2);
        assert(other != base && rv3_snapshot_retain(base) == 0);
        assert(rv3_snapshot_revision(base) == 0);
        rv3_snapshot_release(other);
    }
    assert(rv3_snapshot_revision(pin) == 1);
    rv3_snapshot_release(pin);
}

}  // namespace

int main() {
    test_abi_and_sweep_line();
    test_independence_ranking();
    test_grant_attenuation();
    test_scope_cycles();
    test_live_chain();
    test_admission_laws_and_immutable_branches();
    test_shared_handle_release();
    std::puts("rv3_cpp_test: all assertions passed (zero UAF)");
    return 0;
}
