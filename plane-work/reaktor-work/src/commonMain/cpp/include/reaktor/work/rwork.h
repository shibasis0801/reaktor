#ifndef REAKTOR_WORK_RWORK_H
#define REAKTOR_WORK_RWORK_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#define RWORK_NOEXCEPT noexcept
#else
#define RWORK_NOEXCEPT
#endif

#define RWORK_ABI_VERSION 1u
#define RWORK_SPEC_FINGERPRINT UINT64_C(0x3ce6db043db96c68)
#define RWORK_MAX_ATTEMPTS 3

typedef uint32_t rwork_status;

enum rwork_status_code {
    RWORK_OK = 0u,
    RWORK_ERR_INVALID_ARGUMENT = 1u,
    RWORK_ERR_BUFFER_TOO_SMALL = 2u,
    RWORK_ERR_INTERNAL = 3u
};

enum rwork_run_state {
    RWORK_RUN_RUNNING = 0u,
    RWORK_RUN_WAITING = 1u,
    RWORK_RUN_BLOCKED = 2u,
    RWORK_RUN_COMPENSATING = 3u,
    RWORK_RUN_SUCCEEDED = 4u,
    RWORK_RUN_FAILED = 5u,
    RWORK_RUN_CANCELLED = 6u,
    RWORK_RUN_QUARANTINED = 7u
};

enum rwork_step_state {
    RWORK_STEP_PENDING = 0u,
    RWORK_STEP_RUNNING = 1u,
    RWORK_STEP_WAITING = 2u,
    RWORK_STEP_SUCCEEDED = 3u,
    RWORK_STEP_FAILED = 4u,
    RWORK_STEP_SKIPPED = 5u,
    RWORK_STEP_TIMED_OUT = 6u,
    RWORK_STEP_UNKNOWN = 7u,
    RWORK_STEP_CANCELLED = 8u,
    RWORK_STEP_UNDOING = 9u,
    RWORK_STEP_UNDONE = 10u
};

enum rwork_event_kind {
    RWORK_EVENT_TICK = 0u,
    RWORK_EVENT_STEP_SUCCEEDED = 1u,
    RWORK_EVENT_STEP_FAILED = 2u,
    RWORK_EVENT_STEP_INTERRUPTED = 3u,
    RWORK_EVENT_STEP_SKIPPED = 4u,
    RWORK_EVENT_UNDO_SUCCEEDED = 5u,
    RWORK_EVENT_UNDO_INTERRUPTED = 6u,
    RWORK_EVENT_CANCEL_REQUESTED = 7u,
    RWORK_EVENT_SIGNAL_DELIVERED = 8u,
    RWORK_EVENT_LEASE_EXPIRED = 9u,
    RWORK_EVENT_PARENT_NOTIFIED = 10u
};

enum rwork_command_bits {
    RWORK_CMD_NONE = 0u,
    RWORK_CMD_CLAIM_STEP = 1u << 0,
    RWORK_CMD_START_UNDO = 1u << 1,
    RWORK_CMD_SCHEDULE_WAKE = 1u << 2,
    RWORK_CMD_NOTIFY_PARENT = 1u << 3,
    RWORK_CMD_QUARANTINE_RUN = 1u << 4
};

enum rwork_step_flags {
    RWORK_STEP_FLAG_RETRIABLE = 1u << 0,
    RWORK_STEP_FLAG_HAS_RECONCILE = 1u << 1,
    RWORK_STEP_FLAG_HAS_UNDO = 1u << 2,
    RWORK_STEP_FLAG_RECONCILE = 1u << 3,
    RWORK_STEP_FLAG_HANDLED = 1u << 4,
    RWORK_STEP_FLAG_IS_OUTPUT = 1u << 5,
    RWORK_STEP_FLAG_READY = 1u << 6
};

enum rwork_run_flags {
    RWORK_RUN_FLAG_CANCEL_REQUESTED = 1u << 0,
    RWORK_RUN_FLAG_HAS_PARENT = 1u << 1,
    RWORK_RUN_FLAG_PARENT_NOTIFIED = 1u << 2,
    RWORK_RUN_FLAG_COMPENSATING = 1u << 3
};

enum rwork_adoption_kind {
    RWORK_ADOPT_SAME = 0u,
    RWORK_ADOPT_PINNED = 1u,
    RWORK_ADOPT_COMPATIBLE = 2u,
    RWORK_ADOPT_MIGRATE = 3u,
    RWORK_ADOPT_QUARANTINE = 4u
};

