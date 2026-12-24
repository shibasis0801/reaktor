#include "reaktor/graph/rgraph.h"

#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <initializer_list>
#include <numeric>
#include <string_view>
#include <vector>

namespace {

int failures = 0;

void expect(bool condition, std::string_view what) {
    if (!condition) {
        std::fprintf(stderr, "rgraph check failed: %.*s\n", static_cast<int>(what.size()), what.data());
        ++failures;
    }
}

struct Members {
    std::vector<std::uint32_t> offsets{0};
    std::vector<std::uint32_t> providers;

    void add(std::initializer_list<std::uint32_t> consumed) {
        providers.insert(providers.end(), consumed);
        offsets.push_back(static_cast<std::uint32_t>(providers.size()));
    }

    std::uint32_t nodes() const { return static_cast<std::uint32_t>(offsets.size() - 1); }

    rgraph_topology topology() const {
        return {nodes(), static_cast<std::uint32_t>(providers.size()), offsets.data(), providers.data()};
    }

    std::vector<std::uint32_t> teardown() const {
        std::vector<std::uint32_t> order(nodes());
        const rgraph_topology view = topology();
        expect(rgraph_teardown(&view, order.data()) == RGRAPH_OK, "teardown of an admitted topology");
        return order;
    }

    std::vector<std::uint8_t> cycles() const {
        std::vector<std::uint8_t> cyclic(nodes());
        const rgraph_topology view = topology();
        expect(rgraph_cycles(&view, cyclic.data()) == RGRAPH_OK, "cycles of an admitted topology");
        return cyclic;
    }
};

Members chain(std::uint32_t length) {
    Members chain;
    for (std::uint32_t member = 0; member + 1 < length; ++member) chain.add({member + 1});
    chain.add({});
    return chain;
}

void deep_chains_unwind_without_recursion() {
    const Members deep = chain(200000);
    const auto order = deep.teardown();
    std::vector<std::uint32_t> ascending(order.size());
    std::iota(ascending.begin(), ascending.end(), 0U);
    expect(order == ascending, "a chain tears down from its head");
    const auto cyclic = deep.cycles();
    expect(std::accumulate(cyclic.begin(), cyclic.end(), 0U) == 0U, "a chain has no cycle");
}

void rings_and_bridges() {
    Members graph;
    graph.add({1});
    graph.add({2});
    graph.add({0, 3});
    graph.add({4, 4});
    graph.add({});
    graph.add({5});
    expect(graph.teardown() == std::vector<std::uint32_t>{5, 0, 1, 2, 3, 4}, "a ring is cut where the walk returns");
    expect(graph.cycles() == std::vector<std::uint8_t>{1, 1, 1, 0, 0, 1}, "the ring and the self-loop are cyclic");
    const rgraph_topology view = graph.topology();
    const std::vector<std::uint8_t> active{0, 0, 1, 1, 0, 1};
    std::vector<std::uint8_t> relied(6, 9);
    expect(rgraph_relied(&view, active.data(), relied.data()) == RGRAPH_OK, "relied over an active subset");
    expect(relied == std::vector<std::uint8_t>{1, 0, 0, 1, 1, 0}, "only active consumers rely, and never on themselves");
}

void refusals_leave_outputs_untouched() {
    Members graph;
    graph.add({1});
    graph.add({});
    std::vector<std::uint32_t> order(2, 7);
    const auto refused = [&](rgraph_topology view, std::string_view what) {
        expect(rgraph_teardown(&view, order.data()) == RGRAPH_INVALID_ARGUMENT, what);
        expect(order == std::vector<std::uint32_t>(2, 7), what);
    };
    const std::uint32_t late[] = {1, 1, 1};
    const std::uint32_t falling[] = {0, 1, 0};
    const std::uint32_t outside[] = {2};
    rgraph_topology view = graph.topology();
    refused({2, 1, late, graph.providers.data()}, "offsets start at 0");
    refused({2, 1, falling, graph.providers.data()}, "offsets never decrease");
    refused({2, 2, graph.offsets.data(), graph.providers.data()}, "offsets end at edges");
    refused({2, 1, graph.offsets.data(), outside}, "providers are members");
    refused({2, 1, nullptr, graph.providers.data()}, "offsets are never NULL");
    refused({2, 1, graph.offsets.data(), nullptr}, "providers are NULL only without edges");
    refused({RGRAPH_MAX_NODES + 1, 1, graph.offsets.data(), graph.providers.data()}, "too many members");
    expect(rgraph_teardown(&view, nullptr) == RGRAPH_INVALID_ARGUMENT, "order is NULL only without members");
    const std::uint8_t unclear[] = {2, 0};
    std::uint8_t relied[2] = {5, 5};
    expect(rgraph_relied(&view, unclear, relied) == RGRAPH_INVALID_ARGUMENT && relied[0] == 5,
           "active flags are 0 or 1");
}

void empty_and_largest_topologies() {
    const std::uint32_t start[] = {0};
    const rgraph_topology empty = {0, 0, start, nullptr};
    expect(rgraph_teardown(&empty, nullptr) == RGRAPH_OK, "no members need no order");
    expect(rgraph_cycles(&empty, nullptr) == RGRAPH_OK, "no members need no flags");
    expect(rgraph_relied(&empty, nullptr, nullptr) == RGRAPH_OK, "no members rely on nothing");
    const std::vector<std::uint32_t> offsets(std::size_t{RGRAPH_MAX_NODES} + 1, 0);
    const rgraph_topology widest = {RGRAPH_MAX_NODES, 0, offsets.data(), nullptr};
    std::vector<std::uint32_t> order(RGRAPH_MAX_NODES);
    expect(rgraph_teardown(&widest, order.data()) == RGRAPH_OK && order.front() == RGRAPH_MAX_NODES - 1,
           "unrelated members tear down newest first");
}

struct Resolution {
    rgraph_status status;
    std::vector<std::uint32_t> order;
    std::uint32_t verdict;
};

Resolution resolve(rgraph_consumer consumer, const std::vector<rgraph_offer> &offers) {
    std::vector<std::uint32_t> order(offers.size(), 99);
    std::uint32_t chosen = 0;
    std::uint32_t verdict = 99;
    const rgraph_status status =
        rgraph_resolve(&consumer, offers.data(), static_cast<std::uint32_t>(offers.size()), order.data(), &chosen,
                       &verdict);
    if (status == RGRAPH_OK) order.resize(chosen);
    return {status, order, verdict};
}

void keyed_pass_rules() {
    const std::vector<rgraph_offer> lone{{0, 1, 0, 0, 0}, {0, 2, 0, 0, 0}, {1, 1, 3, 0, 1}};
    expect(resolve({RGRAPH_ONE, 1, 1, RGRAPH_PASS_KEYED}, lone).order == std::vector<std::uint32_t>{0},
           "an unkeyed consumer takes the one admitted offer of a scope");
    expect(resolve({RGRAPH_ONE, 1, 0, RGRAPH_PASS_KEYED}, lone).order == std::vector<std::uint32_t>{2},
           "a keyed consumer needs a key match");
    const std::vector<rgraph_offer> pair{{0, 1, 0, 0, 0}, {0, 1, 0, 1, 1}};
    expect(resolve({RGRAPH_ONE, 1, 1, RGRAPH_PASS_KEYED}, pair).order == std::vector<std::uint32_t>{1},
           "two admitted offers fall back to key matches");
    const auto deferred = resolve({RGRAPH_MANY, 1, 1, RGRAPH_PASS_KEYED}, pair);
    expect(deferred.order.empty() && deferred.verdict == RGRAPH_EMPTY, "fan-in waits for the any pass");
    const auto optional = resolve({RGRAPH_OPTIONAL, 9, 0, RGRAPH_PASS_ANY}, pair);
    expect(optional.order.empty() && optional.verdict == RGRAPH_EMPTY, "an optional consumer may stay empty");
}

void ranking_and_refusals() {
    const std::vector<rgraph_offer> offers{{0, 0, -1, 0, 0}, {0, 0, 2, 9, 0}, {0, 0, 2, -3, 0}, {0, 0, 2, -3, 0}};
    const auto ranked = resolve({RGRAPH_ONE, 0, 0, RGRAPH_PASS_ANY}, offers);
    expect(ranked.order == std::vector<std::uint32_t>{2, 3, 1, 0} && ranked.verdict == RGRAPH_AMBIGUOUS,
           "priority descends, ordinal ascends, index breaks ties, and a level top is ambiguous");
    const auto many = resolve({RGRAPH_MANY, 0, 0, RGRAPH_PASS_ANY}, offers);
    expect(many.verdict == RGRAPH_CHOSEN && many.order.size() == 4, "fan-in is never ambiguous");
    const std::vector<rgraph_offer> falling{{1, 0, 0, 0, 0}, {0, 0, 0, 0, 0}};
    expect(resolve({RGRAPH_ONE, 0, 0, RGRAPH_PASS_ANY}, falling).status == RGRAPH_INVALID_ARGUMENT,
           "scopes never decrease");
    const std::vector<rgraph_offer> flagged{{0, 0, 0, 0, 2}};
    expect(resolve({RGRAPH_ONE, 0, 0, RGRAPH_PASS_ANY}, flagged).status == RGRAPH_INVALID_ARGUMENT, "keyed is 0 or 1");
    expect(resolve({3, 0, 0, RGRAPH_PASS_ANY}, offers).status == RGRAPH_INVALID_ARGUMENT, "unknown cardinality");
    expect(resolve({RGRAPH_ONE, 0, 2, RGRAPH_PASS_ANY}, offers).status == RGRAPH_INVALID_ARGUMENT, "unkeyed is 0 or 1");
    std::uint32_t chosen = 0;
    expect(rgraph_resolve(nullptr, nullptr, 0, nullptr, &chosen, &chosen) == RGRAPH_INVALID_ARGUMENT, "no consumer");
}

}  // namespace

int main() {
    deep_chains_unwind_without_recursion();
    rings_and_bridges();
    refusals_leave_outputs_untouched();
    empty_and_largest_topologies();
    keyed_pass_rules();
    ranking_and_refusals();
    return failures == 0 ? 0 : 1;
}
