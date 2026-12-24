#include "reaktor/v3/rv3.h"

#include <algorithm>
#include <memory>
#include <mutex>
#include <span>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace reaktor::v3 {

bool invalid_scope_graph(std::span<const rv3_scope_node> scopes);

namespace {

struct SnapshotData {
    uint64_t revision;
    std::unordered_map<int32_t, rv3_scope_node> scopes;
    std::unordered_map<int32_t, int64_t> resources;
    std::vector<rv3_snapshot_hold> holds;
};

class Snapshots {
public:
    rv3_snapshot_handle put(std::shared_ptr<const SnapshotData> data) {
        if (!data) return 0;
        const std::lock_guard lock(mutex_);
        if (next_ == 0) return 0;
        const auto handle = next_++;
        entries_.emplace(handle, std::move(data));
        return handle;
    }

    std::shared_ptr<const SnapshotData> pin(rv3_snapshot_handle handle) {
        const std::lock_guard lock(mutex_);
        const auto it = entries_.find(handle);
        return it == entries_.end() ? nullptr : it->second;
    }

    void release(rv3_snapshot_handle handle) {
        decltype(entries_)::node_type retired;
        {
            const std::lock_guard lock(mutex_);
            retired = entries_.extract(handle);
        }
    }

private:
    std::mutex mutex_;
    rv3_snapshot_handle next_{1};
    std::unordered_map<rv3_snapshot_handle, std::shared_ptr<const SnapshotData>> entries_;
};

Snapshots &snapshots() {
    static Snapshots registry;
    return registry;
}

struct Decision {
    rv3_status status = RV3_OK;
    uint32_t clause = RV3_CLAUSE_VALIDITY;
};

constexpr uint32_t laws = RV3_FAIL_FRESHNESS | RV3_FAIL_AUTHORITY | RV3_FAIL_LEASE | RV3_FAIL_GUARD;

bool has_invalid_buffers(const rv3_admit_request &request) {
    return (!request.scope_writes && request.scope_write_count != 0) ||
           (!request.resource_writes && request.resource_write_count != 0) ||
           (!request.hold_writes && request.hold_write_count != 0) ||
           (request.failed_laws & ~laws) != 0;
}

bool invalid_scopes(const SnapshotData &data) {
    std::vector<rv3_scope_node> scopes;
    scopes.reserve(data.scopes.size());
    for (const auto &[id, scope] : data.scopes) scopes.push_back(scope);
    return invalid_scope_graph(scopes);
}

bool live(const rv3_snapshot_hold &hold, int64_t now) {
    return now < hold.until &&
        (hold.commitment_state == RV3_STATE_PROPOSED || hold.commitment_state == RV3_STATE_CONDITIONAL ||
         hold.commitment_state == RV3_STATE_ACTIVE || hold.commitment_state == RV3_STATE_VIOLATED);
}

Decision check_capacities(
    const SnapshotData &data,
    const std::unordered_set<int32_t> &touched,
    int64_t now
) {
    std::unordered_map<int32_t, std::vector<rv3_hold>> held;
    for (const auto &hold : data.holds) {
        if (touched.contains(hold.resource_id) && live(hold, now)) {
            held[hold.resource_id].push_back({hold.amount, hold.from, hold.until});
        }
    }
    for (const auto &[id, intervals] : held) {
        const auto from = std::ranges::min(intervals, {}, &rv3_hold::from).from;
        const auto until = std::ranges::max(intervals, {}, &rv3_hold::until).until;
        int64_t peak = 0;
        uint32_t exceeded = 0;
        const auto status =
            rv3_sweep_peak_load(intervals.data(), intervals.size(), from, until, data.resources.at(id), &peak, &exceeded);
        if (status != RV3_OK) return {status};
        if (exceeded) return {RV3_ERR_CAPACITY_EXCEEDED, RV3_CLAUSE_AUTHORITY};
    }
    return {};
}

Decision apply(SnapshotData &data, const rv3_admit_request &request) {
    for (const auto &hold : std::span{request.hold_writes, request.hold_write_count}) {
        if (hold.amount <= 0 || hold.from >= hold.until) return {RV3_ERR_INVALID_HOLD};
        if (hold.commitment_state < 0 || hold.commitment_state > RV3_STATE_DECLINED) {
            return {RV3_ERR_INVALID_ARGUMENT};
        }
        data.holds.push_back(hold);
    }
    for (const auto &scope : std::span{request.scope_writes, request.scope_write_count}) {
        data.scopes.insert_or_assign(scope.id, scope);
    }
    if (invalid_scopes(data)) return {RV3_ERR_CYCLE_DETECTED, RV3_CLAUSE_AUTHORITY};

    std::unordered_set<int32_t> touched;
    for (const auto &resource : std::span{request.resource_writes, request.resource_write_count}) {
        if (resource.capacity < 0) return {RV3_ERR_INVALID_ARGUMENT};
        data.resources.insert_or_assign(resource.id, resource.capacity);
        touched.insert(resource.id);
    }
    for (const auto &hold : std::span{request.hold_writes, request.hold_write_count}) {
        touched.insert(hold.resource_id);
    }
    for (const int32_t id : touched) {
        const auto it = data.resources.find(id);
        if (it == data.resources.end() || it->second < 0) return {RV3_ERR_INVALID_ARGUMENT};
    }
    if (request.failed_laws & RV3_FAIL_GUARD) return {RV3_ERR_LAW_DENIED, RV3_CLAUSE_GUARD};
    if (request.failed_laws & RV3_FAIL_FRESHNESS) return {RV3_ERR_LAW_DENIED, RV3_CLAUSE_FRESHNESS};
    if (request.failed_laws & RV3_FAIL_AUTHORITY) return {RV3_ERR_AUTHORITY_DENIED, RV3_CLAUSE_AUTHORITY};
    const auto capacity = check_capacities(data, touched, request.now);
    if (capacity.status != RV3_OK) return capacity;
    if (request.failed_laws & RV3_FAIL_LEASE) return {RV3_ERR_LAW_DENIED, RV3_CLAUSE_LEASE};
    return {};
}

} // namespace
} // namespace reaktor::v3

