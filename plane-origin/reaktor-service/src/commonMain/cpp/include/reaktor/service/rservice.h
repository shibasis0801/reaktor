#ifndef REAKTOR_SERVICE_RSERVICE_H
#define REAKTOR_SERVICE_RSERVICE_H

/*
 * libreaktor_service: the call decisions of reaktor-service behind a frozen C11 ABI — operation ids,
 * how an answer status classifies, whether a failed call may be repeated, and how an operation may be
 * offered to agents over MCP. Every function is pure, allocation-free, thread-safe and never throws; it
 * returns an rservice_status and writes its output only on RSERVICE_OK.
 */

#include <stddef.h>
#include <stdint.h>

#if defined(_WIN32) && !defined(RSERVICE_STATIC)
#  if defined(RSERVICE_BUILD)
#    define RSERVICE_API __declspec(dllexport)
#  else
#    define RSERVICE_API __declspec(dllimport)
#  endif
#elif defined(__GNUC__) || defined(__clang__)
#  define RSERVICE_API __attribute__((visibility("default")))
#else
#  define RSERVICE_API
#endif

#ifdef __cplusplus
#  define RSERVICE_NOEXCEPT noexcept
extern "C" {
#else
#  define RSERVICE_NOEXCEPT
#endif

#define RSERVICE_ABI_VERSION 1u
#define RSERVICE_SPEC_FINGERPRINT UINT64_C(0x636eecce7056dfed)

#define RSERVICE_OK 0u
#define RSERVICE_INVALID_ARGUMENT 1u

#define RSERVICE_FNV_OFFSET_BASIS 2166136261u
#define RSERVICE_FNV_PRIME 16777619u

#define RSERVICE_OUTCOME_SUCCESS 0u
#define RSERVICE_OUTCOME_REJECTION 1u
#define RSERVICE_OUTCOME_FAILURE 2u
#define RSERVICE_OUTCOME_UNKNOWN 3u

#define RSERVICE_KIND_REJECTED 0u
#define RSERVICE_KIND_UNAVAILABLE 1u
#define RSERVICE_KIND_OUTCOME_UNKNOWN 2u
#define RSERVICE_KIND_CONTRACT_DRIFT 3u

#define RSERVICE_EFFECT_READ_ONLY 0u
#define RSERVICE_EFFECT_LOCAL_EPHEMERAL 1u
#define RSERVICE_EFFECT_LOCAL_ARTIFACT_WRITE 2u
#define RSERVICE_EFFECT_SOURCE_WRITE 3u
#define RSERVICE_EFFECT_DEVICE_WRITE 4u
#define RSERVICE_EFFECT_LIVE_READ 5u
#define RSERVICE_EFFECT_NON_PRODUCTION_WRITE 6u
#define RSERVICE_EFFECT_PRODUCTION_REVERSIBLE_WRITE 7u
#define RSERVICE_EFFECT_CREDENTIAL_WRITE 8u
#define RSERVICE_EFFECT_DATA_MIGRATION 9u
#define RSERVICE_EFFECT_DESTRUCTIVE 10u
#define RSERVICE_EFFECT_UNKNOWN_REMOTE_EFFECT 11u
#define RSERVICE_EFFECT_COUNT 12u

#define RSERVICE_EXPOSURE_HIDDEN 0u
#define RSERVICE_EXPOSURE_READ 1u
#define RSERVICE_EXPOSURE_CONFIRM 2u
#define RSERVICE_EXPOSURE_ACT 3u

#define RSERVICE_VISIBILITY_UNLISTED 0u
#define RSERVICE_VISIBILITY_CALLABLE 1u
#define RSERVICE_VISIBILITY_CONFIRMED 2u
#define RSERVICE_VISIBILITY_REFUSED 3u

typedef uint32_t rservice_status;

RSERVICE_API uint32_t rservice_abi_version(void) RSERVICE_NOEXCEPT;
RSERVICE_API uint64_t rservice_spec_fingerprint(void) RSERVICE_NOEXCEPT;

/* The 32-bit FNV-1a id of length bytes of well-formed UTF-8; utf8 is NULL only when length is 0. */
RSERVICE_API rservice_status rservice_op_id(const uint8_t *utf8, uint32_t length, uint32_t *op_id) RSERVICE_NOEXCEPT;

/* The RSERVICE_OUTCOME_* a call answered with status comes to. */
RSERVICE_API rservice_status rservice_classify(uint32_t status, uint32_t *outcome) RSERVICE_NOEXCEPT;

/*
 * 1 when a call that failed as kind with status may be repeated without repeating its effect: an
 * unavailable call when status is not 501 and it never ran or is retriable, an unknown outcome only
 * when retriable. not_executed and retriable are 0 or 1.
 */
RSERVICE_API rservice_status rservice_may_retry(uint32_t kind, uint32_t status, uint32_t not_executed,
                                                uint32_t retriable, uint32_t *allowed) RSERVICE_NOEXCEPT;

/* The RSERVICE_VISIBILITY_* of an operation with effect offered to agents as exposure. */
RSERVICE_API rservice_status rservice_mcp_visibility(uint32_t exposure, uint32_t effect,
                                                     uint32_t *visibility) RSERVICE_NOEXCEPT;

#ifdef __cplusplus
}
#endif

#endif
