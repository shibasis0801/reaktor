#include "reaktor/work/rwork.h"

#include <array>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

using Fields = std::vector<std::string>;

Fields split(const std::string &text, char separator) {
    Fields result;
    size_t from = 0;
    for (;;) {
        const auto end = text.find(separator, from);
        result.push_back(text.substr(from, end == std::string::npos ? end : end - from));
        if (end == std::string::npos) return result;
        from = end + 1;
    }
}

void check(rwork_status status) {
    if (status != RWORK_OK) throw std::runtime_error("Unexpected Work status " + std::to_string(status));
}

uint32_t u32(const std::string &field) {
    return static_cast<uint32_t>(std::stoul(field));
}

int64_t optional_time(const std::string &field, uint32_t bit, uint32_t &times) {
    if (field == "-") return 0;
    times |= bit;
    return std::stoll(field);
}

std::vector<rwork_step_snapshot> parse_steps(const std::string &text) {
    std::vector<rwork_step_snapshot> steps;
    if (text == "-") return steps;
    for (const auto &item : split(text, ';')) {
        const auto fields = split(item, ',');
        uint32_t times = 0;
        const auto lease = optional_time(fields[5], RWORK_TIME_LEASE, times);
        const auto due = optional_time(fields[6], RWORK_TIME_DUE, times);
        const auto ended = optional_time(fields[7], RWORK_TIME_ENDED, times);
        steps.push_back({
            u32(fields[0]), std::stoi(fields[1]), std::stoi(fields[2]), u32(fields[3]), std::stoll(fields[4]),
            lease, due, ended, std::stoll(fields[8]), times, 0,
        });
    }
    return steps;
}

std::string time(int64_t value, bool present) {
    return present ? std::to_string(value) : "-";
}

std::string step_text(const rwork_step_result &result) {
    const auto &step = result.next;
    return std::to_string(step.state) + "," + std::to_string(step.attempt) + "," +
           std::to_string(step.undo_attempt) + "," + std::to_string(step.flags) + "," + std::to_string(step.fence) +
           "," + time(step.lease_until_ms, step.times_present & RWORK_TIME_LEASE) +
           "," + time(step.due_at_ms, step.times_present & RWORK_TIME_DUE) +
           "," + time(step.ended_at_ms, step.times_present & RWORK_TIME_ENDED) +
           "," + std::to_string(step.lease_duration_ms) + "," + std::to_string(result.commands_mask);
}

std::string output_text(const rwork_reduce_output &out, const std::vector<rwork_step_result> &steps) {
    std::string line = std::to_string(out.next_run_state) + ":" + std::to_string(out.commands_mask) + ":" +
        std::to_string(out.claimed_step_index) + ":" + std::to_string(out.undoing_step_index) + ":" +
        time(out.next_wake_ms, out.has_next_wake) + ":" + std::to_string(out.target_step_next_state) + ":" +
        std::to_string(out.target_step_next_attempt) + ":" + std::to_string(out.next_run_flags) + "|";
    for (const auto &result : steps) {
        if (line.back() != '|') line.push_back(';');
        line.append(step_text(result));
    }
    return line;
}

std::string reduce(const Fields &p) {
    const auto steps = parse_steps(p[8]);
    uint32_t has_fence = 0;
    const auto fence = optional_time(p[7], 1, has_fence);
    const rwork_reduce_input input{
        u32(p[1]), u32(p[2]), std::stoi(p[3]), u32(p[4]), std::stoi(p[5]), has_fence,
        std::stoll(p[6]), steps.data(), steps.size(), fence
    };
    std::vector<rwork_step_result> next(steps.size());
    rwork_reduce_output output{};
    output.steps = next.data();
    output.step_capacity = next.size();
    check(rwork_reduce(&input, &output));
    return output_text(output, next);
}

std::string from_hex(const std::string &hex) {
    if (hex.size() % 2 != 0) throw std::runtime_error("Invalid Work parity text");
    std::string result;
    result.reserve(hex.size() / 2);
    for (size_t i = 0; i < hex.size(); i += 2) {
        result.push_back(static_cast<char>(std::stoul(hex.substr(i, 2), nullptr, 16)));
    }
    return result;
}

std::string key(const Fields &p) {
    const auto scope = from_hex(p[1]);
    const auto run = from_hex(p[2]);
    const auto path = from_hex(p[3]);
    const auto origin = p[4] == "-" ? "" : from_hex(p[4]);
    const rwork_effect_key_input input{
        {scope.data(), scope.size()}, {run.data(), run.size()}, {path.data(), path.size()},
        {origin.data(), origin.size()}, std::stoll(p[5]), u32(p[6]), p[4] == "-" ? 0u : 1u
    };
    std::array<char, 65> out{};
    check(rwork_effect_key(&input, out.data(), out.size()));
    return out.data();
}

std::string handle(const std::string &line) {
    const auto p = split(line, '\t');
    const auto &cmd = p.at(0);
    if (cmd == "backoff" && p.size() == 2) return std::to_string(rwork_backoff_ms(std::stoi(p[1])));
    if (cmd == "ekey" && p.size() == 7) return key(p);
    if (cmd == "reduce" && p.size() == 9) return reduce(p);
    if (cmd == "undo" && p.size() == 2) {
        const auto steps = parse_steps(p[1]);
        int32_t index = -1;
        check(rwork_reverse_undo(steps.data(), steps.size(), &index));
        return std::to_string(index);
    }
    uint32_t out = 0;
    if (cmd == "cursor" && p.size() == 4) {
        check(rwork_cursor_phase(std::stoll(p[1]), std::stoll(p[2]), std::stoll(p[3]), &out));
    } else if (cmd == "adopt" && p.size() == 7) {
        const rwork_adoption_input input{u32(p[1]), u32(p[2]), u32(p[3]), u32(p[4]), u32(p[5]), u32(p[6]), 0};
        check(rwork_resolve_adoption(&input, &out));
    } else {
        throw std::runtime_error("Invalid Work parity vector");
    }
    return std::to_string(out);
}

} // namespace

int main() {
    std::string line;
    while (std::getline(std::cin, line)) {
        if (!line.empty()) std::cout << handle(line) << '\n';
    }
}
