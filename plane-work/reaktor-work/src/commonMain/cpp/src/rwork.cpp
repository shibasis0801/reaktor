#include "reaktor/work/rwork.h"

#include <algorithm>
#include <limits>
#include <span>
#include <vector>

namespace reaktor::work {
namespace {

constexpr auto max_time = std::numeric_limits<int64_t>::max();

bool finished(uint32_t state) {
    return state == RWORK_RUN_SUCCEEDED || state == RWORK_RUN_FAILED || state == RWORK_RUN_CANCELLED;
}

bool settled(uint32_t state) {
    return state != RWORK_STEP_PENDING && state != RWORK_STEP_RUNNING &&
           state != RWORK_STEP_WAITING && state != RWORK_STEP_UNKNOWN;
}

bool active(uint32_t state) {
    return state == RWORK_STEP_RUNNING || state == RWORK_STEP_UNDOING;
}

bool unhandled_failure(const rwork_step_snapshot &step) {
    return (step.state == RWORK_STEP_FAILED || step.state == RWORK_STEP_TIMED_OUT) &&
           !(step.flags & RWORK_STEP_FLAG_HANDLED);
}

bool present(const rwork_step_snapshot &step, uint32_t time) {
    return (step.times_present & time) != 0u;
}

bool valid_step(const rwork_step_snapshot &step) {
    constexpr auto times = RWORK_TIME_LEASE | RWORK_TIME_DUE | RWORK_TIME_ENDED;
    return step.state <= RWORK_STEP_UNDONE && step.attempt >= 0 && step.undo_attempt >= 0 &&
           step.lease_duration_ms > 0 && !(step.times_present & ~times);
}

struct UndoChoice {
    int32_t index = -1;
    int64_t ended_at = 0;

    void consider(const rwork_step_snapshot &step, int32_t candidate) {
        if (step.state != RWORK_STEP_SUCCEEDED || !(step.flags & RWORK_STEP_FLAG_HAS_UNDO)) return;
        const auto ended = present(step, RWORK_TIME_ENDED) ? step.ended_at_ms : 0;
        if (index < 0 || ended >= ended_at) {
            index = candidate;
            ended_at = ended;
        }
    }
};

class WorkflowReduction {
public:
    WorkflowReduction(const rwork_reduce_input &input, const rwork_reduce_output &buffers) : input_(input) {
        result_.next_run_flags = input.flags;
        result_.claimed_step_index = -1;
        result_.undoing_step_index = -1;
        result_.steps = buffers.steps;
        result_.step_capacity = buffers.step_capacity;
        steps_.reserve(input.step_count);
        for (const auto &step : std::span{input.steps, input.step_count}) steps_.push_back({step, 0u, 0u});
    }

    rwork_reduce_output run() {
        result_.next_run_state = input_.run_state;
        if (input_.run_state == RWORK_RUN_QUARANTINED) {
            result_.commands_mask = RWORK_CMD_QUARANTINE_RUN;
        } else if (!finished(input_.run_state)) {
            result_.next_run_state = advance();
        }
        if (finished(result_.next_run_state)) notify_parent();
        summarize();
        if (!steps_.empty()) std::ranges::copy(steps_, result_.steps);
        return result_;
    }

private:
    const rwork_reduce_input &input_;
    rwork_reduce_output result_{};
    std::vector<rwork_step_result> steps_;

    uint32_t advance() {
        expire_leases();
        apply_event();
        if (must_compensate()) return compensate();
        expire_waits();
        return must_compensate() ? compensate() : forward();
    }

    bool flag(uint32_t bit) const {
        return (result_.next_run_flags & bit) != 0;
    }

    bool must_compensate() const {
        return flag(RWORK_RUN_FLAG_CANCEL_REQUESTED | RWORK_RUN_FLAG_COMPENSATING) ||
            input_.run_state == RWORK_RUN_COMPENSATING ||
            std::ranges::any_of(steps_, unhandled_failure, &rwork_step_result::next);
    }

