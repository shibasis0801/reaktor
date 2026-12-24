#include "reaktor/state/rstate.h"

#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <expected>
#include <initializer_list>
#include <span>

namespace reaktor::state {
namespace {

template <class T>
using Result = std::expected<T, rstate_status>;

constexpr std::uint32_t kBitsPerWord = 32;

struct Shape {
    std::uint32_t states;
    std::uint32_t moves;
    std::size_t words;
    std::span<const std::int32_t> target;
    std::span<const std::uint32_t> choice;
    std::span<const std::uint32_t> reach;
    std::span<const std::uint32_t> finals;

    constexpr std::size_t cell(std::uint32_t state, std::uint32_t move) const noexcept {
        return std::size_t{state} * moves + move;
    }

    constexpr std::span<const std::uint32_t> choices(std::size_t cell) const noexcept {
        return choice.subspan(cell * words, words);
    }

    constexpr std::span<const std::uint32_t> reached(std::uint32_t state) const noexcept {
        return reach.subspan(std::size_t{state} * words, words);
    }
};

constexpr std::size_t words_for(std::uint64_t states) noexcept {
    return static_cast<std::size_t>((states + kBitsPerWord - 1) / kBitsPerWord);
}

constexpr bool has(const std::uint32_t *set, std::uint32_t bit) noexcept {
    return ((set[bit / kBitsPerWord] >> (bit % kBitsPerWord)) & 1U) != 0;
}

template <class Word>
constexpr Result<std::span<const Word>> borrow(const Word *data, std::uint64_t length) noexcept {
    if (data == nullptr && length != 0) return std::unexpected(RSTATE_INVALID_ARGUMENT);
    return std::span<const Word>(data, static_cast<std::size_t>(length));
}

Result<Shape> shape(const rstate_table *table) noexcept {
    if (table == nullptr || table->states == 0) return std::unexpected(RSTATE_INVALID_ARGUMENT);
    const std::uint64_t states = table->states;
    const std::uint64_t words = words_for(states);
    const std::uint64_t cells = states * table->moves;
    if (states * std::max<std::uint64_t>(table->moves, 1) * words > RSTATE_MAX_WORDS) {
        return std::unexpected(RSTATE_INVALID_ARGUMENT);
    }
    const auto target = borrow(table->target, cells);
    const auto choice = borrow(table->choice, cells * words);
    const auto reach = borrow(table->reach, states * words);
    const auto finals = borrow(table->finals, words);
    if (!target || !choice || !reach || !finals) return std::unexpected(RSTATE_INVALID_ARGUMENT);
    return Shape{table->states, table->moves, static_cast<std::size_t>(words), *target, *choice, *reach, *finals};
}

constexpr bool bounded(std::span<const std::uint32_t> set, std::uint32_t states) noexcept {
    const auto spare = static_cast<std::uint32_t>(set.size() * kBitsPerWord - states);
    return spare == 0 || (set.back() >> (kBitsPerWord - spare)) == 0;
}

constexpr bool empty(std::span<const std::uint32_t> set) noexcept {
    return std::ranges::all_of(set, [](std::uint32_t word) { return word == 0; });
}

bool cells_admissible(const Shape &table) noexcept {
    for (std::size_t cell = 0; cell < table.target.size(); ++cell) {
        const std::int32_t value = table.target[cell];
        const auto choices = table.choices(cell);
        if (value < RSTATE_CHOICE || value >= static_cast<std::int64_t>(table.states)) return false;
        if (!bounded(choices, table.states) || (value == RSTATE_CHOICE) == empty(choices)) return false;
    }
    return true;
}

std::uint32_t landings(const Shape &table, std::uint32_t state, std::size_t word) noexcept {
    std::uint32_t landed = 0;
    for (std::uint32_t move = 0; move < table.moves; ++move) {
        const std::size_t cell = table.cell(state, move);
        const std::int32_t value = table.target[cell];
        if (value == RSTATE_CHOICE) landed |= table.choices(cell)[word];
        if (value >= 0 && static_cast<std::uint32_t>(value) / kBitsPerWord == word) {
            landed |= 1U << (static_cast<std::uint32_t>(value) % kBitsPerWord);
        }
    }
    return landed;
}

bool state_admissible(const Shape &table, std::uint32_t state) noexcept {
    const auto reached = table.reached(state);
    for (std::size_t word = 0; word < table.words; ++word) {
        if (reached[word] != landings(table, state, word)) return false;
    }
    if (!has(table.finals.data(), state)) return true;
    for (std::uint32_t move = 0; move < table.moves; ++move) {
        if (table.target[table.cell(state, move)] != RSTATE_CLOSED) return false;
    }
    return true;
}

Result<std::int32_t> cell_of(const rstate_table *table, std::uint32_t state, std::uint32_t move) noexcept {
    if (table == nullptr || table->target == nullptr) return std::unexpected(RSTATE_INVALID_ARGUMENT);
    if (state >= table->states || move >= table->moves) return std::unexpected(RSTATE_INVALID_ARGUMENT);
    return table->target[std::size_t{state} * table->moves + move];
}

bool may_choose(const rstate_table &table, std::uint32_t state, std::uint32_t move, std::uint32_t to) noexcept {
    if (table.choice == nullptr) return false;
    const std::size_t cell = std::size_t{state} * table.moves + move;
    return has(table.choice + cell * words_for(table.states), to);
}

Result<bool> allows(const rstate_table *table, std::uint32_t state, std::uint32_t move, std::uint32_t to) noexcept {
    const auto cell = cell_of(table, state, move);
    if (!cell) return std::unexpected(cell.error());
    if (to >= table->states) return std::unexpected(RSTATE_INVALID_ARGUMENT);
    if (*cell >= 0) return static_cast<std::uint32_t>(*cell) == to;
    return *cell == RSTATE_CHOICE && may_choose(*table, state, move, to);
}

Result<bool> reaches(const rstate_table *table, std::uint32_t state, std::uint32_t to) noexcept {
    if (table == nullptr || table->reach == nullptr) return std::unexpected(RSTATE_INVALID_ARGUMENT);
    if (state >= table->states || to >= table->states) return std::unexpected(RSTATE_INVALID_ARGUMENT);
    return has(table->reach + std::size_t{state} * words_for(table->states), to);
}

Result<std::uint32_t> step(const rstate_table *table, std::uint32_t state, std::uint32_t move,
                           std::uint32_t into) noexcept {
    const auto cell = cell_of(table, state, move);
    if (!cell) return std::unexpected(cell.error());
    if (into != RSTATE_ANY && into >= table->states) return std::unexpected(RSTATE_INVALID_ARGUMENT);
    const bool landed = *cell >= 0 ? into == RSTATE_ANY || into == static_cast<std::uint32_t>(*cell)
                                   : *cell == RSTATE_CHOICE && into != RSTATE_ANY &&
                                         may_choose(*table, state, move, into);
    if (!landed) return std::unexpected(RSTATE_REJECTED);
    return *cell >= 0 ? static_cast<std::uint32_t>(*cell) : into;
}

Result<bool> is_final(const rstate_table *table, std::uint32_t state) noexcept {
    if (table == nullptr || table->finals == nullptr || state >= table->states) {
        return std::unexpected(RSTATE_INVALID_ARGUMENT);
    }
    return has(table->finals, state);
}

struct LifecycleMove {
    std::uint32_t signal;
    std::uint32_t from;
    std::uint32_t into;
};

constexpr std::uint32_t phases(std::initializer_list<std::uint32_t> listed) noexcept {
    std::uint32_t mask = 0;
    for (const std::uint32_t phase : listed) mask |= 1U << phase;
    return mask;
}

constexpr std::array<LifecycleMove, RSTATE_SIGNAL_COUNT> kLifecycleMoves{{
    {RSTATE_ACTIVATE, phases({RSTATE_INACTIVE}), RSTATE_ACTIVATING},
    {RSTATE_ACTIVATED, phases({RSTATE_ACTIVATING}), RSTATE_ACTIVE},
    {RSTATE_DEACTIVATE, phases({RSTATE_ACTIVE}), RSTATE_DEACTIVATING},
    {RSTATE_DEACTIVATED, phases({RSTATE_DEACTIVATING}), RSTATE_INACTIVE},
    {RSTATE_FAIL, phases({RSTATE_ACTIVATING, RSTATE_ACTIVE, RSTATE_DEACTIVATING}), RSTATE_FAILED},
    {RSTATE_STALL, phases({RSTATE_ACTIVATING, RSTATE_DEACTIVATING}), RSTATE_FAILED},
}};

constexpr auto kInertial = [] {
    std::array<std::array<std::int32_t, RSTATE_SIGNAL_COUNT>, RSTATE_PHASE_COUNT> table{};
    for (std::uint32_t phase = 0; phase < RSTATE_PHASE_COUNT; ++phase) {
        for (const auto &move : kLifecycleMoves) {
            const bool hears = ((move.from >> phase) & 1U) != 0;
            table[phase][move.signal] = hears ? static_cast<std::int32_t>(move.into) : RSTATE_CLOSED;
        }
    }
    return table;
}();

Result<std::uint32_t> inertial(std::uint32_t phase, std::uint32_t signal) noexcept {
    if (phase >= RSTATE_PHASE_COUNT || signal >= RSTATE_SIGNAL_COUNT) return std::unexpected(RSTATE_INVALID_ARGUMENT);
    const std::int32_t into = kInertial[phase][signal];
    if (into < 0) return std::unexpected(RSTATE_REJECTED);
    return static_cast<std::uint32_t>(into);
}

template <class T, class Out>
rstate_status emit(const Result<T> &result, Out *out) noexcept {
    if (out == nullptr) return RSTATE_INVALID_ARGUMENT;
    if (!result) return result.error();
    *out = static_cast<Out>(*result);
    return RSTATE_OK;
}

}  // namespace
}  // namespace reaktor::state