using namespace reaktor::v3;

extern "C" {

rv3_snapshot_handle rv3_snapshot_create(
    const rv3_scope_node *scopes,
    size_t scope_count,
    const rv3_resource_entry *resources,
    size_t resource_count,
    const rv3_snapshot_hold *holds,
    size_t hold_count,
    uint64_t revision
) noexcept try {
    if ((!scopes && scope_count != 0) || (!resources && resource_count != 0) || (!holds && hold_count != 0)) return 0;
    auto data = std::make_shared<SnapshotData>();
    data->revision = revision;
    for (const auto &scope : std::span{scopes, scope_count}) data->scopes.insert_or_assign(scope.id, scope);
    for (const auto &resource : std::span{resources, resource_count}) {
        data->resources.insert_or_assign(resource.id, resource.capacity);
    }
    for (const auto &hold : std::span{holds, hold_count}) data->holds.push_back(hold);
    return snapshots().put(std::move(data));
} catch (...) {
    return 0;
}

rv3_snapshot_handle rv3_snapshot_retain(rv3_snapshot_handle handle) noexcept try {
    return snapshots().put(snapshots().pin(handle));
} catch (...) {
    return 0;
}

void rv3_snapshot_release(rv3_snapshot_handle handle) noexcept try {
    snapshots().release(handle);
} catch (...) {
}

uint64_t rv3_snapshot_revision(rv3_snapshot_handle handle) noexcept try {
    const auto data = snapshots().pin(handle);
    return data ? data->revision : 0;
} catch (...) {
    return 0;
}

rv3_status rv3_snapshot_admit(
    rv3_snapshot_handle base,
    const rv3_admit_request *request,
    rv3_snapshot_handle *out_next,
    uint32_t *out_refusal_clause
) noexcept try {
    if (out_next) *out_next = 0;
    if (out_refusal_clause) *out_refusal_clause = RV3_CLAUSE_VALIDITY;
    if (!request || !out_next || !out_refusal_clause || has_invalid_buffers(*request)) {
        return RV3_ERR_INVALID_ARGUMENT;
    }
    const auto data = snapshots().pin(base);
    if (!data) return RV3_ERR_INVALID_ARGUMENT;
    auto next = std::make_shared<SnapshotData>(*data);
    const auto decision = apply(*next, *request);
    *out_refusal_clause = decision.clause;
    if (decision.status != RV3_OK) return decision.status;
    next->revision += 1;
    *out_next = snapshots().put(std::move(next));
    return *out_next ? RV3_OK : RV3_ERR_INTERNAL;
} catch (...) {
    return RV3_ERR_INTERNAL;
}

} // extern "C"
