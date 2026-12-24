#include "reaktor/graph/rgraph.h"

#include <charconv>
#include <cstddef>
#include <cstdint>
#include <fstream>
#include <iostream>
#include <map>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

namespace {

using Words = std::vector<std::string_view>;

struct Fixture {
    std::uint32_t nodes = 0;
    std::uint32_t edges = 0;
    std::vector<std::uint32_t> offsets;
    std::vector<std::uint32_t> providers;
    bool offsets_null = false;
    bool providers_null = false;

    rgraph_topology view() const {
        return {nodes, edges, offsets_null ? nullptr : offsets.data(), providers_null ? nullptr : providers.data()};
    }
};

std::map<std::string, Fixture, std::less<>> fixtures;

Words split(std::string_view line, char separator) {
    Words words;
    while (!line.empty()) {
        const auto end = line.find(separator);
        if (end != 0) words.push_back(line.substr(0, end));
        if (end == std::string_view::npos) break;
        line.remove_prefix(end + 1);
    }
    return words;
}

template <class Number>
Number number(std::string_view text) {
    Number value{};
    std::from_chars(text.data(), text.data() + text.size(), value);
    return value;
}

bool dense(std::string_view text, std::vector<std::uint32_t> &into) {
    if (text == "null") return true;
    if (text != "-") {
        for (const auto value : split(text, ',')) into.push_back(number<std::uint32_t>(value));
    }
    return false;
}

std::string listed(const std::vector<std::uint32_t> &members) {
    if (members.empty()) return "-";
    std::string text;
    for (const auto member : members) text += (text.empty() ? "" : ",") + std::to_string(member);
    return text;
}

std::string flagged(const std::vector<std::uint8_t> &flags) {
    std::vector<std::uint32_t> members;
    for (std::uint32_t member = 0; member < flags.size(); ++member) {
        if (flags[member] != 0) members.push_back(member);
    }
    return listed(members);
}

std::string refusal(rgraph_status status) {
    return status == RGRAPH_INVALID_ARGUMENT ? "invalid" : "status " + std::to_string(status);
}

std::string topology(const Words &words) {
    Fixture fixture;
    fixture.nodes = number<std::uint32_t>(words[2]);
    fixture.edges = number<std::uint32_t>(words[3]);
    fixture.offsets_null = dense(words[4], fixture.offsets);
    fixture.providers_null = dense(words[5], fixture.providers);
    const rgraph_topology view = fixture.view();
    const rgraph_status status = rgraph_topology_check(&view);
    fixtures[std::string(words[1])] = std::move(fixture);
    return status == RGRAPH_OK ? "ok" : refusal(status);
}

std::vector<std::uint8_t> activity(std::string_view text, std::uint32_t nodes) {
    if (text == "all" || text == "none") return std::vector<std::uint8_t>(nodes, text == "all" ? 1 : 0);
    std::vector<std::uint8_t> flags;
    if (text != "-") {
        for (const char flag : text) flags.push_back(static_cast<std::uint8_t>(flag - '0'));
    }
    return flags;
}

std::string topology_query(const Words &words) {
    const Fixture &fixture = fixtures.find(words[1])->second;
    const rgraph_topology view = fixture.view();
    if (words[0] == "teardown") {
        std::vector<std::uint32_t> order(fixture.nodes);
        const rgraph_status status = rgraph_teardown(&view, order.data());
        return status == RGRAPH_OK ? listed(order) : refusal(status);
    }
    std::vector<std::uint8_t> flags(fixture.nodes);
    if (words[0] == "cycles") {
        const rgraph_status status = rgraph_cycles(&view, flags.data());
        return status == RGRAPH_OK ? flagged(flags) : refusal(status);
    }
    const auto active = activity(words[2], fixture.nodes);
    const rgraph_status status = rgraph_relied(&view, active.data(), flags.data());
    return status == RGRAPH_OK ? flagged(flags) : refusal(status);
}

std::vector<rgraph_offer> offers(std::string_view text) {
    std::vector<rgraph_offer> parsed;
    if (text == "-") return parsed;
    for (const auto offer : split(text, ',')) {
        const Words fields = split(offer, ':');
        parsed.push_back({number<std::uint32_t>(fields[0]), number<std::uint32_t>(fields[1]),
                          number<std::int32_t>(fields[2]), number<std::int32_t>(fields[3]),
                          number<std::uint32_t>(fields[4])});
    }
    return parsed;
}

std::string resolve(const Words &words) {
    static const std::map<std::string_view, std::uint32_t> cardinalities{
        {"one", RGRAPH_ONE}, {"optional", RGRAPH_OPTIONAL}, {"many", RGRAPH_MANY}};
    static const char *const verdicts[] = {"chosen", "missing", "empty", "ambiguous"};
    const rgraph_consumer consumer{cardinalities.at(words[1]), number<std::uint32_t>(words[3]),
                                   number<std::uint32_t>(words[4]),
                                   words[2] == "keyed" ? RGRAPH_PASS_KEYED : RGRAPH_PASS_ANY};
    const auto list = offers(words[5]);
    std::vector<std::uint32_t> order(list.size());
    std::uint32_t chosen = 0;
    std::uint32_t verdict = 0;
    const rgraph_status status = rgraph_resolve(&consumer, list.data(), static_cast<std::uint32_t>(list.size()),
                                                order.data(), &chosen, &verdict);
    if (status != RGRAPH_OK) return refusal(status);
    order.resize(chosen);
    return std::string(verdicts[verdict]) + " " + listed(order);
}

std::string answer(const Words &words) {
    if (words[0] == "topology") return topology(words);
    if (words[0] == "resolve") return resolve(words);
    return topology_query(words);
}

int replay(std::istream &input, bool check) {
    std::size_t rows = 0;
    std::size_t mismatches = 0;
    std::string line;
    while (std::getline(input, line)) {
        const std::string_view row(line);
        const auto bar = row.find(" | ");
        const Words words = split(row.substr(0, bar), ' ');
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
