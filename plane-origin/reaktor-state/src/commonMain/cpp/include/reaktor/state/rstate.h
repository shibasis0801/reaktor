#ifndef REAKTOR_STATE_RSTATE_H
#define REAKTOR_STATE_RSTATE_H

/*
 * libreaktor_state: compiled state machine tables of reaktor-state and the inertial component
 * lifecycle behind a frozen C11 ABI. Every function is pure, allocation-free, thread-safe and never
 * throws; it returns an rstate_status and writes outputs only on RSTATE_OK.
 *
 * A table is borrowed for the length of each call. rstate_table_check admits a table once; the
 * queries then check only their indices, so they must be given admitted tables.
 */

#include <stddef.h>
#include <stdint.h>

#if defined(_WIN32) && !defined(RSTATE_STATIC)
#  if defined(RSTATE_BUILD)
#    define RSTATE_API __declspec(dllexport)
#  else
#    define RSTATE_API __declspec(dllimport)
#  endif
#elif defined(__GNUC__) || defined(__clang__)
#  define RSTATE_API __attribute__((visibility("default")))
#else
#  define RSTATE_API
#endif

#ifdef __cplusplus
#  define RSTATE_NOEXCEPT noexcept
extern "C" {
#else
#  define RSTATE_NOEXCEPT
#endif

#define RSTATE_ABI_VERSION 1u
#define RSTATE_SPEC_FINGERPRINT UINT64_C(0xf5192a4bbdc0c76e)

#define RSTATE_OK 0u
#define RSTATE_INVALID_ARGUMENT 1u
#define RSTATE_REJECTED 2u

#define RSTATE_CLOSED (-1)
#define RSTATE_CHOICE (-2)
#define RSTATE_ANY UINT32_C(0xffffffff)
#define RSTATE_MAX_WORDS UINT64_C(16000000)

#define RSTATE_INACTIVE 0u
#define RSTATE_ACTIVATING 1u
#define RSTATE_ACTIVE 2u
#define RSTATE_DEACTIVATING 3u
#define RSTATE_FAILED 4u
#define RSTATE_PHASE_COUNT 5u

#define RSTATE_ACTIVATE 0u
#define RSTATE_ACTIVATED 1u
#define RSTATE_DEACTIVATE 2u
#define RSTATE_DEACTIVATED 3u
#define RSTATE_FAIL 4u
#define RSTATE_STALL 5u
#define RSTATE_SIGNAL_COUNT 6u

typedef uint32_t rstate_status;

/*
 * A compiled transition table. A bit set is (states + 31) / 32 words, state t being bit t % 32 of
 * word t / 32. An array may be NULL only when the shape makes it empty.
 */
typedef struct rstate_table {
    uint32_t states;
    uint32_t moves;
    const int32_t *target;  /* states * moves cells, row-major by state: a state, CLOSED or CHOICE */
    const uint32_t *choice; /* one bit set per cell: the states a CHOICE cell may land in */
    const uint32_t *reach;  /* one bit set per state: where its open moves may land */
    const uint32_t *finals; /* one bit set */
} rstate_table;

RSTATE_API uint32_t rstate_abi_version(void) RSTATE_NOEXCEPT;
RSTATE_API uint64_t rstate_spec_fingerprint(void) RSTATE_NOEXCEPT;

/* RSTATE_OK when the table keeps every admission rule of the spec, RSTATE_INVALID_ARGUMENT otherwise. */
RSTATE_API rstate_status rstate_table_check(const rstate_table *table) RSTATE_NOEXCEPT;

RSTATE_API rstate_status rstate_next(const rstate_table *table, uint32_t state, uint32_t move,
                                     int32_t *cell) RSTATE_NOEXCEPT;
RSTATE_API rstate_status rstate_allows(const rstate_table *table, uint32_t state, uint32_t move, uint32_t to,
                                       uint32_t *allowed) RSTATE_NOEXCEPT;
RSTATE_API rstate_status rstate_reaches(const rstate_table *table, uint32_t state, uint32_t to,
                                        uint32_t *reached) RSTATE_NOEXCEPT;

/*
 * Where move lands from state. A deterministic cell lands on its target when into is that target or
 * RSTATE_ANY; a CHOICE cell lands on into when it may. Anything else is RSTATE_REJECTED.
 */
RSTATE_API rstate_status rstate_step(const rstate_table *table, uint32_t state, uint32_t move, uint32_t into,
                                     uint32_t *next) RSTATE_NOEXCEPT;
RSTATE_API rstate_status rstate_is_final(const rstate_table *table, uint32_t state,
                                         uint32_t *final_state) RSTATE_NOEXCEPT;

/* The inertial lifecycle: the phase signal leads to, or RSTATE_REJECTED when phase does not hear it. */
RSTATE_API rstate_status rstate_inertial_step(uint32_t phase, uint32_t signal, uint32_t *next) RSTATE_NOEXCEPT;

#ifdef __cplusplus
}
#endif

#endif
