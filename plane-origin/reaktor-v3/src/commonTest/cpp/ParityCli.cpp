#include "reaktor/v3/rv3.h"

#include <bit>
#include <iostream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

std::vector<std::string> split_delim(const std::string &text, char delim) {
    std::vector<std::string> out;
    if (text.empty() || text == "-") return out;
    size_t start = 0;
    while (true) {
        const size_t pos = text.find(delim, start);
        if (pos == std::string::npos) {
            out.push_back(text.substr(start));
            break;
        }
        out.push_back(text.substr(start, pos - start));
        start = pos + 1;
    }
    return out;
}

using Fields = std::vector<std::string>;

uint32_t flag(const std::string &value) {
    return static_cast<uint32_t>(std::stoul(value));
}

int64_t parent(const std::string &value) {
    return value == "_" ? RV3_NO_PARENT : std::stoll(value);
}

void check(rv3_status status) {
    if (status != RV3_OK) throw std::runtime_error("Unexpected V3 status " + std::to_string(status));
}

std::string hold(const Fields &parts) {
    uint32_t valid = 0;
    check(rv3_validate_hold(std::stoll(parts[1]), std::stoll(parts[2]), std::stoll(parts[3]), &valid));
    return std::to_string(valid);
}

std::string sweep(const Fields &parts) {
    std::vector<rv3_hold> holds;
    for (const auto &item : split_delim(parts[1], ';')) {
        const auto fields = split_delim(item, ',');
        holds.push_back({std::stoll(fields[0]), std::stoll(fields[1]), std::stoll(fields[2])});
    }
    int64_t peak = 0;
    uint32_t exceeded = 0;
    check(rv3_sweep_peak_load(holds.data(), holds.size(), std::stoll(parts[2]), std::stoll(parts[3]),
                             std::stoll(parts[4]), &peak, &exceeded));
    return std::to_string(exceeded) + ":" + std::to_string(peak);
}

std::string rank(const Fields &parts) {
    std::vector<rv3_attestation_candidate> candidates;
    for (const auto &item : split_delim(parts[1], ';')) {
        const auto f = split_delim(item, ',');
        candidates.push_back({std::stoi(f[0]), flag(f[1]), flag(f[2]), flag(f[3]), flag(f[4]),
                              flag(f[5]), flag(f[6]), std::stoll(f[7])});
    }
    rv3_attestation_rank_result res{};
    check(rv3_attestation_rank(candidates.data(), candidates.size(), flag(parts[2]), flag(parts[3]), &res));
    return std::to_string(res.found) + ":" + std::to_string(res.verdict) + ":" +
           std::to_string(res.effective_independence) + ":" + std::to_string(res.winning_slot);
}

std::string grant(const Fields &p) {
    const rv3_grant_attenuation_req req{
        flag(p[1]), flag(p[2]), flag(p[3]), flag(p[4]), flag(p[5]), flag(p[6]),
        std::stoll(p[7]), std::stoll(p[8]), std::stoll(p[9]), std::stoll(p[10]),
        std::stoll(p[11]), std::stoll(p[12]), std::stoll(p[13])
    };
    rv3_grant_attenuation_res res{};
    check(rv3_grant_attenuate(&req, &res));
    return std::to_string(res.allowed) + ":" + std::to_string(res.reason) + ":" + std::to_string(res.remaining_budget);
}

std::string scope(const Fields &parts) {
    std::vector<rv3_scope_node> nodes;
    for (const auto &item : split_delim(parts[1], ';')) {
        const auto f = split_delim(item, ',');
        nodes.push_back({std::stoi(f[0]), parent(f[1])});
    }
    uint32_t cycle = 0;
    uint32_t within = 0;
    check(rv3_scope_cycle_check(nodes.data(), nodes.size(), &cycle));
    check(rv3_scope_within(nodes.data(), nodes.size(), std::stoi(parts[2]), std::stoi(parts[3]), &within));
    return std::to_string(cycle) + ":" + std::to_string(within);
}

std::string chain(const Fields &parts) {
    std::vector<rv3_grant_link> links;
    for (const auto &item : split_delim(parts[1], ';')) {
        const auto f = split_delim(item, ',');
        links.push_back({std::stoi(f[0]), flag(f[3]), parent(f[1]), std::stoll(f[2])});
    }
    uint32_t live = 0;
    check(rv3_grant_chain_live(links.data(), links.size(), std::stoi(parts[2]), std::stoll(parts[3]), &live));
    return std::to_string(live);
}

std::string admit(const Fields &parts) {
    const rv3_scope_node base_scopes[] = {{0, RV3_NO_PARENT}, {1, 0}};
    const rv3_resource_entry base_res[] = {{10, std::stoll(parts[1])}};
    const rv3_snapshot_hold base_holds[] = {{10, RV3_STATE_ACTIVE, std::stoll(parts[2]), 10, 20}};
    const auto revision = std::bit_cast<uint64_t>(static_cast<int64_t>(std::stoll(parts[7])));
    const auto base = rv3_snapshot_create(base_scopes, 2, base_res, 1, base_holds, 1, revision);
    if (!base) throw std::runtime_error("Could not allocate parity snapshot");
    const rv3_snapshot_hold holds[] = {
        {10, RV3_STATE_ACTIVE, std::stoll(parts[3]), std::stoll(parts[4]), std::stoll(parts[5])}
    };
    const rv3_admit_request req{5, nullptr, 0, nullptr, 0, holds, 1, flag(parts[6])};
    rv3_snapshot_handle next = 0;
    uint32_t clause = 0;
    const auto status = rv3_snapshot_admit(base, &req, &next, &clause);
    const auto next_revision = std::bit_cast<int64_t>(rv3_snapshot_revision(next));
    rv3_snapshot_release(next);
    rv3_snapshot_release(base);
    return std::to_string(status) + ":" + std::to_string(clause) + ":" + std::to_string(next_revision);
}

std::string handle_line(const std::string &line) {
    const auto parts = split_delim(line, '\t');
    const auto &command = parts.at(0);
    if (command == "hold" && parts.size() == 4) return hold(parts);
    if (command == "sweep" && parts.size() == 5) return sweep(parts);
    if (command == "rank" && parts.size() == 4) return rank(parts);
    if (command == "grant" && parts.size() == 14) return grant(parts);
    if (command == "scope" && parts.size() == 4) return scope(parts);
    if (command == "chain" && parts.size() == 4) return chain(parts);
    if (command == "admit" && parts.size() == 8) return admit(parts);
    throw std::runtime_error("Invalid V3 parity vector");
}

}  // namespace

int main() {
    std::string line;
    while (std::getline(std::cin, line)) {
        if (line.empty()) continue;
        std::cout << handle_line(line) << '\n';
    }
    return 0;
}
