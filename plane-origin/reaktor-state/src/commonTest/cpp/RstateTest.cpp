#include "reaktor/state/rstate.h"

#include <cstdint>
#include <cstdio>
#include <functional>
#include <string_view>
#include <vector>

namespace {

int failures = 0;

void expect(bool condition, std::string_view what) {
    if (!condition) {
        std::fprintf(stderr, "rstate check failed: %.*s\n", static_cast<int>(what.size()), what.data());
        ++failures;
    }
}

struct Machine {
    std::uint32_t states;
    std::uint32_t moves;
    std::vector<std::int32_t> target;
    std::vector<std::uint32_t> choice;
    std::vector<std::uint32_t> reach;
    std::vector<std::uint32_t> finals;

    std::uint32_t words() const { return (states + 31) / 32; }

    rstate_table table() const {
        return {states, moves, target.data(), choice.data(), reach.data(), finals.data()};
    }

    void land(std::uint32_t state, std::uint32_t move, std::uint32_t into) {
        const std::size_t cell = std::size_t{state} * moves + move;
        target[cell] = static_cast<std::int32_t>(into);
        reach[state * words() + into / 32] |= 1U << (into % 32);
    }

    void choose(std::uint32_t state, std::uint32_t move, std::uint32_t into) {
        const std::size_t cell = std::size_t{state} * moves + move;
        target[cell] = RSTATE_CHOICE;
        choice[cell * words() + into / 32] |= 1U << (into % 32);
        reach[state * words() + into / 32] |= 1U << (into % 32);
    }
};

Machine machine(std::uint32_t states, std::uint32_t moves) {
    const std::uint32_t words = (states + 31) / 32;
    return {states, moves, std::vector<std::int32_t>(std::size_t{states} * moves, RSTATE_CLOSED),
            std::vector<std::uint32_t>(std::size_t{states} * moves * words), std::vector<std::uint32_t>(states * words),
            std::vector<std::uint32_t>(words)};
}

Machine ring() {
    Machine ring = machine(40, 2);
    for (std::uint32_t state = 0; state + 1 < 40; ++state) ring.land(state, 0, state + 1);
    ring.choose(3, 1, 0);
    ring.choose(3, 1, 37);
    ring.finals[39 / 32] |= 1U << (39 % 32);
    return ring;
}

void admitsCompiledTables() {
    const Machine admitted = ring();
    const rstate_table table = admitted.table();
    expect(rstate_table_check(&table) == RSTATE_OK, "a two-word ring is admitted");
    std::uint32_t answer = 0;
    expect(rstate_reaches(&table, 3, 37, &answer) == RSTATE_OK && answer == 1, "reach spans words");
    expect(rstate_step(&table, 3, 1, 37, &answer) == RSTATE_OK && answer == 37, "a choice lands past a word");
    expect(rstate_step(&table, 3, 1, 36, &answer) == RSTATE_REJECTED, "a choice refuses other states");
    expect(rstate_step(&table, 4, 0, 6, &answer) == RSTATE_REJECTED, "a deterministic move has one target");
    expect(rstate_step(&table, 4, 0, 40, &answer) == RSTATE_INVALID_ARGUMENT, "targets stay inside the table");
    expect(rstate_is_final(&table, 39, &answer) == RSTATE_OK && answer == 1, "the end of the ring is final");
    const Machine empty = machine(1, 0);
    const rstate_table bare = {1, 0, nullptr, nullptr, empty.reach.data(), empty.finals.data()};
    expect(rstate_table_check(&bare) == RSTATE_OK, "a machine without moves needs no cells");
}

void refuses(std::string_view what, const std::function<void(Machine &)> &corrupt) {
    Machine broken = ring();
    corrupt(broken);
    const rstate_table table = broken.table();
    expect(rstate_table_check(&table) == RSTATE_INVALID_ARGUMENT, what);
}

void refusesCorruptTables() {
    refuses("a cell past the states", [](Machine &m) { m.target[0] = 40; });
    refuses("a cell below choice", [](Machine &m) { m.target[0] = -3; });
    refuses("a choice set on a deterministic cell", [](Machine &m) { m.choice[0] = 1; });
    refuses("a choice cell that lands nowhere", [](Machine &m) { m.choice[(3 * 2 + 1) * 2] = 0; m.choice[(3 * 2 + 1) * 2 + 1] = 0; });
    refuses("a reach set that is not its moves", [](Machine &m) { m.reach[0] |= 4; });
    refuses("a bit past the state count", [](Machine &m) { m.finals[1] |= 1U << 9; });
    refuses("a final state with an open move", [](Machine &m) { m.finals[0] |= 1; });
    refuses("no states", [](Machine &m) { m.states = 0; });
    rstate_table missing = ring().table();
    missing.reach = nullptr;
    expect(rstate_table_check(&missing) == RSTATE_INVALID_ARGUMENT, "a missing array");
    const rstate_table huge = {40000, 1000, nullptr, nullptr, nullptr, nullptr};
    expect(rstate_table_check(&huge) == RSTATE_INVALID_ARGUMENT, "a table past the word bound");
    expect(rstate_table_check(nullptr) == RSTATE_INVALID_ARGUMENT, "no table");
}

void inertialLifecycle() {
    std::uint32_t phase = RSTATE_INACTIVE;
    for (const std::uint32_t signal : {RSTATE_ACTIVATE, RSTATE_ACTIVATED, RSTATE_DEACTIVATE, RSTATE_DEACTIVATED}) {
        expect(rstate_inertial_step(phase, signal, &phase) == RSTATE_OK, "a full cycle settles");
    }
    expect(phase == RSTATE_INACTIVE, "a full cycle ends where it began");
    std::uint32_t next = 0;
    expect(rstate_inertial_step(RSTATE_ACTIVATING, RSTATE_DEACTIVATE, &next) == RSTATE_REJECTED,
           "activation finishes before deactivation is heard");
    expect(rstate_inertial_step(RSTATE_DEACTIVATING, RSTATE_ACTIVATE, &next) == RSTATE_REJECTED,
           "deactivation finishes before activation is heard");
    expect(rstate_inertial_step(RSTATE_ACTIVE, RSTATE_STALL, &next) == RSTATE_REJECTED, "only motion stalls");
    for (std::uint32_t signal = 0; signal < RSTATE_SIGNAL_COUNT; ++signal) {
        expect(rstate_inertial_step(RSTATE_FAILED, signal, &next) == RSTATE_REJECTED, "failure is final");
    }
    expect(rstate_inertial_step(RSTATE_ACTIVE, RSTATE_SIGNAL_COUNT, &next) == RSTATE_INVALID_ARGUMENT, "unknown signal");
    expect(rstate_inertial_step(RSTATE_ACTIVE, RSTATE_FAIL, nullptr) == RSTATE_INVALID_ARGUMENT, "no output");
}

}  // namespace

int main() {
    admitsCompiledTables();
    refusesCorruptTables();
    inertialLifecycle();
    if (failures == 0) std::puts("rstate: all checks passed");
    return failures == 0 ? 0 : 1;
}