using namespace reaktor::state;

uint32_t rstate_abi_version(void) noexcept { return RSTATE_ABI_VERSION; }

uint64_t rstate_spec_fingerprint(void) noexcept { return RSTATE_SPEC_FINGERPRINT; }

rstate_status rstate_table_check(const rstate_table *table) noexcept {
    const auto admitted = shape(table);
    if (!admitted) return admitted.error();
    if (!cells_admissible(*admitted) || !bounded(admitted->finals, admitted->states)) return RSTATE_INVALID_ARGUMENT;
    for (std::uint32_t state = 0; state < admitted->states; ++state) {
        if (!state_admissible(*admitted, state)) return RSTATE_INVALID_ARGUMENT;
    }
    return RSTATE_OK;
}

rstate_status rstate_next(const rstate_table *table, uint32_t state, uint32_t move, int32_t *cell) noexcept {
    return emit(cell_of(table, state, move), cell);
}

rstate_status rstate_allows(const rstate_table *table, uint32_t state, uint32_t move, uint32_t to,
                            uint32_t *allowed) noexcept {
    return emit(allows(table, state, move, to), allowed);
}

rstate_status rstate_reaches(const rstate_table *table, uint32_t state, uint32_t to, uint32_t *reached) noexcept {
    return emit(reaches(table, state, to), reached);
}

rstate_status rstate_step(const rstate_table *table, uint32_t state, uint32_t move, uint32_t into,
                          uint32_t *next) noexcept {
    return emit(step(table, state, move, into), next);
}

rstate_status rstate_is_final(const rstate_table *table, uint32_t state, uint32_t *final_state) noexcept {
    return emit(is_final(table, state), final_state);
}

rstate_status rstate_inertial_step(uint32_t phase, uint32_t signal, uint32_t *next) noexcept {
    return emit(inertial(phase, signal), next);
}
