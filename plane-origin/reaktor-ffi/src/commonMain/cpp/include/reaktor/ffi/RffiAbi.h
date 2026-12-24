#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ============================================================================
 * reaktor-ffi Stable C11 ABI (Tier 1 In-Process, Tier 2 SHM IPC, Tier 3 Net)
 * ============================================================================ */

#define RFFI_MAGIC_LO        0x52u /* 'R' */
#define RFFI_MAGIC_HI        0x46u /* 'F' */
#define RFFI_PROTO_VERSION   1u
#define RFFI_STRUCT_MAGIC    0x52535452u /* "RSTR" little-endian */
#define RFFI_RKSTRUCT_MAGIC  0x5443555254534B52ull /* "RKSTRUCT" Rev 4.1 little-endian */

/* Frame kinds (4-bit field in byte 2 low nibble) */
typedef enum rffi_frame_kind_t {
    RFFI_KIND_ASK       = 0x1u,
    RFFI_KIND_ANSWER    = 0x2u,
    RFFI_KIND_OPEN      = 0x3u,
    RFFI_KIND_ITEM      = 0x4u,
    RFFI_KIND_END       = 0x5u,
    RFFI_KIND_CANCEL    = 0x6u,
    RFFI_KIND_CREDIT    = 0x7u,
    RFFI_KIND_HANDSHAKE = 0x8u,
    RFFI_KIND_PING      = 0x9u,
    RFFI_KIND_PONG      = 0xAu,
    RFFI_KIND_EVENT     = 0xBu
} rffi_frame_kind_t;

/* Frame flags (byte 3) */
typedef enum rffi_frame_flags_t {
    RFFI_FLAG_NONE          = 0x00u,
    RFFI_FLAG_PREVERIFIED   = 0x01u,
    RFFI_FLAG_RS_DELTA      = 0x02u,
    RFFI_FLAG_HAS_DEADLINE  = 0x04u,
    RFFI_FLAG_PIPELINED     = 0x08u,
    RFFI_FLAG_STRUCT_BLOCK  = 0x10u,
    RFFI_FLAG_NAMED_OP      = 0x20u,
    RFFI_FLAG_CLIENT_STREAM = 0x40u,
    RFFI_FLAG_CREDIT_FLOW   = 0x80u
} rffi_frame_flags_t;

/* Bijective status codes mapped onto reaktor-service 4-way Outcome */
typedef enum rffi_status_t {
    RFFI_OK                    = 0u,

    /* 100..199 -> Rejected (guaranteed zero mutation) */
    RFFI_ERR_REJECTED          = 100u,
    RFFI_ERR_UNKNOWN_OP        = 101u,
    RFFI_ERR_INVALID_ARG       = 102u,
    RFFI_ERR_PIPELINE_BROKEN   = 103u,
    RFFI_ERR_UNAUTHORIZED      = 104u,

    /* 200..299 -> Unavailable (guaranteed never ran) */
    RFFI_ERR_UNAVAILABLE       = 200u,
    RFFI_ERR_CLOSED            = 201u,
    RFFI_ERR_BACKPRESSURED     = 202u,
    RFFI_ERR_DEADLINE_PRE_SEND = 203u,
    RFFI_ERR_BUFFER_TOO_SMALL  = 204u,

    /* 300..399 -> OutcomeUnknown (may have mutated) */
    RFFI_ERR_OUTCOME_UNKNOWN   = 300u,
    RFFI_ERR_TIMEOUT           = 301u,
    RFFI_ERR_DISCONNECTED      = 302u,

    /* 400..499 -> ContractDrift (wire/schema violation) */
    RFFI_ERR_CONTRACT_DRIFT    = 400u,
    RFFI_ERR_BAD_STRUCT_BLOCK  = 401u,
    RFFI_ERR_BAD_FRAME         = 402u
} rffi_status_t;

/* Unified 16-byte little-endian frame header (preserves 8-byte payload alignment) */
typedef struct rffi_frame_header_t {
    uint32_t magic_ver_kind_flags; /* b0='R', b1='F', b2=(ver<<4)|kind, b3=flags */
    uint32_t call_id;
    uint32_t op_id_or_status;      /* op_id (ASK/OPEN), status (ANSWER/END), delta_items (CREDIT) */
    uint32_t payload_len;          /* payload byte length (0 or 8 for CREDIT: u32 delta_bytes + u32 reserved) */
} rffi_frame_header_t;

/* 8-byte trailer prepended to body when RFFI_FLAG_PIPELINED is set */
typedef struct rffi_promise_ref_t {
    uint32_t parent_call_id;
    uint16_t extract_offset;       /* byte offset in parent result to splice (0xFFFF = whole body) */
    uint16_t extract_len;          /* bytes to splice (0 = whole parent body) */
} rffi_promise_ref_t;

