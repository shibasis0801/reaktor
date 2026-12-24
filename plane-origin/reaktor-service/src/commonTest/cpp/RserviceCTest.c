#include "reaktor/service/rservice.h"

#include <stdio.h>
#include <string.h>

static int failures;

static void expect(int condition, const char *what) {
    if (!condition) {
        fprintf(stderr, "C11 ABI check failed: %s\n", what);
        ++failures;
    }
}

static uint32_t op_id(const char *text) {
    uint32_t id = 0;
    expect(rservice_op_id((const uint8_t *)text, (uint32_t)strlen(text), &id) == RSERVICE_OK, text);
    return id;
}

int main(void) {
    static const uint8_t surrogate[] = {0xED, 0xA0, 0x80};
    uint32_t answer = 0;

    expect(rservice_abi_version() == RSERVICE_ABI_VERSION, "ABI version");
    expect(rservice_spec_fingerprint() == RSERVICE_SPEC_FINGERPRINT, "spec fingerprint");
    expect(rservice_op_id(NULL, 0, &answer) == RSERVICE_OK && answer == RSERVICE_FNV_OFFSET_BASIS, "empty text");
    expect(op_id("a") == 0xE40C292CU, "the FNV-1a reference value of 'a'");
    expect(op_id("foobar") == 0xBF9CF968U, "the FNV-1a reference value of 'foobar'");
    expect(rservice_op_id(surrogate, 3, &answer) == RSERVICE_INVALID_ARGUMENT, "a surrogate is not UTF-8");
    expect(rservice_classify(204, &answer) == RSERVICE_OK && answer == RSERVICE_OUTCOME_SUCCESS, "2xx succeeds");
    expect(rservice_classify(429, &answer) == RSERVICE_OK && answer == RSERVICE_OUTCOME_FAILURE, "429 is a refusal");
    expect(rservice_classify(404, &answer) == RSERVICE_OK && answer == RSERVICE_OUTCOME_REJECTION, "404 rejects");
    expect(rservice_classify(500, &answer) == RSERVICE_OK && answer == RSERVICE_OUTCOME_UNKNOWN, "500 is unknown");
    expect(rservice_may_retry(RSERVICE_KIND_UNAVAILABLE, 503, 1, 0, &answer) == RSERVICE_OK && answer == 1,
           "a refusal before running repeats");
    expect(rservice_may_retry(RSERVICE_KIND_UNAVAILABLE, 501, 1, 1, &answer) == RSERVICE_OK && answer == 0,
           "501 never changes");
    expect(rservice_may_retry(RSERVICE_KIND_CONTRACT_DRIFT, 502, 1, 1, &answer) == RSERVICE_OK && answer == 0,
           "drift never repeats");
    expect(rservice_may_retry(4, 503, 0, 0, &answer) == RSERVICE_INVALID_ARGUMENT, "unknown kind");
    expect(rservice_mcp_visibility(RSERVICE_EXPOSURE_READ, RSERVICE_EFFECT_LIVE_READ, &answer) == RSERVICE_OK &&
               answer == RSERVICE_VISIBILITY_CALLABLE,
           "reads may be called at will");
    expect(rservice_mcp_visibility(RSERVICE_EXPOSURE_ACT, RSERVICE_EFFECT_DESTRUCTIVE, &answer) == RSERVICE_OK &&
               answer == RSERVICE_VISIBILITY_REFUSED,
           "destructive work needs a person");
    expect(rservice_mcp_visibility(RSERVICE_EXPOSURE_HIDDEN, RSERVICE_EFFECT_COUNT, &answer) ==
               RSERVICE_INVALID_ARGUMENT,
           "unknown effect");
    expect(rservice_classify(200, NULL) == RSERVICE_INVALID_ARGUMENT, "no output");
    return failures == 0 ? 0 : 1;
}
