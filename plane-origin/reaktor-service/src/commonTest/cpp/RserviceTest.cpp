#include "reaktor/service/rservice.h"

#include <cstdint>
#include <cstdio>
#include <initializer_list>
#include <string_view>
#include <vector>

namespace {

int failures = 0;

void expect(bool condition, std::string_view what) {
    if (!condition) {
        std::fprintf(stderr, "rservice check failed: %.*s\n", static_cast<int>(what.size()), what.data());
        ++failures;
    }
}

bool accepted(std::initializer_list<std::uint8_t> bytes) {
    const std::vector<std::uint8_t> text(bytes);
    std::uint32_t id = 0;
    return rservice_op_id(text.data(), static_cast<std::uint32_t>(text.size()), &id) == RSERVICE_OK;
}

void utf8_boundaries() {
    expect(accepted({0x00}) && accepted({0x7F}), "ASCII");
    expect(accepted({0xC2, 0x80}) && accepted({0xDF, 0xBF}), "two-byte bounds");
    expect(accepted({0xE0, 0xA0, 0x80}) && accepted({0xED, 0x9F, 0xBF}), "three-byte bounds below surrogates");
    expect(accepted({0xEE, 0x80, 0x80}) && accepted({0xEF, 0xBF, 0xBF}), "three-byte bounds above surrogates");
    expect(accepted({0xF0, 0x90, 0x80, 0x80}) && accepted({0xF4, 0x8F, 0xBF, 0xBF}), "four-byte bounds");
    expect(!accepted({0xC0, 0x80}) && !accepted({0xC1, 0xBF}), "overlong two-byte forms");
    expect(!accepted({0xE0, 0x9F, 0xBF}) && !accepted({0xF0, 0x8F, 0xBF, 0xBF}), "overlong longer forms");
    expect(!accepted({0xED, 0xA0, 0x80}) && !accepted({0xED, 0xBF, 0xBF}), "surrogates");
    expect(!accepted({0xF4, 0x90, 0x80, 0x80}) && !accepted({0xF5, 0x80, 0x80, 0x80}), "beyond U+10FFFF");
    expect(!accepted({0x80}) && !accepted({0xFF}), "stray bytes");
    expect(!accepted({0xE2, 0x82}) && !accepted({0xF0, 0x90, 0x80}), "truncated sequences");
    expect(!accepted({0xC2, 0x41}) && !accepted({0xE2, 0x28, 0xA1}), "broken continuations");
}

std::uint32_t outcome(std::uint32_t status) {
    std::uint32_t answer = 99;
    expect(rservice_classify(status, &answer) == RSERVICE_OK, "classify answers every status");
    return answer;
}

void every_status_classifies() {
    for (std::uint32_t status = 0; status < 1000; ++status) {
        const bool refused = status == 408 || status == 429 || status == 501 || status == 503;
        std::uint32_t expected = RSERVICE_OUTCOME_UNKNOWN;
        if (status >= 200 && status <= 299) expected = RSERVICE_OUTCOME_SUCCESS;
        else if (refused) expected = RSERVICE_OUTCOME_FAILURE;
        else if (status >= 400 && status <= 499) expected = RSERVICE_OUTCOME_REJECTION;
        expect(outcome(status) == expected, "a status classifies as the spec says");
    }
    expect(outcome(UINT32_MAX) == RSERVICE_OUTCOME_UNKNOWN, "the largest status is unknown");
}

void retry_truth_table() {
    for (std::uint32_t kind = 0; kind <= RSERVICE_KIND_CONTRACT_DRIFT; ++kind) {
        for (const std::uint32_t status : {0U, 408U, 500U, 501U, 503U, 504U}) {
            for (std::uint32_t flags = 0; flags < 4; ++flags) {
                const std::uint32_t not_executed = flags & 1U;
                const std::uint32_t retriable = flags >> 1U;
                std::uint32_t allowed = 99;
                expect(rservice_may_retry(kind, status, not_executed, retriable, &allowed) == RSERVICE_OK,
                       "every kind answers");
                bool expected = false;
                if (kind == RSERVICE_KIND_UNAVAILABLE) expected = status != 501 && (not_executed | retriable) == 1;
                if (kind == RSERVICE_KIND_OUTCOME_UNKNOWN) expected = retriable == 1;
                expect(allowed == (expected ? 1U : 0U), "retry follows the spec");
            }
        }
    }
    std::uint32_t allowed = 0;
    expect(rservice_may_retry(RSERVICE_KIND_UNAVAILABLE, 503, 2, 0, &allowed) == RSERVICE_INVALID_ARGUMENT,
           "flags are 0 or 1");
}

void mcp_visibility_table() {
    std::uint32_t refused = 0;
    std::uint32_t callable = 0;
    for (std::uint32_t exposure = 0; exposure <= RSERVICE_EXPOSURE_ACT; ++exposure) {
        for (std::uint32_t effect = 0; effect < RSERVICE_EFFECT_COUNT; ++effect) {
            std::uint32_t visibility = 99;
            expect(rservice_mcp_visibility(exposure, effect, &visibility) == RSERVICE_OK, "every pair answers");
            refused += visibility == RSERVICE_VISIBILITY_REFUSED ? 1U : 0U;
            callable += visibility == RSERVICE_VISIBILITY_CALLABLE ? 1U : 0U;
        }
    }
    expect(refused == 15, "Read refuses ten effects and Act five");
    expect(callable == 9, "two reads and seven acts are callable at will");
    std::uint32_t visibility = 0;
    expect(rservice_mcp_visibility(4, 0, &visibility) == RSERVICE_INVALID_ARGUMENT, "unknown exposure");
}

}  // namespace

int main() {
    utf8_boundaries();
    every_status_classifies();
    retry_truth_table();
    mcp_visibility_table();
    return failures == 0 ? 0 : 1;
}
