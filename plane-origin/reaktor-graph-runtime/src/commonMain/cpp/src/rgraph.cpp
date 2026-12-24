#include "reaktor/graph/rgraph.h"

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <expected>
#include <memory>
#include <new>
#include <span>

namespace reaktor::graph {
namespace {

template <class T>
using Result = std::expected<T, rgraph_status>;

constexpr std::uint32_t kUnvisited = UINT32_MAX;

struct Topology {
    std::uint32_t nodes;
    std::span<const std::uint32_t> offsets;
    std::span<const std::uint32_t> providers;

    constexpr std::span<const std::uint32_t> of(std::uint32_t member) const noexcept {
        return providers.subspan(offsets[member], offsets[member + 1] - offsets[member]);
    }

    constexpr bool consumes_itself(std::uint32_t member) const noexcept {
        return std::ranges::find(of(member), member) != of(member).end();
    }
};

/* Heap scratch that reports a failed allocation instead of throwing. */
template <class T>
class Scratch {
public:
    explicit Scratch(std::size_t count) noexcept : data_(new (std::nothrow) T[std::max<std::size_t>(count, 1)]) {}

    explicit operator bool() const noexcept { return data_ != nullptr; }

    T &operator[](std::size_t at) noexcept { return data_[at]; }

private:
    std::unique_ptr<T[]> data_;
};

Result<Topology> admit(const rgraph_topology *topology) noexcept {
    if (topology == nullptr || topology->nodes > RGRAPH_MAX_NODES || topology->edges > RGRAPH_MAX_EDGES) {
        return std::unexpected(RGRAPH_INVALID_ARGUMENT);
    }
    if (topology->offsets == nullptr || (topology->providers == nullptr && topology->edges != 0)) {
        return std::unexpected(RGRAPH_INVALID_ARGUMENT);
    }
    const std::span offsets(topology->offsets, std::size_t{topology->nodes} + 1);
    const std::span providers(topology->providers, topology->edges);
    const bool spans = offsets.front() == 0 && offsets.back() == topology->edges && std::ranges::is_sorted(offsets);
    const auto outside = [nodes = topology->nodes](std::uint32_t provider) { return provider >= nodes; };
    if (!spans || std::ranges::any_of(providers, outside)) return std::unexpected(RGRAPH_INVALID_ARGUMENT);
    return Topology{topology->nodes, offsets, providers};
}

template <class Out>
bool writable(const Topology &topology, Out *out) noexcept {
    return out != nullptr || topology.nodes == 0;
}

/* The depth-first walk behind teardown: members finish after their providers and land from the back. */
class Walk {
public:
    Walk(const Topology &topology, std::uint32_t *order) noexcept
        : topology_(topology), order_(order), cursor_(topology.nodes), stack_(topology.nodes) {}

    bool ready() const noexcept { return static_cast<bool>(cursor_) && static_cast<bool>(stack_); }

    void run() noexcept {
        std::fill_n(&cursor_[0], topology_.nodes, kUnvisited);
        for (std::uint32_t root = 0; root < topology_.nodes; ++root) {
            if (cursor_[root] == kUnvisited) descend(root);
        }
    }

private:
    void enter(std::uint32_t member) noexcept {
        cursor_[member] = topology_.offsets[member];
        stack_[depth_++] = member;
    }

    void descend(std::uint32_t root) noexcept {
        enter(root);
        while (depth_ > 0) {
            const std::uint32_t member = stack_[depth_ - 1];
            if (cursor_[member] == topology_.offsets[member + 1]) {
                --depth_;
                order_[topology_.nodes - 1 - finished_++] = member;
                continue;
            }
            const std::uint32_t provider = topology_.providers[cursor_[member]++];
            if (cursor_[provider] == kUnvisited) enter(provider);
        }
    }

    const Topology &topology_;
    std::uint32_t *order_;
    Scratch<std::uint32_t> cursor_;
    Scratch<std::uint32_t> stack_;
    std::uint32_t depth_ = 0;
    std::uint32_t finished_ = 0;
};

/* Tarjan's strongly connected components, iterative, marking the members of every cyclic one. */
class Components {
public:
    Components(const Topology &topology, std::uint8_t *cyclic) noexcept
        : topology_(topology), cyclic_(cyclic), found_(topology.nodes), low_(topology.nodes),
          cursor_(topology.nodes), held_(topology.nodes), calls_(topology.nodes), holding_(topology.nodes) {}

    bool ready() const noexcept {
        return found_ && low_ && cursor_ && held_ && calls_ && holding_;
    }