typedef struct rffi_slice_t {
    const uint8_t* data;
    uint32_t       len;
    uint32_t       flags;
} rffi_slice_t;

typedef struct rffi_out_buf_t rffi_out_buf_t;

typedef uint8_t* (*rffi_out_grow_fn)(
    rffi_out_buf_t* out,
    uint32_t        needed_cap
);

struct rffi_out_buf_t {
    uint8_t*         data;
    uint32_t         cap;
    uint32_t         len;
    rffi_out_grow_fn grow;
    void*            owner;
};

/* Ensures out->cap >= needed using out->grow when available. Returns out->data or NULL. */
uint8_t* rffi_out_buf_reserve(rffi_out_buf_t* out, uint32_t needed);

typedef uint32_t (*rffi_handler_fn)(
    void*           user_ctx,
    rffi_slice_t    req,
    rffi_out_buf_t* out_resp
);

typedef struct rffi_batch_item_t {
    uint32_t op_id;
    uint32_t req_off;
    uint32_t req_len;
    uint32_t resp_off;
    uint32_t resp_len;
    uint32_t status;
} rffi_batch_item_t;

/* ABI 2 pins the growable response layout and the signed-length return convention.
 * Words 0..7 are the SHA-256 of this header in network word order. Word 8 is the ABI
 * version. Word 9 packs pointer, slice, output and batch sizes, low byte first. */
#define RFFI_ABI_VERSION 2u
#define RFFI_MAX_CALL_BYTES (64u * 1024u * 1024u)
#define RFFI_MAX_LEAF_BYTES 4096u
uint32_t rffi_abi_identity(uint32_t word);

/* ---- Utility ---- */
uint32_t rffi_fnv1a32(const char* str, uint32_t len);
uint32_t rffi_verify_struct_block(const uint8_t* data, uint32_t len);

/* ---- Tier 1: Generational Runtime & Dense O(1) Dispatch ---- */
uint64_t rffi_runtime_create(void);
/* TIMEOUT leaves the handle fenced. Retain callback resources and retry close until it drains. */
uint32_t rffi_runtime_close(uint64_t rt_handle);

uint32_t rffi_register_handler(
    uint64_t        rt_handle,
    uint32_t        op_id,
    rffi_handler_fn fn,
    void*           user_ctx
);

/* Only audited native built-ins can publish LEAF. External callbacks must use flags=0.
 * Critical calls never allocate, wait, grow a buffer, re-enter, or call managed code. */
#define RFFI_OP_LEAF 1u
#define RFFI_LEAF_UNAVAILABLE INT32_MIN

uint32_t rffi_register_handler_flags(
    uint64_t rt_handle, uint32_t op_id, rffi_handler_fn fn, void* user_ctx, uint32_t op_flags
);

uint32_t rffi_op_flags(uint64_t rt_handle, uint32_t op_id);

/* Returns RFFI_LEAF_UNAVAILABLE if no leaf handler was invoked. */
int32_t rffi_call_leaf_sync_len(
    uint64_t rt_handle, uint32_t op_id, const uint8_t* req_ptr, uint32_t req_len,
    uint8_t* resp_ptr, uint32_t resp_cap
);

/* Zero-allocation synchronous call. */
uint32_t rffi_call_sync(
    uint64_t       rt_handle,
    uint32_t       op_id,
    const uint8_t* req_ptr,
    uint32_t       req_len,
    uint8_t*       resp_ptr,
    uint32_t       resp_cap,
    uint32_t*      out_resp_len
);

/* Ordinary synchronous call returning signed length (>= 0 bytes written, < 0 negated status). */
int32_t rffi_call_sync_len(
    uint64_t       rt_handle,
    uint32_t       op_id,
    const uint8_t* req_ptr,
    uint32_t       req_len,
    uint8_t*       resp_ptr,
    uint32_t       resp_cap
);

/* Single-execution synchronous call that grows its output buffer up to max_cap via
 * rffi_out_buf_t::grow without ever re-invoking the handler.
 * On RFFI_OK with *out_len > 0, *out_data is heap-owned and MUST be released via rffi_free_buf. */
uint32_t rffi_call_sync_grow(
    uint64_t       rt_handle,
    uint32_t       op_id,
    const uint8_t* req_ptr,
    uint32_t       req_len,
    uint32_t       initial_cap,
    uint32_t       max_cap,
    uint8_t**      out_data,
    uint32_t*      out_len
);

void rffi_free_buf(uint8_t* ptr);

