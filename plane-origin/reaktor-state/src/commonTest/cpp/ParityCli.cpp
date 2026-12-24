#include "reaktor/state/rstate.h"

#include <charconv>
#include <cstdint>
#include <fstream>
#include <iostream>
#include <map>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

namespace {

using Words = std::vector<std::string_view>;

struct Table {
    rstate_table view{};
    std::vector<std::int32_t> target;
    std::vector<std::uint32_t> choice;
    std::vector<std::uint32_t> reach;
    std::vector<std::uint32_t> finals;
};

std::map<std::string, Table, std::less<>> tables;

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
Number number(std::string_view text, int base = 10) {
    Number value{};
    std::from_chars(text.data(), text.data() + text.size(), value, base);
    return value;
}

std::uint32_t index(std::string_view text) {
    return text == "any" ? RSTATE_ANY : number<std::uint32_t>(text);
}

template <class Word>
const Word *dense(std::string_view text, std::vector<Word> &into) {
    if (text == "null") return nullptr;
    if (text != "-") {
        for (const auto value : split(text, ',')) into.push_back(number<Word>(value));
    }
    return into.data();
}

const std::uint32_t *sparse(std::string_view text, std::uint64_t length, std::vector<std::uint32_t> &into) {
    if (text == "null") return nullptr;
    into.assign(static_cast<std::size_t>(length), 0);
    if (text == "-") return into.data();
    for (const auto entry : split(text, ',')) {
        const auto equals = entry.find('=');
        into[number<std::size_t>(entry.substr(0, equals))] = number<std::uint32_t>(entry.substr(equals + 1), 16);
    }
    return into.data();
}

std::string define(const Words &w) {
    Table &table = tables[std::string(w[1])];
    table.view.states = number<std::uint32_t>(w[2]);
    table.view.moves = number<std::uint32_t>(w[3]);
    const std::uint64_t words = (std::uint64_t{table.view.states} + 31) / 32;
    const std::uint64_t cells = std::uint64_t{table.view.states} * table.view.moves;
    table.view.target = dense(w[4], table.target);
    table.view.choice = sparse(w[5], cells * words, table.choice);
    table.view.reach = sparse(w[6], table.view.states * words, table.reach);
    table.view.finals = sparse(w[7], words, table.finals);
    return rstate_table_check(&table.view) == RSTATE_OK ? "ok" : "invalid";
}

std::string verdict(rstate_status status, const std::string &value) {
    if (status == RSTATE_OK) return value;
    return status == RSTATE_REJECTED ? "rejected" : "invalid";
}

std::string query(const Words &w) {
    const rstate_table *table = &tables.find(w[1])->second.view;
    std::uint32_t answer = 0;
    if (w[0] == "next") {
        std::int32_t cell = 0;
        return verdict(rstate_next(table, index(w[2]), index(w[3]), &cell), std::to_string(cell));
    }
    rstate_status status = RSTATE_INVALID_ARGUMENT;
    if (w[0] == "allows") status = rstate_allows(table, index(w[2]), index(w[3]), index(w[4]), &answer);
    if (w[0] == "reaches") status = rstate_reaches(table, index(w[2]), index(w[3]), &answer);
    if (w[0] == "step") status = rstate_step(table, index(w[2]), index(w[3]), index(w[4]), &answer);
    if (w[0] == "final") status = rstate_is_final(table, index(w[2]), &answer);
    return verdict(status, std::to_string(answer));
}

std::string answer(const Words &w) {
    if (w[0] == "table") return define(w);
    if (w[0] == "inertial") {
        std::uint32_t next = 0;
        return verdict(rstate_inertial_step(index(w[1]), index(w[2]), &next), std::to_string(next));
    }
    return query(w);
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