    void run() noexcept {
        std::fill_n(&found_[0], topology_.nodes, kUnvisited);
        std::fill_n(&holding_[0], topology_.nodes, std::uint8_t{0});
        for (std::uint32_t root = 0; root < topology_.nodes; ++root) {
            if (found_[root] == kUnvisited) descend(root);
        }
    }

private:
    void enter(std::uint32_t member) noexcept {
        found_[member] = low_[member] = seen_++;
        cursor_[member] = topology_.offsets[member];
        held_[top_++] = member;
        holding_[member] = 1;
        calls_[depth_++] = member;
    }

    void descend(std::uint32_t root) noexcept {
        enter(root);
        while (depth_ > 0) {
            const std::uint32_t member = calls_[depth_ - 1];
            if (cursor_[member] == topology_.offsets[member + 1]) {
                finish(member);
                continue;
            }
            const std::uint32_t provider = topology_.providers[cursor_[member]++];
            if (found_[provider] == kUnvisited) {
                enter(provider);
            } else if (holding_[provider] != 0) {
                low_[member] = std::min(low_[member], found_[provider]);
            }
        }
    }

    void finish(std::uint32_t member) noexcept {
        --depth_;
        if (depth_ > 0) {
            const std::uint32_t parent = calls_[depth_ - 1];
            low_[parent] = std::min(low_[parent], low_[member]);
        }
        if (low_[member] == found_[member]) settle(member);
    }

    void settle(std::uint32_t root) noexcept {
        std::uint32_t start = top_;
        do {
            --start;
        } while (held_[start] != root);
        const bool shared = top_ - start > 1;
        for (std::uint32_t at = start; at < top_; ++at) {
            const std::uint32_t member = held_[at];
            holding_[member] = 0;
            cyclic_[member] = (shared || topology_.consumes_itself(member)) ? 1 : 0;
        }
        top_ = start;
    }

    const Topology &topology_;
    std::uint8_t *cyclic_;
    Scratch<std::uint32_t> found_;
    Scratch<std::uint32_t> low_;
    Scratch<std::uint32_t> cursor_;
    Scratch<std::uint32_t> held_;
    Scratch<std::uint32_t> calls_;
    Scratch<std::uint8_t> holding_;
    std::uint32_t seen_ = 0;
    std::uint32_t top_ = 0;
    std::uint32_t depth_ = 0;
};

rgraph_status relied(const Topology &topology, const std::uint8_t *active, std::uint8_t *out) noexcept {
    const std::span flags(active, topology.nodes);
    if (std::ranges::any_of(flags, [](std::uint8_t flag) { return flag > 1; })) return RGRAPH_INVALID_ARGUMENT;
    std::fill_n(out, topology.nodes, std::uint8_t{0});
    for (std::uint32_t member = 0; member < topology.nodes; ++member) {
        if (flags[member] == 0) continue;
        for (const std::uint32_t provider : topology.of(member)) {
            if (provider != member) out[provider] = 1;
        }
    }
    return RGRAPH_OK;
}

struct Query {
    const rgraph_consumer &consumer;
    std::span<const rgraph_offer> offers;