    bool has_step(int32_t index) const {
        return index >= 0 && static_cast<size_t>(index) < steps_.size();
    }

    void summarize() {
        const auto claimed = result_.claimed_step_index;
        const auto undoing = result_.undoing_step_index;
        const auto event = input_.event_step_index;
        const auto index = has_step(event) ? event : (claimed >= 0 ? claimed : undoing);
        result_.target_step_next_state = RWORK_STEP_PENDING;
        if (!has_step(index)) return;
        const auto &step = steps_[static_cast<size_t>(index)].next;
        const bool undo_event = input_.event_kind == RWORK_EVENT_UNDO_SUCCEEDED ||
                                input_.event_kind == RWORK_EVENT_UNDO_INTERRUPTED;
        result_.target_step_next_state = step.state;
        result_.target_step_next_attempt = index == undoing || (undo_event && index == event)
            ? step.undo_attempt : step.attempt;
    }

    void wake_at(int64_t at) {
        if (!result_.has_next_wake || at < result_.next_wake_ms) result_.next_wake_ms = at;
        result_.has_next_wake = 1;
        result_.commands_mask |= RWORK_CMD_SCHEDULE_WAKE;
    }

    void notify_parent() {
        if (!flag(RWORK_RUN_FLAG_HAS_PARENT)) return;
        if (finished(input_.run_state) && input_.event_kind == RWORK_EVENT_PARENT_NOTIFIED) {
            result_.next_run_flags |= RWORK_RUN_FLAG_PARENT_NOTIFIED;
        }
        if (!flag(RWORK_RUN_FLAG_PARENT_NOTIFIED)) {
            result_.commands_mask |= RWORK_CMD_NOTIFY_PARENT;
            wake_at(input_.now_ms);
        }
    }

    int64_t deadline(int64_t delay) const {
        return input_.now_ms > max_time - delay ? max_time : input_.now_ms + delay;
    }

    bool exhausted(int64_t fence, int32_t attempt) const {
        return input_.now_ms == max_time || fence == max_time || attempt == std::numeric_limits<int32_t>::max();
    }

    void finish(rwork_step_snapshot &step, uint32_t state) const {
        step.state = state;
        step.flags &= ~RWORK_STEP_FLAG_RECONCILE;
        step.times_present = RWORK_TIME_ENDED;
        step.ended_at_ms = input_.now_ms;
    }

    void expire_leases() {
        for (auto &result : steps_) {
            auto &step = result.next;
            if (!present(step, RWORK_TIME_LEASE) || step.lease_until_ms > input_.now_ms) continue;
            if (step.state == RWORK_STEP_RUNNING) interrupt_forward(step);
            if (step.state == RWORK_STEP_UNDOING) interrupt_undo(step);
        }
    }

    void expire_waits() {
        for (auto &result : steps_) {
            auto &step = result.next;
            if (step.state == RWORK_STEP_WAITING && present(step, RWORK_TIME_DUE) && step.due_at_ms <= input_.now_ms) {
                finish(step, RWORK_STEP_TIMED_OUT);
            }
        }
    }

    void apply_event() {
        const auto event = input_.event_kind;
        if (event == RWORK_EVENT_CANCEL_REQUESTED) {
            result_.next_run_flags |= RWORK_RUN_FLAG_CANCEL_REQUESTED;
            return;
        }
        const auto index = input_.event_step_index;
        if (!has_step(index)) return;
        auto &step = steps_[static_cast<size_t>(index)].next;
        if (active(step.state)) {
            if (input_.has_event_fence && input_.event_fence == step.fence) apply_attempt_event(step, event);
        } else {
            apply_idle_event(step, event);
        }
    }

