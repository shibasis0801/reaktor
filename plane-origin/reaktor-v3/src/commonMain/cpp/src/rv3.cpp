#include "reaktor/v3/rv3.h"

#include <algorithm>
#include <limits>
#include <span>
#include <tuple>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace reaktor::v3 {
namespace {

struct SweepEvent {
    int64_t time;
    int64_t delta;
};

bool sweep_intervals(
    std::span<const rv3_hold> holds,
    int64_t from,
    int64_t until,
    int64_t capacity,
    int64_t &out_peak
) {
    if (from >= until) {
        out_peak = 0;
        return true;
    }
    std::vector<SweepEvent> events;
    events.reserve(holds.size());
    for (const auto &h : holds) {
        if (h.amount <= 0 || h.from >= h.until) continue;
        if (h.from >= until || from >= h.until) continue;
        events.push_back(SweepEvent{std::max(from, h.from), h.amount});
        events.push_back(SweepEvent{std::min(until, h.until), -h.amount});
    }
    std::sort(events.begin(), events.end(), [](const SweepEvent &a, const SweepEvent &b) {
        if (a.time != b.time) return a.time < b.time;
        return a.delta < b.delta;
    });
    int64_t load = 0;
    int64_t peak = 0;
    for (const auto &ev : events) {
        if (ev.delta > capacity - load) {
            out_peak = capacity;
            return false;
        }
        load += ev.delta;
        if (load > peak) peak = load;
    }
    out_peak = peak;
    return true;
}

template<class T>
std::unordered_map<int64_t, T> index_by_id(std::span<const T> entries) {
    std::unordered_map<int64_t, T> index;
    index.reserve(entries.size());
    for (const auto &entry : entries) index.insert_or_assign(entry.id, entry);
    return index;
}

bool scope_map_has_cycle(const std::unordered_map<int64_t, rv3_scope_node> &nodes) {
    std::unordered_set<int64_t> visited;
    std::unordered_set<int64_t> path;
    for (const auto &[id, node] : nodes) {
        path.clear();
        for (auto current = id; current != RV3_NO_PARENT && !visited.contains(current);) {
            const auto entry = nodes.find(current);
            if (entry == nodes.end()) break;
            if (!path.insert(current).second) return true;
            current = entry->second.parent_id;
        }
        visited.insert(path.begin(), path.end());
    }
    return false;
}

uint32_t structural_grant_reason(const rv3_grant_attenuation_req &req) {
    if (req.parent_live == 0u) return RV3_GRANT_PARENT_NOT_LIVE;
    const uint32_t delegated = req.child_rights_mask & (~RV3_RIGHT_ACT_FOR);
    if ((delegated & ~req.parent_rights_mask) != 0u) return RV3_GRANT_RIGHTS_ESCALATION;
    if (req.scope_within == 0u) return RV3_GRANT_SCOPE_ESCAPE;
    if (req.child_expiry > req.parent_expiry) return RV3_GRANT_EXPIRY_ESCALATION;
    if (req.parent_rule_is_authority == 0u && req.rules_equal == 0u) return RV3_GRANT_RULE_RELAXATION;
    return RV3_GRANT_OK;
}

bool grant_chain_live(std::span<const rv3_grant_link> links, int32_t head, int64_t now) {
    const auto index = index_by_id(links);
    int64_t current = head;
    for (size_t depth = 0; depth < index.size(); ++depth) {
        const auto it = index.find(current);
        if (it == index.end() || it->second.flags != 0u || now >= it->second.expiry) return false;
        current = it->second.parent_id;
        if (current == RV3_NO_PARENT) return true;
    }
    return false;
}

} // namespace

bool invalid_scope_graph(std::span<const rv3_scope_node> scopes) {
    const auto nodes = index_by_id(scopes);
    for (const auto &[id, node] : nodes) {
        if (node.parent_id != RV3_NO_PARENT && !nodes.contains(node.parent_id)) return true;
    }
    return scope_map_has_cycle(nodes);
}

} // namespace reaktor::v3

using namespace reaktor::v3;