    bool admitted(std::size_t at) const noexcept { return offers[at].partition == consumer.partition; }
};

Result<Query> admit(const rgraph_consumer *consumer, const rgraph_offer *offers, std::uint32_t count,
                    const std::uint32_t *order, const std::uint32_t *chosen, const std::uint32_t *verdict) noexcept {
    if (consumer == nullptr || chosen == nullptr || verdict == nullptr || count > RGRAPH_MAX_OFFERS) {
        return std::unexpected(RGRAPH_INVALID_ARGUMENT);
    }
    if (count != 0 && (offers == nullptr || order == nullptr)) return std::unexpected(RGRAPH_INVALID_ARGUMENT);
    if (consumer->cardinality > RGRAPH_MANY || consumer->pass > RGRAPH_PASS_ANY || consumer->unkeyed > 1) {
        return std::unexpected(RGRAPH_INVALID_ARGUMENT);
    }
    const std::span list(offers, count);
    const auto flagged = [](const rgraph_offer &offer) { return offer.keyed > 1; };
    const auto nearer = [](const rgraph_offer &first, const rgraph_offer &second) { return first.scope < second.scope; };
    if (std::ranges::any_of(list, flagged) || !std::ranges::is_sorted(list, nearer)) {
        return std::unexpected(RGRAPH_INVALID_ARGUMENT);
    }
    return Query{*consumer, list};
}

std::uint32_t fan_in(const Query &query, std::uint32_t *order) noexcept {
    std::uint32_t taken = 0;
    if (query.consumer.pass == RGRAPH_PASS_KEYED) return taken;
    for (std::size_t at = 0; at < query.offers.size(); ++at) {
        if (query.admitted(at)) order[taken++] = static_cast<std::uint32_t>(at);
    }
    return taken;
}

std::uint32_t nearest(const Query &query, std::uint32_t *order) noexcept {
    const auto offers = query.offers;
    for (std::size_t start = 0; start < offers.size();) {
        std::size_t end = start;
        while (end < offers.size() && offers[end].scope == offers[start].scope) ++end;
        std::size_t admitted = 0;
        for (std::size_t at = start; at < end; ++at) admitted += query.admitted(at) ? 1 : 0;
        const bool lone = query.consumer.unkeyed == 1 && admitted == 1;
        const bool any = query.consumer.pass == RGRAPH_PASS_ANY || lone;
        std::uint32_t taken = 0;
        for (std::size_t at = start; at < end; ++at) {
            if (query.admitted(at) && (any || offers[at].keyed == 1)) order[taken++] = static_cast<std::uint32_t>(at);
        }
        if (taken > 0) return taken;
        start = end;
    }
    return 0;
}

void rank(std::span<const rgraph_offer> offers, std::uint32_t *order, std::uint32_t taken) noexcept {
    std::sort(order, order + taken, [offers](std::uint32_t first, std::uint32_t second) {
        const rgraph_offer &a = offers[first];
        const rgraph_offer &b = offers[second];
        if (a.priority != b.priority) return a.priority > b.priority;
        if (a.ordinal != b.ordinal) return a.ordinal < b.ordinal;
        return first < second;
    });
}

std::uint32_t verdict_of(const Query &query, const std::uint32_t *order, std::uint32_t taken) noexcept {
    const std::uint32_t cardinality = query.consumer.cardinality;
    if (taken == 0) return cardinality == RGRAPH_ONE ? RGRAPH_MISSING : RGRAPH_EMPTY;
    if (cardinality == RGRAPH_MANY || taken < 2) return RGRAPH_CHOSEN;
    const rgraph_offer &first = query.offers[order[0]];
    const rgraph_offer &second = query.offers[order[1]];
    const bool level = first.priority == second.priority && first.ordinal == second.ordinal;
    return level ? RGRAPH_AMBIGUOUS : RGRAPH_CHOSEN;
}

}  // namespace
}  // namespace reaktor::graph

using namespace reaktor::graph;

uint32_t rgraph_abi_version(void) noexcept { return RGRAPH_ABI_VERSION; }

uint64_t rgraph_spec_fingerprint(void) noexcept { return RGRAPH_SPEC_FINGERPRINT; }

rgraph_status rgraph_topology_check(const rgraph_topology *topology) noexcept {
    const auto admitted = admit(topology);
    return admitted ? RGRAPH_OK : admitted.error();
}

rgraph_status rgraph_teardown(const rgraph_topology *topology, uint32_t *order) noexcept {
    const auto admitted = admit(topology);
    if (!admitted) return admitted.error();
    if (!writable(*admitted, order)) return RGRAPH_INVALID_ARGUMENT;
    Walk walk(*admitted, order);
    if (!walk.ready()) return RGRAPH_NO_MEMORY;
    walk.run();
    return RGRAPH_OK;
}

rgraph_status rgraph_cycles(const rgraph_topology *topology, uint8_t *cyclic) noexcept {
    const auto admitted = admit(topology);
    if (!admitted) return admitted.error();
    if (!writable(*admitted, cyclic)) return RGRAPH_INVALID_ARGUMENT;
    Components components(*admitted, cyclic);
    if (!components.ready()) return RGRAPH_NO_MEMORY;
    components.run();
    return RGRAPH_OK;
}

rgraph_status rgraph_relied(const rgraph_topology *topology, const uint8_t *active, uint8_t *out) noexcept {
    const auto admitted = admit(topology);
    if (!admitted) return admitted.error();
    if (!writable(*admitted, active) || !writable(*admitted, out)) return RGRAPH_INVALID_ARGUMENT;
    return relied(*admitted, active, out);
}

rgraph_status rgraph_resolve(const rgraph_consumer *consumer, const rgraph_offer *offers, uint32_t count,
                             uint32_t *order, uint32_t *chosen, uint32_t *verdict) noexcept {
    const auto query = admit(consumer, offers, count, order, chosen, verdict);
    if (!query) return query.error();
    const bool many = query->consumer.cardinality == RGRAPH_MANY;
    const std::uint32_t taken = many ? fan_in(*query, order) : nearest(*query, order);
    rank(query->offers, order, taken);
    *chosen = taken;
    *verdict = verdict_of(*query, order, taken);
    return RGRAPH_OK;
}