    void apply_attempt_event(rwork_step_snapshot &step, uint32_t event) {
        if (step.state == RWORK_STEP_UNDOING) {
            if (event == RWORK_EVENT_UNDO_SUCCEEDED) {
                step.state = RWORK_STEP_UNDONE;
                step.times_present &= ~(RWORK_TIME_LEASE | RWORK_TIME_DUE);
            } else if (event == RWORK_EVENT_UNDO_INTERRUPTED) {
                interrupt_undo(step);
            }
            return;
        }
        switch (event) {
        case RWORK_EVENT_STEP_SUCCEEDED: finish(step, RWORK_STEP_SUCCEEDED); break;
        case RWORK_EVENT_STEP_FAILED: finish(step, RWORK_STEP_FAILED); break;
        case RWORK_EVENT_STEP_SKIPPED: finish(step, RWORK_STEP_SKIPPED); break;
        case RWORK_EVENT_STEP_INTERRUPTED: interrupt_forward(step); break;
        default: break;
        }
    }

    void apply_idle_event(rwork_step_snapshot &step, uint32_t event) {
        if (event == RWORK_EVENT_SIGNAL_DELIVERED &&
            (step.state == RWORK_STEP_WAITING || step.state == RWORK_STEP_PENDING)) {
            finish(step, RWORK_STEP_SUCCEEDED);
        } else if (event == RWORK_EVENT_STEP_SKIPPED && step.state == RWORK_STEP_PENDING && !input_.has_event_fence) {
            finish(step, RWORK_STEP_SKIPPED);
        }
    }

    void retry(rwork_step_snapshot &step, uint32_t state, int32_t attempt) const {
        step.state = state;
        step.due_at_ms = deadline(rwork_backoff_ms(attempt));
        step.times_present |= RWORK_TIME_DUE;
    }

    static void release(rwork_step_snapshot &step) {
        if (step.fence < max_time) ++step.fence;
        step.times_present &= ~RWORK_TIME_LEASE;
    }

    void interrupt_forward(rwork_step_snapshot &step) const {
        release(step);
        const bool retriable = (step.flags & RWORK_STEP_FLAG_RETRIABLE) != 0u;
        if (step.attempt >= RWORK_MAX_ATTEMPTS) {
            if (retriable) finish(step, RWORK_STEP_FAILED);
            else step.state = RWORK_STEP_UNKNOWN;
        } else if (retriable) {
            retry(step, RWORK_STEP_PENDING, step.attempt);
        } else if (step.flags & RWORK_STEP_FLAG_HAS_RECONCILE) {
            step.flags |= RWORK_STEP_FLAG_RECONCILE;
            retry(step, RWORK_STEP_PENDING, step.attempt);
        } else {
            step.state = RWORK_STEP_UNKNOWN;
        }
    }

    void interrupt_undo(rwork_step_snapshot &step) const {
        release(step);
        if (step.undo_attempt >= RWORK_MAX_ATTEMPTS) step.state = RWORK_STEP_UNKNOWN;
        else retry(step, RWORK_STEP_SUCCEEDED, step.undo_attempt);
    }

    uint32_t forward() {
        auto capacity = input_.capacity;
        bool deferred = false;
        for (size_t index = 0; index < steps_.size(); ++index) {
            const auto &step = steps_[index].next;
            if (active(step.state) && present(step, RWORK_TIME_LEASE)) wake_at(step.lease_until_ms);
            if (step.state == RWORK_STEP_WAITING && present(step, RWORK_TIME_DUE)) wake_at(step.due_at_ms);
            if (step.state != RWORK_STEP_PENDING || !(step.flags & RWORK_STEP_FLAG_READY)) continue;
            const auto result = claim(static_cast<int32_t>(index), capacity);
            if (result == Claim::Started) --capacity;
            if (result == Claim::Deferred) deferred = true;
        }
        return forward_state(deferred);
    }

    enum class Claim { None, Started, Deferred };

