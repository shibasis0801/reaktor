#include "reaktor/auth/rauth.h"

#include <array>
#include <cstring>
#include <iostream>
#include <sstream>
#include <string>
#include <vector>

namespace {

std::vector<std::string> split_tabs(const std::string &line) {
    std::vector<std::string> parts;
    size_t start = 0;
    while (true) {
        const size_t pos = line.find('\t', start);
        if (pos == std::string::npos) {
            parts.push_back(line.substr(start));
            break;
        }
        parts.push_back(line.substr(start, pos - start));
        start = pos + 1;
    }
    return parts;
}

std::vector<std::string> split_csv(const std::string &text) {
    std::vector<std::string> out;
    if (text.empty()) return out;
    size_t start = 0;
    while (true) {
        const size_t pos = text.find(',', start);
        if (pos == std::string::npos) {
            out.push_back(text.substr(start));
            break;
        }
        out.push_back(text.substr(start, pos - start));
        start = pos + 1;
    }
    return out;
}

const char *opt_cstr(const std::string &s) { return s == "-" ? nullptr : s.c_str(); }

std::string policy_digest(const std::string &hex) {
    std::vector<uint8_t> data;
    for (size_t i = 0; i < hex.size(); i += 2) {
        data.push_back(static_cast<uint8_t>(std::stoul(hex.substr(i, 2), nullptr, 16)));
    }
    std::array<uint8_t, RAUTH_SHA256_BYTES> digest{};
    if (rauth_policy_digest(data.data(), data.size(), digest.data()) != RAUTH_OK) return "ERR";
    std::string result;
    constexpr char digits[] = "0123456789abcdef";
    for (const auto byte : digest) {
        result.push_back(digits[byte >> 4]);
        result.push_back(digits[byte & 0xf]);
    }
    return result;
}

std::string handle_line(const std::string &line) {
    const auto parts = split_tabs(line);
    if (parts.empty()) return "";
    const auto &cmd = parts[0];
    if (cmd == "digest" && parts.size() == 2) return policy_digest(parts[1]);

    if (cmd == "cap_cov" && parts.size() == 3) {
        uint32_t covered = 0;
        rauth_capability_covers(parts[1].c_str(), parts[2].c_str(), &covered);
        return std::to_string(covered);
    }
    if (cmd == "cap_meet" && parts.size() == 3) {
        char buf[512];
        size_t len = 0;
        uint32_t has = 0;
        const auto st = rauth_capability_meet(parts[1].c_str(), parts[2].c_str(), buf, sizeof(buf), &len, &has);
        if (st != RAUTH_OK || has == 0) return "NONE";
        return std::string(buf, len);
    }
    if (cmd == "ceil_cov" && parts.size() == 3) {
        const auto vec = split_csv(parts[1]);
        std::vector<const char *> ptrs;
        for (const auto &s : vec) ptrs.push_back(s.c_str());
        uint32_t covered = 0;
        rauth_ceiling_covers(ptrs.empty() ? nullptr : ptrs.data(), ptrs.size(), parts[2].c_str(), &covered);
        return std::to_string(covered);
    }
    if (cmd == "ceil_narrow" && parts.size() == 3) {
        const auto lv = split_csv(parts[1]);
        const auto rv = split_csv(parts[2]);
        std::vector<const char *> lp, rp;
        for (const auto &s : lv) lp.push_back(s.c_str());
        for (const auto &s : rv) rp.push_back(s.c_str());
        char buf[2048];
        size_t len = 0;
        const auto status = rauth_ceiling_narrow(
            lp.empty() ? nullptr : lp.data(), lp.size(),
            rp.empty() ? nullptr : rp.data(), rp.size(),
            buf, sizeof(buf), &len
        );
        if (status != RAUTH_OK) return "ERR";
        std::string res;
        size_t cursor = 0;
        while (cursor < len) {
            const auto *terminator = static_cast<const char *>(std::memchr(buf + cursor, '\0', len - cursor));
            if (terminator == nullptr) return "ERR";
            const auto end = static_cast<size_t>(terminator - buf);
            if (cursor != 0) res.push_back(',');
            res.append(buf + cursor, end - cursor);
            cursor = end + 1;
        }
        return res.empty() ? "EMPTY" : res;
    }
    if (cmd == "res" && parts.size() == 11) {
        rauth_resource_ref bound{opt_cstr(parts[1]), opt_cstr(parts[2]), opt_cstr(parts[3]), opt_cstr(parts[4]), nullptr};
        const bool has_bound = parts[1] != "-";
        const auto caps = split_csv(parts[5] == "-" ? "" : parts[5]);
        std::vector<const char *> cap_ptrs;
        for (const auto &s : caps) cap_ptrs.push_back(s.c_str());
        rauth_resource_ref req{opt_cstr(parts[8]), opt_cstr(parts[9]), opt_cstr(parts[6]), opt_cstr(parts[10]), nullptr};
        uint32_t matched = 0;
        rauth_resource_matches(
            has_bound ? &bound : nullptr, has_bound ? 1 : 0,
            cap_ptrs.empty() ? nullptr : cap_ptrs.data(), cap_ptrs.size(),
            opt_cstr(parts[6]), opt_cstr(parts[7]), nullptr,
            &req, &matched
        );
        return std::to_string(matched);
    }
    if (cmd == "deleg" && parts.size() == 11) {
        rauth_delegation_check req{
            static_cast<uint32_t>(std::stoul(parts[1])),
            static_cast<uint32_t>(std::stoul(parts[2])),
            static_cast<uint32_t>(std::stoul(parts[3])),
            static_cast<uint32_t>(std::stoul(parts[4])),
            static_cast<uint32_t>(std::stoul(parts[5])),
            static_cast<int32_t>(std::stoi(parts[6])),
            static_cast<uint32_t>(std::stoul(parts[7])),
            std::stoll(parts[8]),
            std::stoll(parts[9]),
            std::stoll(parts[10])
        };
        rauth_delegation_result res{};
        rauth_check_delegation(&req, &res);
        return std::to_string(res.allowed) + ":" + std::to_string(res.deny_reason) + ":" +
               std::to_string(res.next_depth) + ":" + std::to_string(res.effective_exp_ms);
    }
    if (cmd == "fga" && parts.size() == 7) {
        // Pre-structured graph test cases (0=direct/computed, 1=cycle, 2=exclusion, 3=depth)
        const uint32_t graph_id = static_cast<uint32_t>(std::stoul(parts[1]));
        const uint32_t target = static_cast<uint32_t>(std::stoul(parts[2]));
        const uint32_t rel = static_cast<uint32_t>(std::stoul(parts[3]));
        const uint32_t subj = static_cast<uint32_t>(std::stoul(parts[4]));
        const uint32_t stype = static_cast<uint32_t>(std::stoul(parts[5]));
        const int32_t max_d = static_cast<int32_t>(std::stoi(parts[6]));
        const rauth_fga_rule rules[] = {
            {1, RAUTH_FGA_REWRITE_DIRECT, 0, 0},
            {2, RAUTH_FGA_REWRITE_COMPUTED, 1, 0},
            {3, RAUTH_FGA_REWRITE_COMPUTED, 4, 0},
            {4, RAUTH_FGA_REWRITE_COMPUTED, 3, 0},
            {5, RAUTH_FGA_REWRITE_EXCLUSION, 2, 6},
            {6, RAUTH_FGA_REWRITE_DIRECT, 0, 0},
            {7, RAUTH_FGA_REWRITE_FROM, 8, 2},
            {8, RAUTH_FGA_REWRITE_DIRECT, 0, 0},
            {9, RAUTH_FGA_REWRITE_UNION, 3, 2},
            {10, RAUTH_FGA_REWRITE_INTERSECTION, 2, 6},
            {11, RAUTH_FGA_REWRITE_EXCLUSION, 2, 3},
            {12, RAUTH_FGA_REWRITE_INTERSECTION, 2, 13},
            {13, RAUTH_FGA_REWRITE_COMPUTED, 14, 0},
            {14, RAUTH_FGA_REWRITE_COMPUTED, 2, 0},
        };
        std::vector<rauth_fga_tuple> tuples;
        if (graph_id == 0) {
            tuples = {
                {100, 1, RAUTH_FGA_SUBJECT_OBJECT, 42, 1, 0},
                {100, 6, RAUTH_FGA_SUBJECT_OBJECT, 99, 1, 0},
                {100, 1, RAUTH_FGA_SUBJECT_OBJECT, 99, 1, 0},
                {200, 8, RAUTH_FGA_SUBJECT_OBJECT, 100, 2, 0},
                {300, 1, RAUTH_FGA_SUBJECT_WILDCARD, 0, 7, 0}
            };
        } else {
            tuples = {
                {100, 1, RAUTH_FGA_SUBJECT_USERSET, 200, 0, 1},
                {200, 1, RAUTH_FGA_SUBJECT_USERSET, 100, 0, 1}
            };
        }
        uint32_t verdict = 0;
        rauth_fga_check(rules, std::size(rules), tuples.data(), tuples.size(), target, rel, subj, stype, max_d, &verdict);
        return std::to_string(verdict);
    }
    return "ERR";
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
