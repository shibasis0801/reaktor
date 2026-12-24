#include "reaktor/core/rcore.h"

#include <charconv>
#include <cstdio>
#include <fstream>
#include <iostream>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

namespace {

using Words = std::vector<std::string_view>;

Words split(std::string_view line) {
    Words words;
    while (!line.empty()) {
        const auto start = line.find_first_not_of(' ');
        if (start == std::string_view::npos) break;
        line.remove_prefix(start);
        const auto end = line.find(' ');
        words.push_back(line.substr(0, end));
        line.remove_prefix(end == std::string_view::npos ? line.size() : end);
    }
    return words;
}

template <class T>
T number(std::string_view text, int base = 10) {
    T value{};
    std::from_chars(text.data(), text.data() + text.size(), value, base);
    return value;
}

template <class Unit>
std::vector<Unit> hex(std::string_view text) {
    std::vector<Unit> units;
    if (text == "-") return units;
    constexpr std::size_t kDigits = sizeof(Unit) * 2;
    for (std::size_t at = 0; at + kDigits <= text.size(); at += kDigits) {
        units.push_back(number<Unit>(text.substr(at, kDigits), 16));
    }
    return units;
}

std::string uuid(const rcore_uuid &id) {
    char text[37];
    std::snprintf(text, sizeof text, "%08llx-%04llx-%04llx-%04llx-%012llx",
                  static_cast<unsigned long long>(id.most >> 32U),
                  static_cast<unsigned long long>((id.most >> 16U) & 0xffffU),
                  static_cast<unsigned long long>(id.most & 0xffffU),
                  static_cast<unsigned long long>(id.least >> 48U),
                  static_cast<unsigned long long>(id.least & 0xffffffffffffULL));
    return text;
}

rcore_uuid parseUuid(std::string_view text) {
    std::string digits;
    for (const char c : text) {
        if (c != '-') digits.push_back(c);
    }
    return {number<uint64_t>(std::string_view(digits).substr(0, 16), 16),
            number<uint64_t>(std::string_view(digits).substr(16, 16), 16)};
}

std::string verdict(rcore_status status, const std::string &answer) {
    if (status == RCORE_OK) return answer;
    return status == RCORE_REJECTED ? "rejected" : "invalid";
}

std::string idAnswer(rcore_status status, const rcore_uuid &id) { return verdict(status, status ? "" : uuid(id)); }

rcore_clock_reading reading(std::string_view wall, std::string_view counter) {
    return {number<int64_t>(wall), number<uint32_t>(counter), 0};
}

std::string clockAnswer(rcore_status status, const rcore_clock_reading &next) {
    return verdict(status, std::to_string(next.wall_millis) + " " + std::to_string(next.counter));
}

std::string truths(const Words &w) {
    uint32_t out = 0;
    if (w[0] == "rank") return verdict(rcore_truth_rank(number<uint32_t>(w[1]), &out), std::to_string(out));
    if (w[0] == "join") {
        return verdict(rcore_truth_join(number<uint32_t>(w[1]), number<uint32_t>(w[2]), &out), std::to_string(out));
    }
    std::vector<uint32_t> classes;
    if (w[1] != "-") {
        for (std::string_view rest = w[1]; !rest.empty();) {
            const auto comma = rest.find(',');
            classes.push_back(number<uint32_t>(rest.substr(0, comma)));
            rest.remove_prefix(comma == std::string_view::npos ? rest.size() : comma + 1);
        }
    }
    return verdict(rcore_truth_join_all(classes.data(), classes.size(), &out), std::to_string(out));
}

std::string ids(const Words &w) {
    rcore_uuid id{};
    if (w[0] == "child") {
        const rcore_uuid parent = parseUuid(w[1]);
        const auto name = hex<uint16_t>(w[2]);
        return idAnswer(rcore_stable_child_id(&parent, name.data(), name.size(), &id), id);
    }
    if (w[0] == "uuid8" || w[0] == "node8") {
        const auto first = hex<uint8_t>(w[1]);
        const auto second = hex<uint8_t>(w[2]);
        const auto *a = reinterpret_cast<const char *>(first.data());
        const auto *b = reinterpret_cast<const char *>(second.data());
        const auto status = w[0] == "uuid8" ? rcore_stable_uuid_utf8(a, first.size(), b, second.size(), &id)
                                            : rcore_stable_node_id_utf8(a, first.size(), b, second.size(), &id);
        return idAnswer(status, id);
    }
    const auto first = hex<uint16_t>(w[1]);
    const auto second = hex<uint16_t>(w[2]);
    const auto status = w[0] == "uuid" ? rcore_stable_uuid(first.data(), first.size(), second.data(), second.size(), &id)
                                       : rcore_stable_node_id(first.data(), first.size(), second.data(), second.size(), &id);
    return idAnswer(status, id);
}

std::string clocks(const Words &w) {
    rcore_clock_reading next{};
    if (w[0] == "next") {
        const auto last = reading(w[1], w[2]);
        return clockAnswer(rcore_clock_monotonic_next(&last, number<int64_t>(w[3]), &next), next);
    }
    const auto local = reading(w[1], w[2]);
    const auto remote = reading(w[3], w[4]);
    if (w[0] == "compare") {
        int32_t order = 0;
        return verdict(rcore_clock_compare(&local, &remote, &order), std::to_string(order));
    }
    return clockAnswer(rcore_clock_observe(&local, &remote, number<int64_t>(w[5]), number<int64_t>(w[6]), &next), next);
}

std::string answer(const Words &w) {
    if (w[0] == "rank" || w[0] == "join" || w[0] == "weakest") return truths(w);
    if (w[0] == "next" || w[0] == "observe" || w[0] == "compare") return clocks(w);
    return ids(w);
}

int replay(std::istream &input, bool check) {
    std::size_t rows = 0;
    std::size_t mismatches = 0;
    std::string line;
    while (std::getline(input, line)) {
        const std::string_view row(line);
        const auto bar = row.find(" | ");
        const Words words = split(row.substr(0, bar));
        if (words.empty() || words[0].front() == '#') continue;
        const std::string given = answer(words);
        if (!check) {
            std::cout << given << '\n';
            continue;
        }
        ++rows;
        if (bar == std::string_view::npos || row.substr(bar + 3) != given) {
            ++mismatches;
            std::cerr << row << " answered " << given << '\n';
        }
    }
    if (check) std::cout << rows - mismatches << '/' << rows << " vectors agree\n";
    return mismatches == 0 && (!check || rows > 0) ? 0 : 1;
}

}  // namespace

int main(int argc, char **argv) {
    if (argc == 3 && std::string_view(argv[1]) == "--check") {
        std::ifstream vectors(argv[2]);
        return vectors ? replay(vectors, true) : 2;
    }
    return replay(std::cin, false);
}