    Claim claim(int32_t index, int32_t capacity) {
        auto &result = steps_[static_cast<size_t>(index)];
        auto &step = result.next;
        if (present(step, RWORK_TIME_DUE) && step.due_at_ms > input_.now_ms) {
            wake_at(step.due_at_ms);
            return Claim::None;
        }
        if (exhausted(step.fence, step.attempt)) {
            step.state = RWORK_STEP_UNKNOWN;
            step.times_present &= ~RWORK_TIME_DUE;
            return Claim::None;
        }
        if (capacity <= 0) {
            wake_at(input_.now_ms);
            return Claim::Deferred;
        }
        ++step.attempt;
        start(result, RWORK_STEP_RUNNING, RWORK_CMD_CLAIM_STEP);
        if (result_.claimed_step_index < 0) result_.claimed_step_index = index;
        return Claim::Started;
    }

    void start(rwork_step_result &result, uint32_t state, uint32_t command) {
        auto &step = result.next;
        step.state = state;
        ++step.fence;
        step.times_present = (step.times_present | RWORK_TIME_LEASE) & ~RWORK_TIME_DUE;
        step.lease_until_ms = deadline(step.lease_duration_ms);
        result.commands_mask |= command;
        result_.commands_mask |= command;
        wake_at(step.lease_until_ms);
    }

    bool has_state(uint32_t state) const {
        return std::ranges::any_of(steps_, [state](const auto &result) { return result.next.state == state; });
    }

    uint32_t forward_state(bool deferred) const {
        const auto state = [](const auto &item) { return item.next.state; };
        if (std::ranges::all_of(steps_, settled, state)) {
            const auto output = std::ranges::find_if(steps_, [](const auto &item) {
                return item.next.flags & RWORK_STEP_FLAG_IS_OUTPUT;
            });
            return output == steps_.end() || state(*output) == RWORK_STEP_SUCCEEDED
                ? RWORK_RUN_SUCCEEDED : RWORK_RUN_FAILED;
        }
        if (deferred || has_state(RWORK_STEP_RUNNING)) return RWORK_RUN_RUNNING;
        return has_state(RWORK_STEP_UNKNOWN) ? RWORK_RUN_BLOCKED : RWORK_RUN_WAITING;
    }

    uint32_t compensate() {
        result_.next_run_flags |= RWORK_RUN_FLAG_COMPENSATING;
        cancel_idle();
        if (has_state(RWORK_STEP_RUNNING) || has_state(RWORK_STEP_UNDOING)) return RWORK_RUN_COMPENSATING;
        const auto unknown_undo = [](const auto &step) { return step.state == RWORK_STEP_UNKNOWN && step.undo_attempt > 0; };
        if (std::ranges::any_of(steps_, unknown_undo, &rwork_step_result::next)) return RWORK_RUN_BLOCKED;
        UndoChoice choice;
        for (size_t i = 0; i < steps_.size(); ++i) choice.consider(steps_[i].next, static_cast<int32_t>(i));
        if (choice.index < 0) return flag(RWORK_RUN_FLAG_CANCEL_REQUESTED) ? RWORK_RUN_CANCELLED : RWORK_RUN_FAILED;
        return schedule_undo(choice.index);
    }

    void cancel_idle() {
        for (auto &result : steps_) {
            auto &step = result.next;
            if (step.state == RWORK_STEP_PENDING || step.state == RWORK_STEP_WAITING) finish(step, RWORK_STEP_CANCELLED);
            if (active(step.state) && present(step, RWORK_TIME_LEASE)) wake_at(step.lease_until_ms);
        }
    }

