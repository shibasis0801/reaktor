#ifndef REAKTOR_GRAPH_RGRAPH_H
#define REAKTOR_GRAPH_RGRAPH_H

/*
 * libreaktor_graph: the dependency topology and offer resolution of reaktor-graph-runtime behind a
 * frozen C11 ABI. Every function is pure, thread-safe and never throws; it returns an rgraph_status
 * and writes outputs only on RGRAPH_OK. Inputs are borrowed for the length of each call.
 *
 * rgraph_teardown and rgraph_cycles take O(nodes) scratch from the heap and return RGRAPH_NO_MEMORY
 * when they cannot have it. Every other function is allocation-free.
 */

#include <stddef.h>
#include <stdint.h>

#if defined(_WIN32) && !defined(RGRAPH_STATIC)
#  if defined(RGRAPH_BUILD)
#    define RGRAPH_API __declspec(dllexport)
#  else
#    define RGRAPH_API __declspec(dllimport)
#  endif
#elif defined(__GNUC__) || defined(__clang__)
#  define RGRAPH_API __attribute__((visibility("default")))
#else
#  define RGRAPH_API
#endif

#ifdef __cplusplus
#  define RGRAPH_NOEXCEPT noexcept
extern "C" {
#else
#  define RGRAPH_NOEXCEPT
#endif

#define RGRAPH_ABI_VERSION 1u
#define RGRAPH_SPEC_FINGERPRINT UINT64_C(0xe0c3ef468f42566b)

#define RGRAPH_OK 0u
#define RGRAPH_INVALID_ARGUMENT 1u
#define RGRAPH_NO_MEMORY 2u

#define RGRAPH_MAX_NODES 1048576u
#define RGRAPH_MAX_EDGES 16777216u
#define RGRAPH_MAX_OFFERS 1048576u

#define RGRAPH_ONE 0u
#define RGRAPH_OPTIONAL 1u
#define RGRAPH_MANY 2u

#define RGRAPH_PASS_KEYED 0u
#define RGRAPH_PASS_ANY 1u

#define RGRAPH_CHOSEN 0u
#define RGRAPH_MISSING 1u
#define RGRAPH_EMPTY 2u
#define RGRAPH_AMBIGUOUS 3u

typedef uint32_t rgraph_status;

/*
 * Who consumes from whom among members 0 to nodes - 1: member i consumes from providers[offsets[i]]
 * up to, not including, providers[offsets[i + 1]], in the order its consumer ports reach them.
 */
typedef struct rgraph_topology {
    uint32_t nodes;
    uint32_t edges;
    const uint32_t *offsets;   /* nodes + 1 entries */
    const uint32_t *providers; /* edges member indices; NULL only when edges is 0 */
} rgraph_topology;

/* The consumer port being wired, with its partition interned by the caller. */
typedef struct rgraph_consumer {
    uint32_t cardinality; /* RGRAPH_ONE, RGRAPH_OPTIONAL or RGRAPH_MANY */
    uint32_t partition;
    uint32_t unkeyed;     /* 1 when the consumer's own key is empty */
    uint32_t pass;        /* RGRAPH_PASS_KEYED or RGRAPH_PASS_ANY */
} rgraph_consumer;

/* One provider the consumer could take, listed nearest scope first. */
typedef struct rgraph_offer {
    uint32_t scope;     /* scopes out from the consumer's graph, 0 for its own */
    uint32_t partition; /* interned like the consumer's */
    int32_t priority;
    int32_t ordinal;
    uint32_t keyed;     /* 1 when the provider's key equals the consumer's */
} rgraph_offer;

RGRAPH_API uint32_t rgraph_abi_version(void) RGRAPH_NOEXCEPT;
RGRAPH_API uint64_t rgraph_spec_fingerprint(void) RGRAPH_NOEXCEPT;

/* RGRAPH_OK when the topology keeps every admission rule of the spec, RGRAPH_INVALID_ARGUMENT otherwise. */
RGRAPH_API rgraph_status rgraph_topology_check(const rgraph_topology *topology) RGRAPH_NOEXCEPT;

/* Writes nodes member indices to order: consumers before the providers they consume from. */
RGRAPH_API rgraph_status rgraph_teardown(const rgraph_topology *topology, uint32_t *order) RGRAPH_NOEXCEPT;

/* Writes nodes flags to cyclic: 1 for each member on a dependency cycle. */
RGRAPH_API rgraph_status rgraph_cycles(const rgraph_topology *topology, uint8_t *cyclic) RGRAPH_NOEXCEPT;

/* Writes nodes flags to relied: 1 for each member another active member consumes from. */
RGRAPH_API rgraph_status rgraph_relied(const rgraph_topology *topology, const uint8_t *active,
                                       uint8_t *relied) RGRAPH_NOEXCEPT;

/*
 * Chooses what consumer takes from count offers: their indices in rank order to order, how many
 * to chosen, and RGRAPH_CHOSEN, RGRAPH_MISSING, RGRAPH_EMPTY or RGRAPH_AMBIGUOUS to verdict.
 */
RGRAPH_API rgraph_status rgraph_resolve(const rgraph_consumer *consumer, const rgraph_offer *offers, uint32_t count,
                                        uint32_t *order, uint32_t *chosen, uint32_t *verdict) RGRAPH_NOEXCEPT;

#ifdef __cplusplus
}
#endif

#endif
