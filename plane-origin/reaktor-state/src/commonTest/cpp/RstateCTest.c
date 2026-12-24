#include "reaktor/state/rstate.h"

#include <stdio.h>

static int failures;

static void expect(int condition, const char *what) {
    if (!condition) {
        fprintf(stderr, "C11 ABI check failed: %s\n", what);
        ++failures;
    }
}

int main(void) {
    static const int32_t target[] = {1, RSTATE_CLOSED, RSTATE_CLOSED, RSTATE_CHOICE, RSTATE_CLOSED, RSTATE_CLOSED};
    static const uint32_t choice[] = {0, 0, 0, 5, 0, 0};
    static const uint32_t reach[] = {2, 5, 0};
    static const uint32_t finals[] = {4};
    const rstate_table table = {3, 2, target, choice, reach, finals};
    int32_t cell = 0;
    uint32_t answer = 0;

    expect(rstate_abi_version() == RSTATE_ABI_VERSION, "ABI version");
    expect(rstate_spec_fingerprint() == RSTATE_SPEC_FINGERPRINT, "spec fingerprint");
    expect(rstate_table_check(&table) == RSTATE_OK, "a compiled table is admitted");
    expect(rstate_next(&table, 0, 0, &cell) == RSTATE_OK && cell == 1, "a deterministic cell");
    expect(rstate_next(&table, 1, 1, &cell) == RSTATE_OK && cell == RSTATE_CHOICE, "a choice cell");
    expect(rstate_allows(&table, 1, 1, 2, &answer) == RSTATE_OK && answer == 1, "a choice may land in a final");
    expect(rstate_step(&table, 1, 1, RSTATE_ANY, &answer) == RSTATE_REJECTED, "a choice needs a target");
    expect(rstate_step(&table, 0, 0, RSTATE_ANY, &answer) == RSTATE_OK && answer == 1, "a move lands");
    expect(rstate_is_final(&table, 2, &answer) == RSTATE_OK && answer == 1, "a final state");
    expect(rstate_inertial_step(RSTATE_INACTIVE, RSTATE_ACTIVATE, &answer) == RSTATE_OK &&
               answer == RSTATE_ACTIVATING,
           "activation starts");
    expect(rstate_inertial_step(RSTATE_FAILED, RSTATE_ACTIVATE, &answer) == RSTATE_REJECTED, "failure is final");
    expect(rstate_inertial_step(RSTATE_PHASE_COUNT, 0, &answer) == RSTATE_INVALID_ARGUMENT, "unknown phase");
    expect(rstate_next(NULL, 0, 0, &cell) == RSTATE_INVALID_ARGUMENT, "no table");
    return failures == 0 ? 0 : 1;
}
