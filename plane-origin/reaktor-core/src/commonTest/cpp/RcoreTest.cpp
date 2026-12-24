#include "reaktor/core/rcore.h"

#include <array>
#include <cstdio>
#include <string_view>
#include <vector>

namespace {

int failures = 0;

void expect(bool condition, std::string_view what) {
    if (!condition) {
        std::fprintf(stderr, "rcore check failed: %.*s\n", static_cast<int>(what.size()), what.data());
        ++failures;
    }
}

std::vector<uint16_t> units(std::u16string_view text) { return {text.begin(), text.end()}; }

rcore_uuid node(std::u16string_view parent, std::u16string_view name) {
    const auto parentUnits = units(parent);
    const auto nameUnits = units(name);
    rcore_uuid id{};
    expect(rcore_stable_node_id(parentUnits.data(), parentUnits.size(), nameUnits.data(), nameUnits.size(), &id) ==
               RCORE_OK,
           "node id status");
    return id;
}

bool same(const rcore_uuid &first, const rcore_uuid &second) {
    return first.most == second.most && first.least == second.least;
}

void truthLattice() {
    for (uint32_t first = 0; first < RCORE_TRUTH_COUNT; ++first) {
        for (uint32_t second = 0; second < RCORE_TRUTH_COUNT; ++second) {
            uint32_t forward = 0;
            uint32_t backward = 0;
            expect(rcore_truth_join(first, second, &forward) == RCORE_OK, "join status");
            expect(rcore_truth_join(second, first, &backward) == RCORE_OK, "join status");
            expect(forward == backward, "join commutes");
            expect(forward == first || forward == second, "join picks an operand");
        }
        uint32_t idempotent = 0;
        expect(rcore_truth_join(first, first, &idempotent) == RCORE_OK && idempotent == first, "join is idempotent");
    }
    uint32_t rank = 0;
    expect(rcore_truth_rank(RCORE_TRUTH_IMPORTED, &rank) == RCORE_OK && rank == 1, "Imported proves health");
    expect(rcore_truth_rank(RCORE_TRUTH_UNKNOWN, &rank) == RCORE_OK && rank == 8, "Unknown is weakest");
    const std::array<uint32_t, 3> mixed = {RCORE_TRUTH_SOURCE, RCORE_TRUTH_STALE, RCORE_TRUTH_INFERRED};
    uint32_t joined = 0;
    expect(rcore_truth_join_all(mixed.data(), mixed.size(), &joined) == RCORE_OK && joined == RCORE_TRUTH_STALE,
           "join of many");
}

void stableIds() {
    const rcore_uuid feed = node(u"app.session", u"feed");
    expect(same(feed, node(u".app.session.", u".feed.")), "dots are trimmed from both ends");
    expect(!same(feed, node(u"app.profile", u"feed")), "a different place is a different id");
    expect(((feed.most >> 12U) & 0xfU) == 5U, "version nibble is 5");
    expect((feed.least >> 62U) == 2U, "variant is RFC 4122");

    rcore_uuid utf8{};
    expect(rcore_stable_node_id_utf8("app.session", 11, "feed", 4, &utf8) == RCORE_OK, "utf8 node id");
    expect(same(feed, utf8), "UTF-8 and UTF-16 agree");

    const auto emoji = units(u"café\U0001F600");
    rcore_uuid wide{};
    rcore_uuid narrow{};
    const auto root = units(u"r:");
    expect(rcore_stable_uuid(root.data(), root.size(), emoji.data(), emoji.size(), &wide) == RCORE_OK, "utf16 uuid");
    const char encoded[] = "caf\xc3\xa9\xf0\x9f\x98\x80";
    expect(rcore_stable_uuid_utf8("r:", 2, encoded, sizeof encoded - 1, &narrow) == RCORE_OK, "utf8 uuid");
    expect(same(wide, narrow), "supplementary characters hash as surrogate pairs");

    expect(rcore_stable_uuid_utf8("r:", 2, "\xed\xa0\x80", 3, &narrow) == RCORE_INVALID_ARGUMENT, "UTF-8 surrogate");
    expect(rcore_stable_uuid_utf8("r:", 2, "\xc0\xaf", 2, &narrow) == RCORE_INVALID_ARGUMENT, "overlong");
    expect(rcore_stable_uuid_utf8("r", 1, "x", 1, &narrow) == RCORE_INVALID_ARGUMENT, "namespace terminator");
    expect(rcore_stable_uuid(nullptr, 3, nullptr, 0, &narrow) == RCORE_INVALID_ARGUMENT, "null with a length");

    rcore_uuid child{};
    const auto leaf = units(u"feed");
    expect(rcore_stable_child_id(&feed, leaf.data(), leaf.size(), &child) == RCORE_OK, "child id");
    expect(!same(child, feed), "a child differs from its parent");
}

void hybridClock() {
    rcore_clock_reading reading{0, 0, 0};
    rcore_clock_reading next{};
    for (int64_t now : {5, 5, 4, 9, -3}) {
        expect(rcore_clock_monotonic_next(&reading, now, &next) == RCORE_OK, "next status");
        int32_t order = 0;
        expect(rcore_clock_compare(&reading, &next, &order) == RCORE_OK && order == -1, "readings only move forward");
        reading = next;
    }
    const rcore_clock_reading full{7, RCORE_CLOCK_MAX_COUNTER, 0};
    expect(rcore_clock_monotonic_next(&full, 7, &next) == RCORE_OK && next.wall_millis == 8 && next.counter == 0,
           "a full counter borrows a millisecond");
    const rcore_clock_reading ahead{100000, 3, 0};
    expect(rcore_clock_observe(&reading, &ahead, 0, 10, &next) == RCORE_REJECTED, "drift is refused");
    expect(rcore_clock_observe(&reading, &ahead, 99995, 10, &next) == RCORE_OK && next.wall_millis == 100000 &&
               next.counter == 4,
           "a remote lead is adopted");
    const rcore_clock_reading torn{1, 0, 9};
    expect(rcore_clock_monotonic_next(&torn, 0, &next) == RCORE_INVALID_ARGUMENT, "reserved must be zero");
}

}  // namespace

int main() {
    truthLattice();
    stableIds();
    hybridClock();
    if (failures == 0) std::puts("rcore: all checks passed");
    return failures == 0 ? 0 : 1;
}
