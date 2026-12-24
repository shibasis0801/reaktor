#include "reaktor/work/rwork.h"

#include <array>
#include <cassert>
#include <string_view>

namespace {

template<size_t N>
rwork_reduce_input tick(const rwork_step_snapshot (&steps)[N], int64_t now) {
    return {RWORK_RUN_RUNNING, RWORK_EVENT_TICK, -1, 0, 2, 0, now, steps, N, 0};
}

template<size_t N>
rwork_reduce_output reduce(const rwork_reduce_input &input, rwork_step_result (&steps)[N]) {
    rwork_reduce_output out{};
    out.steps = steps;
    out.step_capacity = N;
    assert(rwork_reduce(&input, &out) == RWORK_OK);
    return out;
}

void test_complete_next_state_and_commands() {
    const rwork_step_snapshot pending{RWORK_STEP_PENDING, 0, 0, RWORK_STEP_FLAG_READY, 0, 0, 0, 0, 10, 0, 0};
    const rwork_step_snapshot steps[] = {pending, pending, pending};
    rwork_step_result next[3]{};
    auto input = tick(steps, INT64_MIN);
    const auto out = reduce(input, next);
    assert(out.has_next_wake && out.next_wake_ms == INT64_MIN);
    assert(out.commands_mask == (RWORK_CMD_CLAIM_STEP | RWORK_CMD_SCHEDULE_WAKE));
    assert(out.claimed_step_index == 0 && out.next_run_state == RWORK_RUN_RUNNING);
    for (size_t i = 0; i < 2; ++i) {
        assert(next[i].commands_mask == RWORK_CMD_CLAIM_STEP && next[i].next.state == RWORK_STEP_RUNNING);
        assert(next[i].next.attempt == 1 && next[i].next.fence == 1);
        assert(next[i].next.lease_until_ms == INT64_MIN + 10);
    }
    assert(next[2].commands_mask == 0 && next[2].next.state == RWORK_STEP_PENDING);
    assert(steps[0].attempt == 0 && steps[0].state == RWORK_STEP_PENDING);

    input.now_ms = INT64_MAX - 1;
    const auto near_end = reduce(input, next);
    assert(near_end.has_next_wake && next[0].next.lease_until_ms == INT64_MAX);
    input.now_ms = INT64_MAX;
    assert(reduce(input, next).next_run_state == RWORK_RUN_BLOCKED);
    assert(next[0].next.state == RWORK_STEP_UNKNOWN);
}

void test_fenced_completion_and_expiry() {
    const rwork_step_snapshot steps[] = {
        {RWORK_STEP_RUNNING, 1, 0, RWORK_STEP_FLAG_RETRIABLE, 17, 50, 0, 0, 30, RWORK_TIME_LEASE, 0},
    };
    auto input = tick(steps, 49);
    input.event_kind = RWORK_EVENT_STEP_SUCCEEDED;
    input.event_step_index = 0;
    input.has_event_fence = 1;
    input.event_fence = 16;
    rwork_step_result next[1]{};
    assert(reduce(input, next).next_run_state == RWORK_RUN_RUNNING);
    assert(next[0].next.state == RWORK_STEP_RUNNING);

    input.event_fence = 17;
    assert(reduce(input, next).next_run_state == RWORK_RUN_SUCCEEDED);
    assert(next[0].next.state == RWORK_STEP_SUCCEEDED && next[0].next.ended_at_ms == 49);

    input.now_ms = 50;
    const auto expired = reduce(input, next);
    assert(expired.next_run_state == RWORK_RUN_WAITING && next[0].next.state == RWORK_STEP_PENDING);
    assert(next[0].next.fence == 18 && next[0].next.due_at_ms == 1050);
}

void test_reverse_undo_and_cancel_persistence() {
    const rwork_step_snapshot completed{
        RWORK_STEP_SUCCEEDED, 1, 0, RWORK_STEP_FLAG_HAS_UNDO, 1, 0, 0, 20, 10, RWORK_TIME_ENDED, 0
    };
    rwork_step_snapshot steps[] = {completed, completed, completed};
    steps[0].ended_at_ms = 10;
    auto input = tick(steps, 50);
    input.event_kind = RWORK_EVENT_CANCEL_REQUESTED;
    rwork_step_result next[3]{};
    const auto out = reduce(input, next);
    assert(out.next_run_state == RWORK_RUN_COMPENSATING && out.undoing_step_index == 2);
    assert((out.next_run_flags & RWORK_RUN_FLAG_CANCEL_REQUESTED) != 0);
    assert(next[2].commands_mask == RWORK_CMD_START_UNDO);

    for (size_t i = 0; i < 3; ++i) steps[i] = next[i].next;
    input.run_state = out.next_run_state;
    input.flags = out.next_run_flags;
    input.event_kind = RWORK_EVENT_UNDO_SUCCEEDED;
    input.event_step_index = 2;
    input.has_event_fence = 1;
    input.event_fence = steps[2].fence;
    assert(reduce(input, next).undoing_step_index == 1);
    assert(next[2].next.state == RWORK_STEP_UNDONE && next[1].next.state == RWORK_STEP_UNDOING);
}

void test_adoption_and_cursor() {
    rwork_adoption_input input{1, 1, 1, 1, 1, 1, 0};
    uint32_t result = 0;
    assert(rwork_resolve_adoption(&input, &result) == RWORK_OK && result == RWORK_ADOPT_SAME);
    input.exact_matches_target = 0;
    assert(rwork_resolve_adoption(&input, &result) == RWORK_OK && result == RWORK_ADOPT_PINNED);
    input.exact_matches_pinned = 0;
    assert(rwork_resolve_adoption(&input, &result) == RWORK_OK && result == RWORK_ADOPT_QUARANTINE);
    input.has_inflight_step = 0;
    assert(rwork_resolve_adoption(&input, &result) == RWORK_OK && result == RWORK_ADOPT_MIGRATE);
    input.migration_matches_and_fits = 0;
    assert(rwork_resolve_adoption(&input, &result) == RWORK_OK && result == RWORK_ADOPT_COMPATIBLE);
    assert(rwork_cursor_phase(5, 10, 14, &result) == RWORK_OK && result == RWORK_CONSUMER_LEASED);
    assert(rwork_cursor_phase(5, 10, 15, &result) == RWORK_OK && result == RWORK_CONSUMER_EXPIRED);
    assert(rwork_cursor_phase(INT64_MAX - 2, 3, INT64_MAX, &result) == RWORK_OK && result == RWORK_CONSUMER_LEASED);
    assert(rwork_cursor_phase(INT64_MIN, 1, INT64_MIN + 1, &result) == RWORK_OK && result == RWORK_CONSUMER_EXPIRED);
    assert(rwork_cursor_phase(0, 0, 0, &result) == RWORK_ERR_INVALID_ARGUMENT);
    assert(rwork_backoff_ms(INT32_MIN) == 1000 && rwork_backoff_ms(INT32_MAX) == 60000);
}

void effect_equals(const rwork_effect_key_input &input, std::string_view expected) {
    std::array<char, 65> key{};
    assert(rwork_effect_key(&input, key.data(), 64) == RWORK_ERR_BUFFER_TOO_SMALL);
    assert(rwork_effect_key(&input, key.data(), key.size()) == RWORK_OK);
    assert(std::string_view(key.data()) == expected);
}

void test_effect_keys() {
    rwork_effect_key_input input{{"scope", 5}, {"r", 1}, {"new", 3}, {"old", 3}, 0, RWORK_ACTION_FORWARD, 1};
    effect_equals(input, "0bc3fe9c0306f2a38a7431c70176442d4b57516b4201730db1363e44a01765cc");
    input.effect_epoch = 1;
    effect_equals(input, "1b37bf3661413175ca52aa844c14a945fb25afe58b4adce203457bd517cb4845");
    input.effect_epoch = 0;
    input.action = RWORK_ACTION_UNDO;
    effect_equals(input, "88e6c9e4293081baeb8e179a6fe7551d8b5db318b13e696ab26012afe9783328");
    input.action = RWORK_ACTION_FORWARD;
    input.effect_path_override = {nullptr, 0};
    effect_equals(input, "03c9613b734b21901a0310feaca00eb396ba15342f016107c4840a0390ab5455");
    input = {{"é", 2}, {"r", 1}, {"🌱\0", 5}, {}, 1, RWORK_ACTION_UNDO, 0};
    effect_equals(input, "67a960656b14f6692086e0ee0e51e3fda08e28d7db26f82984b26b7cdfaa471d");
}

} // namespace

int main() {
    test_complete_next_state_and_commands();
    test_fenced_completion_and_expiry();
    test_reverse_undo_and_cancel_persistence();
    test_adoption_and_cursor();
    test_effect_keys();
}