extern "C" {

uint32_t rv3_abi_version(void) noexcept { return RV3_ABI_VERSION; }

uint64_t rv3_spec_fingerprint(void) noexcept { return RV3_SPEC_FINGERPRINT; }

rv3_status rv3_validate_hold(
    int64_t amount,
    int64_t from,
    int64_t until,
    uint32_t *out_valid
) noexcept {
    if (out_valid == nullptr) return RV3_ERR_INVALID_ARGUMENT;
    *out_valid = (amount > 0 && from < until) ? 1u : 0u;
    return RV3_OK;
}

rv3_status rv3_sweep_peak_load(
    const rv3_hold *holds,
    size_t hold_count,
    int64_t from,
    int64_t until,
    int64_t capacity,
    int64_t *out_peak,
    uint32_t *out_exceeded
) noexcept try {
    if ((holds == nullptr && hold_count > 0) || out_peak == nullptr || out_exceeded == nullptr || capacity < 0) {
        return RV3_ERR_INVALID_ARGUMENT;
    }
    *out_exceeded = sweep_intervals({holds, hold_count}, from, until, capacity, *out_peak) ? 0u : 1u;
    return RV3_OK;
} catch (...) {
    return RV3_ERR_INTERNAL;
}

rv3_status rv3_attestation_rank(
    const rv3_attestation_candidate *candidates,
    size_t candidate_count,
    uint32_t min_independence,
    uint32_t require_fresh,
    rv3_attestation_rank_result *out
) noexcept {
    if ((candidates == nullptr && candidate_count > 0) || out == nullptr || min_independence > RV3_INDEP_MECHANICAL) {
        return RV3_ERR_INVALID_ARGUMENT;
    }
    *out = {RV3_TRUTH_UNKNOWN, min_independence, -1, 0u};
    auto best = std::tuple{uint32_t{0}, std::numeric_limits<int64_t>::min(), std::numeric_limits<int32_t>::min()};
    for (const auto &candidate : std::span{candidates, candidate_count}) {
        if (candidate.stored_independence > RV3_INDEP_MECHANICAL ||
            candidate.rederived_independence > RV3_INDEP_MECHANICAL || candidate.verdict > RV3_TRUTH_UNKNOWN) {
            return RV3_ERR_INVALID_ARGUMENT;
        }
        const uint32_t effective = std::min(candidate.stored_independence, candidate.rederived_independence);
        if (candidate.withdrawn || !candidate.verifier_eligible || effective < min_independence) continue;
        if (require_fresh && candidate.stale) continue;
        const auto key = std::tuple{effective, candidate.at_revision, candidate.slot};
        if (out->found && key <= best) continue;
        best = key;
        *out = {candidate.verdict, effective, candidate.slot, 1u};
    }
    return RV3_OK;
}

rv3_status rv3_grant_attenuate(
    const rv3_grant_attenuation_req *req,
    rv3_grant_attenuation_res *res
) noexcept {
    if (req == nullptr || res == nullptr) return RV3_ERR_INVALID_ARGUMENT;
    *res = {0u, structural_grant_reason(*req), 0};
    if (res->reason != RV3_GRANT_OK) return RV3_OK;
    if (req->child_requested_budget < 0 || req->parent_budget < 0 || req->parent_spent < 0 ||
        req->live_children_budget_sum < 0 || req->dead_children_spend_sum < 0) {
        res->reason = RV3_GRANT_NEGATIVE_BUDGET;
        return RV3_OK;
    }
    int64_t remaining = req->parent_budget > req->parent_spent ? (req->parent_budget - req->parent_spent) : 0;
    const int64_t live_deduct = std::min(req->live_children_budget_sum, remaining);
    remaining -= live_deduct;
    const int64_t dead_deduct = std::min(req->dead_children_spend_sum, remaining);
    remaining -= dead_deduct;
    res->remaining_budget = remaining;

    if (req->child_requested_budget > remaining) {
        res->reason = RV3_GRANT_BUDGET_EXCEEDED;
        return RV3_OK;
    }
    res->allowed = 1u;
    res->reason = RV3_GRANT_OK;
    res->remaining_budget = remaining - req->child_requested_budget;
    return RV3_OK;
}

rv3_status rv3_grant_chain_live(
    const rv3_grant_link *links,
    size_t link_count,
    int32_t head_id,
    int64_t now,
    uint32_t *out_live
) noexcept try {
    if ((links == nullptr && link_count > 0) || out_live == nullptr) return RV3_ERR_INVALID_ARGUMENT;
    *out_live = grant_chain_live({links, link_count}, head_id, now) ? 1u : 0u;
    return RV3_OK;
} catch (...) {
    return RV3_ERR_INTERNAL;
}

rv3_status rv3_scope_cycle_check(
    const rv3_scope_node *nodes,
    size_t node_count,
    uint32_t *out_has_cycle
) noexcept try {
    if ((nodes == nullptr && node_count > 0) || out_has_cycle == nullptr) return RV3_ERR_INVALID_ARGUMENT;
    *out_has_cycle = scope_map_has_cycle(index_by_id(std::span{nodes, node_count})) ? 1u : 0u;
    return RV3_OK;
} catch (...) {
    return RV3_ERR_INTERNAL;
}

rv3_status rv3_scope_within(
    const rv3_scope_node *nodes,
    size_t node_count,
    int32_t scope_id,
    int32_t ancestor_id,
    uint32_t *out_within
) noexcept try {
    if ((nodes == nullptr && node_count > 0) || out_within == nullptr) return RV3_ERR_INVALID_ARGUMENT;
    const auto index = index_by_id(std::span{nodes, node_count});
    int64_t current = scope_id;
    bool within = false;
    *out_within = 0u;
    for (size_t depth = 0; depth < index.size(); ++depth) {
        const auto it = index.find(current);
        if (it == index.end()) break;
        within = within || current == ancestor_id;
        current = it->second.parent_id;
        if (current == RV3_NO_PARENT) {
            *out_within = within ? 1u : 0u;
            break;
        }
    }
    return RV3_OK;
} catch (...) {
    return RV3_ERR_INTERNAL;
}

} // extern "C"
