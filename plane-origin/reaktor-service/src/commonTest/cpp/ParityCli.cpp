#include "reaktor/service/rservice.h"

#include <charconv>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <fstream>
#include <iostream>
#include <map>
#include <string>
#include <string_view>
#include <vector>

namespace {

using Words = std::vector<std::string_view>;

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

std::uint32_t number(std::string_view text) {
    std::uint32_t value = 0;
    std::from_chars(text.data(), text.data() + text.size(), value);
    return value;
}

std::uint32_t code(const std::map<std::string_view, std::uint32_t> &names, std::string_view name) {
    return names.at(name);
}

std::vector<std::uint8_t> bytes(std::string_view hex) {
    std::vector<std::uint8_t> decoded;
    if (hex == "-") return decoded;
    for (std::size_t at = 0; at + 1 < hex.size(); at += 2) {
        std::uint8_t byte = 0;
        std::from_chars(hex.data() + at, hex.data() + at + 2, byte, 16);
        decoded.push_back(byte);
    }
    return decoded;
}

std::string op_id(const Words &words) {
    const auto text = bytes(words[1]);
    std::uint32_t id = 0;
    if (rservice_op_id(text.data(), static_cast<std::uint32_t>(text.size()), &id) != RSERVICE_OK) return "invalid";
    char spelled[9];
    std::snprintf(spelled, sizeof spelled, "%08x", id);
    return spelled;
}

std::string classify(const Words &words) {
    static const char *const outcomes[] = {"success", "rejection", "failure", "unknown"};
    std::uint32_t outcome = 0;
    if (rservice_classify(number(words[1]), &outcome) != RSERVICE_OK) return "invalid";
    return outcomes[outcome];
}

std::string retry(const Words &words) {
    static const std::map<std::string_view, std::uint32_t> kinds{
        {"Rejected", RSERVICE_KIND_REJECTED},
        {"Unavailable", RSERVICE_KIND_UNAVAILABLE},
        {"OutcomeUnknown", RSERVICE_KIND_OUTCOME_UNKNOWN},
        {"ContractDrift", RSERVICE_KIND_CONTRACT_DRIFT}};
    std::uint32_t allowed = 0;
    const rservice_status status =
        rservice_may_retry(code(kinds, words[1]), number(words[2]), number(words[3]), number(words[4]), &allowed);
    if (status != RSERVICE_OK) return "invalid";
    return allowed == 1 ? "yes" : "no";
}

std::string mcp(const Words &words) {
    static const std::map<std::string_view, std::uint32_t> exposures{
        {"Hidden", RSERVICE_EXPOSURE_HIDDEN},
        {"Read", RSERVICE_EXPOSURE_READ},
        {"Confirm", RSERVICE_EXPOSURE_CONFIRM},
        {"Act", RSERVICE_EXPOSURE_ACT}};
    static const std::map<std::string_view, std::uint32_t> effects{
        {"ReadOnly", RSERVICE_EFFECT_READ_ONLY},
        {"LocalEphemeral", RSERVICE_EFFECT_LOCAL_EPHEMERAL},
        {"LocalArtifactWrite", RSERVICE_EFFECT_LOCAL_ARTIFACT_WRITE},
        {"SourceWrite", RSERVICE_EFFECT_SOURCE_WRITE},
        {"DeviceWrite", RSERVICE_EFFECT_DEVICE_WRITE},
        {"LiveRead", RSERVICE_EFFECT_LIVE_READ},
        {"NonProductionWrite", RSERVICE_EFFECT_NON_PRODUCTION_WRITE},
        {"ProductionReversibleWrite", RSERVICE_EFFECT_PRODUCTION_REVERSIBLE_WRITE},
        {"CredentialWrite", RSERVICE_EFFECT_CREDENTIAL_WRITE},
        {"DataMigration", RSERVICE_EFFECT_DATA_MIGRATION},
        {"Destructive", RSERVICE_EFFECT_DESTRUCTIVE},
        {"UnknownRemoteEffect", RSERVICE_EFFECT_UNKNOWN_REMOTE_EFFECT}};
    static const char *const visibilities[] = {"unlisted", "callable", "confirmed", "refused"};
    std::uint32_t visibility = 0;
    if (rservice_mcp_visibility(code(exposures, words[1]), code(effects, words[2]), &visibility) != RSERVICE_OK) {
        return "invalid";
    }
    return visibilities[visibility];
}

std::string answer(const Words &words) {
    if (words[0] == "opid") return op_id(words);
    if (words[0] == "classify") return classify(words);
    if (words[0] == "retry") return retry(words);
    return mcp(words);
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
