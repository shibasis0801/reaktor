#include "reaktor/graph/rgraph.h"

#include <stdio.h>
#include <string.h>

static int failures;

static void expect(int condition, const char *what) {
    if (!condition) {
        fprintf(stderr, "C11 ABI check failed: %s\n", what);
        ++failures;
    }
}

static int same(const uint32_t *actual, const uint32_t *expected, size_t count) {
    return memcmp(actual, expected, count * sizeof(uint32_t)) == 0;
}

static void topology_queries(void) {
    static const uint32_t offsets[] = {0, 2, 3, 3, 4};
    static const uint32_t providers[] = {1, 2, 2, 3};
    static const uint8_t everyone[] = {1, 1, 1, 1};
    static const uint32_t teardown[] = {3, 0, 1, 2};
    const rgraph_topology topology = {4, 4, offsets, providers};
    uint32_t order[4] = {0};
    uint8_t cyclic[4] = {0};
    uint8_t relied[4] = {0};

    expect(rgraph_topology_check(&topology) == RGRAPH_OK, "a topology is admitted");
    expect(rgraph_teardown(&topology, order) == RGRAPH_OK && same(order, teardown, 4), "consumers go first");
    expect(rgraph_cycles(&topology, cyclic) == RGRAPH_OK && cyclic[3] == 1 && cyclic[0] + cyclic[1] + cyclic[2] == 0,
           "only the member consuming from itself is cyclic");
    expect(rgraph_relied(&topology, everyone, relied) == RGRAPH_OK && relied[1] == 1 && relied[2] == 1 &&
               relied[0] == 0 && relied[3] == 0,
           "providers of other active members are relied on");
    expect(rgraph_teardown(NULL, order) == RGRAPH_INVALID_ARGUMENT, "no topology");
    expect(rgraph_teardown(&topology, NULL) == RGRAPH_INVALID_ARGUMENT, "no order to write");
}

static void offer_resolution(void) {
    static const rgraph_offer offers[] = {{0, 7, 1, 0, 0}, {0, 7, 5, 2, 0}, {0, 3, 9, 0, 0}, {1, 7, 9, 0, 1}};
    static const rgraph_offer level[] = {{0, 7, 4, 4, 0}, {0, 7, 4, 4, 0}};
    static const uint32_t ranked[] = {1, 0};
    static const uint32_t fanned[] = {3, 1, 0};
    rgraph_consumer consumer = {RGRAPH_ONE, 7, 0, RGRAPH_PASS_ANY};
    uint32_t order[4] = {0};
    uint32_t chosen = 0;
    uint32_t verdict = 0;

    expect(rgraph_resolve(&consumer, offers, 4, order, &chosen, &verdict) == RGRAPH_OK && chosen == 2 &&
               verdict == RGRAPH_CHOSEN && same(order, ranked, 2),
           "the nearest scope ranks by priority");
    consumer.pass = RGRAPH_PASS_KEYED;
    expect(rgraph_resolve(&consumer, offers, 4, order, &chosen, &verdict) == RGRAPH_OK && chosen == 1 &&
               order[0] == 3,
           "the keyed pass reaches past scopes without a key match");
    consumer.cardinality = RGRAPH_MANY;
    consumer.pass = RGRAPH_PASS_ANY;
    expect(rgraph_resolve(&consumer, offers, 4, order, &chosen, &verdict) == RGRAPH_OK && chosen == 3 &&
               same(order, fanned, 3),
           "fan-in takes every admitted offer");
    consumer.cardinality = RGRAPH_OPTIONAL;
    expect(rgraph_resolve(&consumer, level, 2, order, &chosen, &verdict) == RGRAPH_OK && verdict == RGRAPH_AMBIGUOUS,
           "two level offers are ambiguous");
    consumer.cardinality = RGRAPH_ONE;
    expect(rgraph_resolve(&consumer, NULL, 0, NULL, &chosen, &verdict) == RGRAPH_OK && chosen == 0 &&
               verdict == RGRAPH_MISSING,
           "one with nothing offered is missing");
    consumer.pass = 2;
    expect(rgraph_resolve(&consumer, offers, 4, order, &chosen, &verdict) == RGRAPH_INVALID_ARGUMENT, "unknown pass");
}

int main(void) {
    expect(rgraph_abi_version() == RGRAPH_ABI_VERSION, "ABI version");
    expect(rgraph_spec_fingerprint() == RGRAPH_SPEC_FINGERPRINT, "spec fingerprint");
    topology_queries();
    offer_resolution();
    return failures == 0 ? 0 : 1;
}