/* Batched call amortizing FFI transition overhead (Go cgo, Python, JVM micro-ops) */
uint32_t rffi_batch_call(
    uint64_t           rt_handle,
    rffi_batch_item_t* items,
    uint32_t           count,
    const uint8_t*     req_slab,
    uint32_t           req_slab_len,
    uint8_t*           resp_slab,
    uint32_t           resp_slab_cap
);

/* Built-in reference/benchmark operations (op 1: echo, op 2: struct sum/transform,
 * op 3: kv put, op 4: kv get, op 10..12: auth->profile->feed pipelining chain) */
uint32_t rffi_register_builtin_ops(uint64_t rt_handle);

/* ---- Tier 2: Same-Machine Zero-Copy Shared-Memory IPC ---- */
typedef struct rffi_shm_channel_t rffi_shm_channel_t;

rffi_shm_channel_t* rffi_shm_create(const char* name, uint32_t ring_entries_pow2, uint32_t arena_bytes);
rffi_shm_channel_t* rffi_shm_attach(const char* name);
void                rffi_shm_close(rffi_shm_channel_t* ch, int unlink_file);

/* An anonymous channel owns its descriptor. create_fd returns a borrowed descriptor in out_fd.
 * attach_fd duplicates its argument. The base pointer and descriptor expire on channel close.
 * The receiver of recv_fd owns the returned descriptor. */
rffi_shm_channel_t* rffi_shm_create_fd(const char* label, uint32_t ring_entries_pow2, uint32_t arena_bytes, int* out_fd);
rffi_shm_channel_t* rffi_shm_attach_fd(int fd);
/* Pass the 16-byte mapping identity through an authenticated control channel alongside the anonymous fd.
 * The verified attach duplicates the fd and rejects substituted mappings. */
int rffi_shm_identity(const rffi_shm_channel_t* ch, uint8_t identity[16]);
rffi_shm_channel_t* rffi_shm_attach_fd_verified(int fd, const uint8_t identity[16]);
int                 rffi_shm_get_fd(const rffi_shm_channel_t* ch);
uint8_t*            rffi_shm_base_ptr(const rffi_shm_channel_t* ch, size_t* out_size);
int                 rffi_shm_send_fd(int unix_sock_fd, int fd_to_send);
int                 rffi_shm_recv_fd(int unix_sock_fd);

/* Bounds every wait on the peer (0 restores the 30 s default). A call that cannot publish in time returns
 * -RFFI_ERR_DEADLINE_PRE_SEND; one that published but got no answer returns -RFFI_ERR_TIMEOUT. */
void                rffi_shm_set_timeout_ms(rffi_shm_channel_t* ch, uint32_t timeout_ms);

/* Zero-copy client call (copies req/resp into/out of shared arena; waits with adaptive spin/sleep) */
int32_t rffi_shm_call(
    rffi_shm_channel_t* ch,
    uint32_t            op_id,
    const uint8_t*      req_ptr,
    uint32_t            req_len,
    uint8_t*            resp_ptr,
    uint32_t            resp_cap,
    uint32_t            spin_iters
);

/* Per-call relative budget, including local queueing. A zero budget never publishes. */
int32_t rffi_shm_call_timeout(rffi_shm_channel_t* ch, uint32_t op_id, const uint8_t* req_ptr, uint32_t req_len,
                              uint8_t* resp_ptr, uint32_t resp_cap, uint32_t spin_iters, uint64_t timeout_ns);

/* The loan offset is an opaque, single-use generation token. Release a cancelled loan or a
 * successful borrowed response with that token before another call. A failed submit consumes
 * the valid loan. Close invalidates every view. */
int32_t rffi_shm_release(rffi_shm_channel_t* ch, uint64_t token);
uint8_t* rffi_shm_loan_req(rffi_shm_channel_t* ch, uint32_t req_len, uint64_t* out_req_off);

int32_t rffi_shm_submit_borrow(
    rffi_shm_channel_t* ch,
    uint32_t            op_id,
    uint64_t            req_off,
    uint32_t            req_len,
    const uint8_t**     out_resp_ptr,
    uint32_t*           out_resp_len,
    uint32_t            spin_iters
);

/* Cross-language kernel doorbell wake (used by JVM/Python/C# when kWaitBit is set by C++23 peer) */
void rffi_shm_wake_doorbell(void* doorbell_addr);
void rffi_shm_wait_doorbell(void* doorbell_addr, uint32_t observed, uint32_t timeout_us);

/* Zero-copy server poll loop serving registered runtime handlers */
int32_t rffi_shm_serve_once(
    rffi_shm_channel_t* ch,
    uint64_t            rt_handle,
    uint32_t            spin_iters,
    uint32_t            sleep_timeout_us
);

