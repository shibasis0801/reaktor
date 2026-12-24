#include "reaktor/work/rwork.h"

#include <assert.h>

_Static_assert(sizeof(rwork_step_snapshot) == 64, "step layout");
_Static_assert(offsetof(rwork_step_snapshot, times_present) == 56, "time flags offset");
_Static_assert(sizeof(rwork_step_result) == 72, "step result layout");
_Static_assert(sizeof(rwork_reduce_input) == 56, "input layout");
_Static_assert(offsetof(rwork_reduce_input, event_fence) == 48, "event fence offset");
_Static_assert(sizeof(rwork_reduce_output) == 56, "output layout");
_Static_assert(offsetof(rwork_reduce_output, steps) == 40, "output steps offset");
_Static_assert(sizeof(rwork_adoption_input) == 28, "adoption layout");
_Static_assert(sizeof(rwork_effect_key_input) == 80, "effect key layout");
_Static_assert(offsetof(rwork_effect_key_input, effect_epoch) == 64, "effect epoch offset");

int main(void) {
    assert(rwork_abi_version() == RWORK_ABI_VERSION);
    assert(rwork_spec_fingerprint() == RWORK_SPEC_FINGERPRINT);
    const rwork_step_snapshot step = {
        .state = RWORK_STEP_PENDING, .flags = RWORK_STEP_FLAG_READY, .lease_duration_ms = 10
    };
    const rwork_reduce_input input = {
        .run_state = RWORK_RUN_RUNNING, .event_kind = RWORK_EVENT_TICK, .event_step_index = -1,
        .now_ms = 42, .capacity = 1, .steps = &step, .step_count = 1
    };
    rwork_step_result next = {0};
    rwork_reduce_output output = {0};
    assert(rwork_reduce(&input, &output) == RWORK_ERR_BUFFER_TOO_SMALL);
    output.steps = &next;
    output.step_capacity = 1;
    assert(rwork_reduce(&input, &output) == RWORK_OK);
    assert(next.next.state == RWORK_STEP_RUNNING && next.next.lease_until_ms == 52);
    assert(next.commands_mask == RWORK_CMD_CLAIM_STEP && output.claimed_step_index == 0);
    return 0;
}
