#ifndef REAKTOR_CORE_RCORE_H
#define REAKTOR_CORE_RCORE_H

/*
 * libreaktor_core: the truth lattice, stable identities and hybrid logical clock readings of
 * reaktor-core behind a frozen C11 ABI. Every function is pure, allocation-free, thread-safe and
 * never throws; it returns an rcore_status and writes outputs only on RCORE_OK.
 *
 * Text crosses the ABI as UTF-16 code units, the unit stable ids are defined over, or as UTF-8
 * through the _utf8 variants, which decode strictly and hash the same code units. A pointer may be
 * NULL only when its length is zero.
 */

#include <stddef.h>
#include <stdint.h>

#if defined(_WIN32) && !defined(RCORE_STATIC)
#  if defined(RCORE_BUILD)
#    define RCORE_API __declspec(dllexport)
#  else
#    define RCORE_API __declspec(dllimport)
#  endif
#elif defined(__GNUC__) || defined(__clang__)
#  define RCORE_API __attribute__((visibility("default")))
#else
#  define RCORE_API
#endif

#ifdef __cplusplus
#  define RCORE_NOEXCEPT noexcept
extern "C" {
#else
#  define RCORE_NOEXCEPT
#endif

#define RCORE_ABI_VERSION 1u
#define RCORE_SPEC_FINGERPRINT UINT64_C(0x7ad2d959696da2e2)

#define RCORE_OK 0u
#define RCORE_INVALID_ARGUMENT 1u
#define RCORE_REJECTED 2u

#define RCORE_TRUTH_LIVE 0u
#define RCORE_TRUTH_SOURCE 1u
#define RCORE_TRUTH_INFERRED 2u
#define RCORE_TRUTH_IMPORTED 3u
#define RCORE_TRUTH_STALE 4u
#define RCORE_TRUTH_PARTIAL 5u
#define RCORE_TRUTH_FIXTURE 6u
#define RCORE_TRUTH_FAILED 7u
#define RCORE_TRUTH_UNKNOWN 8u
#define RCORE_TRUTH_COUNT 9u

#define RCORE_CLOCK_MAX_COUNTER 999999u

typedef uint32_t rcore_status;

/* A version-5 shaped UUID: most holds its high 64 bits (canonical bytes 0-7), least the low 64. */
typedef struct rcore_uuid {
    uint64_t most;
    uint64_t least;
} rcore_uuid;

/* A hybrid logical clock reading. wall_millis is never negative; reserved must be zero. */
typedef struct rcore_clock_reading {
    int64_t wall_millis;
    uint32_t counter;
    uint32_t reserved;
} rcore_clock_reading;

RCORE_API uint32_t rcore_abi_version(void) RCORE_NOEXCEPT;
RCORE_API uint64_t rcore_spec_fingerprint(void) RCORE_NOEXCEPT;

/* Weakness rank: 0 for the strongest class, RCORE_TRUTH_COUNT - 1 for Unknown. */
RCORE_API rcore_status rcore_truth_rank(uint32_t truth, uint32_t *rank) RCORE_NOEXCEPT;

/* The weaker of two classes: a join proves health exactly when both operands do. */
RCORE_API rcore_status rcore_truth_join(uint32_t first, uint32_t second, uint32_t *joined) RCORE_NOEXCEPT;

/* The weakest of count classes; an empty join is Unknown. */
RCORE_API rcore_status rcore_truth_join_all(const uint32_t *truths, size_t count, uint32_t *joined) RCORE_NOEXCEPT;

/* The id of name in a namespace, which must end in ':'. */
RCORE_API rcore_status rcore_stable_uuid(
    const uint16_t *space, size_t space_length, const uint16_t *name, size_t name_length, rcore_uuid *id
) RCORE_NOEXCEPT;

RCORE_API rcore_status rcore_stable_uuid_utf8(
    const char *space, size_t space_length, const char *name, size_t name_length, rcore_uuid *id
) RCORE_NOEXCEPT;

/* The id of the node declared as name under the dotted property path parent, '.' trimmed from both. */
RCORE_API rcore_status rcore_stable_node_id(
    const uint16_t *parent, size_t parent_length, const uint16_t *name, size_t name_length, rcore_uuid *id
) RCORE_NOEXCEPT;

RCORE_API rcore_status rcore_stable_node_id_utf8(
    const char *parent, size_t parent_length, const char *name, size_t name_length, rcore_uuid *id
) RCORE_NOEXCEPT;

/* The id of the node declared as name under a node that already carries the id parent. */
RCORE_API rcore_status rcore_stable_child_id(
    const rcore_uuid *parent, const uint16_t *name, size_t name_length, rcore_uuid *id
) RCORE_NOEXCEPT;

/* The reading for a local event at now_millis: later than last and never behind the wall clock. */
RCORE_API rcore_status rcore_clock_monotonic_next(
    const rcore_clock_reading *last, int64_t now_millis, rcore_clock_reading *next
) RCORE_NOEXCEPT;

/* Takes in a remote reading; RCORE_REJECTED when it runs more than max_drift_millis ahead of now. */
RCORE_API rcore_status rcore_clock_observe(
    const rcore_clock_reading *local, const rcore_clock_reading *remote, int64_t now_millis,
    int64_t max_drift_millis, rcore_clock_reading *next
) RCORE_NOEXCEPT;

/* -1, 0 or 1 as first orders before, level with or after second. */
RCORE_API rcore_status rcore_clock_compare(
    const rcore_clock_reading *first, const rcore_clock_reading *second, int32_t *order
) RCORE_NOEXCEPT;

#ifdef __cplusplus
}
#endif

#undef RCORE_NOEXCEPT
#endif