/* ---- Tier 3: Authenticated Multiplexed Binary RFFI/1 TCP on loopback ---- */
typedef struct rffi_net_server_t rffi_net_server_t;
typedef struct rffi_net_client_t rffi_net_client_t;

#define RFFI_NET_KEY_BYTES 32u

/* The unkeyed convenience entry points share a process-local random key. */
rffi_net_server_t* rffi_net_server_start(uint16_t port, uint64_t rt_handle, uint16_t* out_bound_port);
rffi_net_client_t* rffi_net_client_connect(const char* host, uint16_t port);
/* Provision the same 32-byte random key out of band for cross-process connections. */
rffi_net_server_t* rffi_net_server_start_authenticated(
    uint16_t port, uint64_t rt_handle, uint16_t* out_bound_port, const uint8_t* key, uint32_t key_len);
rffi_net_client_t* rffi_net_client_connect_authenticated(
    const char* host, uint16_t port, const uint8_t* key, uint32_t key_len);
/* TIMEOUT shuts down all sockets and retains server ownership for a later retry. */
uint32_t           rffi_net_server_stop(rffi_net_server_t* srv);
void               rffi_net_client_close(rffi_net_client_t* cli);

int32_t rffi_net_call(
    rffi_net_client_t* cli,
    uint32_t           op_id,
    const uint8_t*     req_ptr,
    uint32_t           req_len,
    uint8_t*           resp_ptr,
    uint32_t           resp_cap
);

/* Promise-pipelined multi-hop call chain in 1 RTT */
int32_t rffi_net_call_pipeline(
    rffi_net_client_t* cli,
    const uint32_t*    op_ids,
    uint32_t           hop_count,
    const uint8_t*     first_req_ptr,
    uint32_t           first_req_len,
    uint8_t*           final_resp_ptr,
    uint32_t           final_resp_cap
);

/* ---- 4-Mode Streaming + Real KIND_CREDIT Flow Control ---- */
typedef enum rffi_stream_mode_t {
    RFFI_STREAM_SERVER = 1u,
    RFFI_STREAM_CLIENT = 2u,
    RFFI_STREAM_BIDI   = 3u
} rffi_stream_mode_t;

typedef struct rffi_stream_ctx_t rffi_stream_ctx_t;

/* Server-side helpers invoked inside rffi_stream_handler_fn:
 * - rffi_stream_emit blocks when credit-controlled & credits == 0, resumes on KIND_CREDIT, returns 0 on CANCEL.
 * - rffi_stream_recv blocks for next client KIND_ITEM; returns 1 on item, 0 on client KIND_END, -1 on CANCEL.
 * - rffi_stream_answer sends single KIND_ANSWER for RFFI_STREAM_CLIENT handlers. */
int32_t rffi_stream_emit(rffi_stream_ctx_t* ctx, const uint8_t* data, uint32_t len, uint8_t flags);
int32_t rffi_stream_recv(rffi_stream_ctx_t* ctx, uint8_t** out_data, uint32_t* out_len);
void    rffi_stream_free_buf(uint8_t* ptr);
int32_t rffi_stream_answer(rffi_stream_ctx_t* ctx, uint32_t status, const uint8_t* data, uint32_t len);

typedef uint32_t (*rffi_stream_handler_fn)(
    void*              user_ctx,
    rffi_slice_t       open_req,
    rffi_stream_ctx_t* stream
);

uint32_t rffi_register_stream_handler(
    uint64_t               rt_handle,
    uint32_t               op_id,
    uint32_t               mode,
    rffi_stream_handler_fn fn,
    void*                  user_ctx
);

/* Client-side streaming callbacks */
typedef int32_t (*rffi_on_item_fn)(void* user_ctx, const uint8_t* data, uint32_t len, uint8_t flags);

int32_t rffi_net_server_stream(
    rffi_net_client_t* cli,
    uint32_t           op_id,
    const uint8_t*     req_ptr,
    uint32_t           req_len,
    uint32_t           initial_credits,
    rffi_on_item_fn    on_item,
    void*              user_ctx
);

int32_t rffi_net_client_stream(
    rffi_net_client_t*     cli,
    uint32_t               op_id,
    const uint8_t* const*  items_ptr,
    const uint32_t*        items_len,
    uint32_t               item_count,
    uint8_t*               resp_ptr,
    uint32_t               resp_cap
);

int32_t rffi_net_bidi_stream(
    rffi_net_client_t*     cli,
    uint32_t               op_id,
    const uint8_t* const*  items_ptr,
    const uint32_t*        items_len,
    uint32_t               item_count,
    uint32_t               initial_credits,
    rffi_on_item_fn        on_item,
    void*                  user_ctx
);

#ifdef __cplusplus
}
#endif
