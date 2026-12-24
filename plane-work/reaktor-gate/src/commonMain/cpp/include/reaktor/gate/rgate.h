#ifndef REAKTOR_GATE_H
#define REAKTOR_GATE_H

#include <stdint.h>
#include "rgate_codes.h"

#ifdef __cplusplus
extern "C" {
#define RGATE_NOEXCEPT noexcept
#else
#define RGATE_NOEXCEPT
#endif

typedef uint32_t rgate_status;

typedef struct rgate_seat_policy {
    uint32_t mode;
    uint32_t allow;
    uint32_t ask;
    uint32_t prohibited; /* Bit n prohibits effect n and every effect that covers it. */
} rgate_seat_policy;

uint32_t rgate_abi_version(void) RGATE_NOEXCEPT;
uint64_t rgate_spec_fingerprint(void) RGATE_NOEXCEPT;

/* Output pointers are required and written only on RGATE_OK. */
rgate_status rgate_covers(uint32_t higher, uint32_t lower, uint32_t *covered) RGATE_NOEXCEPT;

/* verified is 0 or 1. Only a trusted verifier may set 1 after checking the caller and exact binding. */
rgate_status rgate_decide(
    const rgate_seat_policy *policy, uint32_t effect, uint32_t production_action,
    uint32_t caller_proof, uint32_t verified, uint32_t *decision
) RGATE_NOEXCEPT;

rgate_status rgate_approval_step(uint32_t state, uint32_t event, uint32_t *next_state) RGATE_NOEXCEPT;

#ifdef __cplusplus
}
#endif

#undef RGATE_NOEXCEPT
#endif