enum rwork_consumer_phase {
    RWORK_CONSUMER_LEASED = 0u,
    RWORK_CONSUMER_EXPIRED = 1u
};

enum rwork_effect_action {
    RWORK_ACTION_FORWARD = 0u,
    RWORK_ACTION_UNDO = 1u
};

enum rwork_time_bits {
    RWORK_TIME_LEASE = 1u,
    RWORK_TIME_DUE = 2u,
    RWORK_TIME_ENDED = 4u
};

typedef struct rwork_step_snapshot {
    uint32_t state;
    int32_t attempt;
    int32_t undo_attempt;
    uint32_t flags;
    int64_t fence;
    int64_t lease_until_ms;
    int64_t due_at_ms;
    int64_t ended_at_ms;
    int64_t lease_duration_ms;
    uint32_t times_present;
    uint32_t reserved;
} rwork_step_snapshot;

typedef struct rwork_step_result {
    rwork_step_snapshot next;
    uint32_t commands_mask;
    uint32_t reserved;
} rwork_step_result;

typedef struct rwork_reduce_input {
    uint32_t run_state;
    uint32_t event_kind;
    int32_t event_step_index;
    uint32_t flags;
    int32_t capacity;
    uint32_t has_event_fence;
    int64_t now_ms;
    const rwork_step_snapshot *steps;
    size_t step_count;
    int64_t event_fence;
} rwork_reduce_input;

typedef struct rwork_reduce_output {
    uint32_t next_run_state;
    uint32_t commands_mask;
    int32_t claimed_step_index;
    int32_t undoing_step_index;
    int64_t next_wake_ms;
    uint32_t target_step_next_state;
    int32_t target_step_next_attempt;
    uint32_t next_run_flags;
    uint32_t has_next_wake;
    rwork_step_result *steps;
    size_t step_capacity;
} rwork_reduce_output;

typedef struct rwork_adoption_input {
    uint32_t workflow_installed;
    uint32_t exact_matches_target;
    uint32_t exact_matches_pinned;
    uint32_t has_inflight_step;
    uint32_t migration_matches_and_fits;
    uint32_t compatible_matches_and_fits;
    uint32_t reserved;
} rwork_adoption_input;

typedef struct rwork_utf8 {
    const char *data;
    size_t length;
} rwork_utf8;

typedef struct rwork_effect_key_input {
    rwork_utf8 scope_key;
    rwork_utf8 run_id;
    rwork_utf8 step_path;
    rwork_utf8 effect_path_override;
    int64_t effect_epoch;
    uint32_t action;
    uint32_t has_effect_path_override;
} rwork_effect_key_input;

uint32_t rwork_abi_version(void) RWORK_NOEXCEPT;
uint64_t rwork_spec_fingerprint(void) RWORK_NOEXCEPT;

/* Steps and their commands are returned in input order. Initialize output->steps and
 * output->step_capacity with caller-owned storage for at least input->step_count entries.
 * Completion and interruption require the matching live attempt's event_fence. */
rwork_status rwork_reduce(
    const rwork_reduce_input *input,
    rwork_reduce_output *output
) RWORK_NOEXCEPT;

/* Pick the latest completed step with undo enabled, breaking ties by greatest index. */
rwork_status rwork_reverse_undo(
    const rwork_step_snapshot *steps,
    size_t step_count,
    int32_t *out_index
) RWORK_NOEXCEPT;

/* Exponential retry backoff: min(60_000, 1_000 << clamp(attempt - 1, 0, 6)). */
int64_t rwork_backoff_ms(int32_t attempt) RWORK_NOEXCEPT;

/* Plan Adoption resolver: Same | Pinned | Compatible | Migrate | Quarantine. */
rwork_status rwork_resolve_adoption(
    const rwork_adoption_input *input,
    uint32_t *out_adoption
) RWORK_NOEXCEPT;

/* JournalCursor lease expiry check (overflow-safe). */
rwork_status rwork_cursor_phase(
    int64_t seen_at_ms,
    int64_t lease_ms,
    int64_t now_ms,
    uint32_t *out_phase
) RWORK_NOEXCEPT;

/* Each text field is valid UTF-8. An explicit empty override is a valid origin.
 * On success writes 64 lowercase hex digits plus a terminating NUL. */
rwork_status rwork_effect_key(
    const rwork_effect_key_input *input,
    char *out_hex,
    size_t out_cap
) RWORK_NOEXCEPT;

#ifdef __cplusplus
}
#endif

#undef RWORK_NOEXCEPT
#endif