    uint32_t schedule_undo(int32_t index) {
        auto &result = steps_[static_cast<size_t>(index)];
        auto &step = result.next;
        if (present(step, RWORK_TIME_DUE) && step.due_at_ms > input_.now_ms) {
            wake_at(step.due_at_ms);
        } else if (exhausted(step.fence, step.undo_attempt)) {
            return RWORK_RUN_BLOCKED;
        } else if (input_.capacity <= 0) {
            wake_at(input_.now_ms);
        } else {
            ++step.undo_attempt;
            start(result, RWORK_STEP_UNDOING, RWORK_CMD_START_UNDO);
            result_.undoing_step_index = index;
        }
        return RWORK_RUN_COMPENSATING;
    }
};

uint32_t adoption(const rwork_adoption_input &input) {
    if (!input.workflow_installed) return RWORK_ADOPT_QUARANTINE;
    if (input.exact_matches_target) return RWORK_ADOPT_SAME;
    if (input.exact_matches_pinned) return RWORK_ADOPT_PINNED;
    if (input.has_inflight_step) return RWORK_ADOPT_QUARANTINE;
    if (input.migration_matches_and_fits) return RWORK_ADOPT_MIGRATE;
    if (input.compatible_matches_and_fits) return RWORK_ADOPT_COMPATIBLE;
    return RWORK_ADOPT_QUARANTINE;
}

} // namespace
} // namespace reaktor::work

using namespace reaktor::work;

extern "C" {

uint32_t rwork_abi_version(void) noexcept { return RWORK_ABI_VERSION; }

uint64_t rwork_spec_fingerprint(void) noexcept { return RWORK_SPEC_FINGERPRINT; }

int64_t rwork_backoff_ms(int32_t attempt) noexcept {
    const auto shift = std::clamp(attempt, 1, 7) - 1;
    return std::min(int64_t{1000} << shift, int64_t{60000});
}

rwork_status rwork_reduce(const rwork_reduce_input *input, rwork_reduce_output *output) noexcept try {
    if (!input || !output || input->run_state > RWORK_RUN_QUARANTINED ||
        input->event_kind > RWORK_EVENT_PARENT_NOTIFIED || input->step_count > INT32_MAX) {
        return RWORK_ERR_INVALID_ARGUMENT;
    }
    if (output->step_capacity < input->step_count) return RWORK_ERR_BUFFER_TOO_SMALL;
    if (input->step_count != 0 && (!input->steps || !output->steps)) return RWORK_ERR_INVALID_ARGUMENT;
    if (!std::ranges::all_of(std::span{input->steps, input->step_count}, valid_step)) {
        return RWORK_ERR_INVALID_ARGUMENT;
    }
    *output = WorkflowReduction(*input, *output).run();
    return RWORK_OK;
} catch (...) {
    return RWORK_ERR_INTERNAL;
}

rwork_status rwork_reverse_undo(const rwork_step_snapshot *steps, size_t step_count, int32_t *out_index) noexcept {
    if ((!steps && step_count != 0) || !out_index || step_count > INT32_MAX) return RWORK_ERR_INVALID_ARGUMENT;
    UndoChoice result;
    for (size_t i = 0; i < step_count; ++i) {
        if (!valid_step(steps[i])) return RWORK_ERR_INVALID_ARGUMENT;
        result.consider(steps[i], static_cast<int32_t>(i));
    }
    *out_index = result.index;
    return RWORK_OK;
}

rwork_status rwork_resolve_adoption(const rwork_adoption_input *input, uint32_t *out_adoption) noexcept {
    if (!input || !out_adoption) return RWORK_ERR_INVALID_ARGUMENT;
    *out_adoption = adoption(*input);
    return RWORK_OK;
}

rwork_status rwork_cursor_phase(
    int64_t seen_at_ms,
    int64_t lease_ms,
    int64_t now_ms,
    uint32_t *out_phase
) noexcept {
    if (!out_phase || lease_ms <= 0) return RWORK_ERR_INVALID_ARGUMENT;
    const bool expired = seen_at_ms <= max_time - lease_ms && now_ms >= seen_at_ms + lease_ms;
    *out_phase = expired ? RWORK_CONSUMER_EXPIRED : RWORK_CONSUMER_LEASED;
    return RWORK_OK;
}

} // extern "C"
