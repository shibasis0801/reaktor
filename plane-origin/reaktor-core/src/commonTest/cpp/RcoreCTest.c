#include "reaktor/core/rcore.h"

#include <stdio.h>

static int failures;

static void expect(int condition, const char *what) {
    if (!condition) {
        fprintf(stderr, "C11 ABI check failed: %s\n", what);
        ++failures;
    }
}

int main(void) {
    static const uint16_t space[] = {'r', 'e', 'a', 'k', 't', 'o', 'r', '.', 'n', 'o', 'd', 'e', ':'};
    static const uint16_t name[] = {'f', 'e', 'e', 'd'};
    rcore_uuid direct;
    rcore_uuid node;
    rcore_clock_reading last = {1000, 0, 0};
    rcore_clock_reading next;
    uint32_t joined = 0;

    expect(rcore_abi_version() == RCORE_ABI_VERSION, "ABI version");
    expect(rcore_spec_fingerprint() == RCORE_SPEC_FINGERPRINT, "spec fingerprint");
    expect(rcore_truth_join(RCORE_TRUTH_LIVE, RCORE_TRUTH_STALE, &joined) == RCORE_OK, "join status");
    expect(joined == RCORE_TRUTH_STALE, "join result");
    expect(rcore_truth_join_all(NULL, 0, &joined) == RCORE_OK && joined == RCORE_TRUTH_UNKNOWN, "empty join");
    expect(rcore_stable_uuid(space, 13, name, 4, &direct) == RCORE_OK, "stable uuid");
    expect(rcore_stable_node_id(NULL, 0, name, 4, &node) == RCORE_OK, "stable node id");
    expect(direct.most == node.most && direct.least == node.least, "a root node id is its namespaced name");
    expect(rcore_clock_monotonic_next(&last, 999, &next) == RCORE_OK, "clock next");
    expect(next.wall_millis == 1000 && next.counter == 1, "a clock standing still counts up");
    expect(rcore_truth_rank(RCORE_TRUTH_COUNT, &joined) == RCORE_INVALID_ARGUMENT, "rank refuses unknown codes");
    return failures == 0 ? 0 : 1;
}
