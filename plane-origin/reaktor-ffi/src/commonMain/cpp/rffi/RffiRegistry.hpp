#pragma once

#include <reaktor/ffi/RffiAbi.h>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <mutex>
#include <unordered_map>
#include <utility>

namespace reaktor::ffi {

constexpr uint32_t kHotOpSlots   = 64u;
constexpr uint32_t kDenseOpSlots = 4096u;
constexpr uint32_t kMaxRuntimes  = 256u;
constexpr auto kCloseTimeout = std::chrono::milliseconds(250);

struct HandlerSlot {
    rffi_handler_fn fn  = nullptr;
    void*           ctx = nullptr;
    uint32_t        flags = 0;
};

struct StreamHandlerSlot {
    rffi_stream_handler_fn fn   = nullptr;
    void*                  ctx  = nullptr;
    uint32_t               mode = 0u;
};

constexpr uint64_t kClosingBit64 = 0x80000000ull;
constexpr uint64_t kActiveMask64 = kClosingBit64 - 1u;

/* High 32 bits hold the generation. The remaining bits hold closing and the pin count. */
struct alignas(128) RuntimeSlot {
    std::atomic<uint64_t> gen_state{(1ull << 32) | kClosingBit64};
    std::atomic<bool>     in_use{false};
    std::mutex            close_mu;

    /* L1-hot fast table for op_id 0..63 (fits right behind gen_state!) */
    HandlerSlot dense_hot[kHotOpSlots]{};
    HandlerSlot dense_ext[kDenseOpSlots - kHotOpSlots]{};

    /* Overflow hash table for arbitrary 32-bit FNV-1a op_ids */
    std::mutex                                handlers_mu;
    std::unordered_map<uint32_t, HandlerSlot> overflow;
    std::unordered_map<uint32_t, StreamHandlerSlot> stream_handlers;

    /* Built-in demo KV store for locality-swap tests */
    std::mutex                             kv_mu;
    std::unordered_map<uint64_t, uint64_t> kv_store;

    bool try_acquire(uint32_t expected_gen, bool single_attempt = false) noexcept;
    void release() noexcept;
    HandlerSlot lookup(uint32_t op_id) noexcept;
    HandlerSlot lookup_locked(uint32_t op_id) noexcept;
    void publish_locked(uint32_t op_id, HandlerSlot handler);
    void reset() noexcept;
};

class RuntimePin {
public:
    explicit RuntimePin(RuntimeSlot* slot = nullptr) noexcept : slot_(slot) {}
    RuntimePin(RuntimePin&& other) noexcept : slot_(std::exchange(other.slot_, nullptr)) {}
    RuntimePin(const RuntimePin&) = delete;
    ~RuntimePin() { if (slot_) slot_->release(); }
    explicit operator bool() const noexcept { return slot_ != nullptr; }
    RuntimeSlot& slot() const noexcept { return *slot_; }

private:
    RuntimeSlot* slot_;
};

struct PinnedStream {
    RuntimePin pin;
    StreamHandlerSlot handler;

    uint32_t invoke(rffi_slice_t request, rffi_stream_ctx_t* context) const noexcept;
};

class RuntimeTable {
public:
    RuntimeTable() noexcept;
    static RuntimeTable& instance() noexcept;

    uint64_t create() noexcept;
    uint32_t close(uint64_t handle) noexcept;

    uint32_t register_handler(
        uint64_t handle, uint32_t op_id, rffi_handler_fn fn, void* ctx, uint32_t flags = 0
    ) noexcept;
    uint32_t op_flags(uint64_t handle, uint32_t op_id) noexcept;
    int32_t call_leaf(uint64_t handle, uint32_t op_id, rffi_slice_t request, rffi_out_buf_t response) noexcept;
    uint32_t register_stream_handler(uint64_t handle, uint32_t op_id, uint32_t mode, rffi_stream_handler_fn fn, void* ctx) noexcept;
    PinnedStream lookup_stream_handler(uint64_t handle, uint32_t op_id) noexcept;

    uint32_t call_sync(
        uint64_t handle,
        uint32_t op_id,
        const uint8_t* req_ptr,
        uint32_t req_len,
        uint8_t* resp_ptr,
        uint32_t resp_cap,
        uint32_t* out_resp_len
    ) noexcept;

    uint32_t call_sync_with_grow(
        uint64_t handle,
        uint32_t op_id,
        const uint8_t* req_ptr,
        uint32_t req_len,
        uint8_t* resp_ptr,
        uint32_t resp_cap,
        rffi_out_grow_fn grow_fn,
        void* grow_owner,
        uint32_t* out_resp_len
    ) noexcept;

    uint32_t call_sync_grow(
        uint64_t handle,
        uint32_t op_id,
        const uint8_t* req_ptr,
        uint32_t req_len,
        uint32_t initial_cap,
        uint32_t max_cap,
        uint8_t** out_data,
        uint32_t* out_len
    ) noexcept;

    uint32_t batch_call(
        uint64_t handle,
        rffi_batch_item_t* items,
        uint32_t count,
        const uint8_t* req_slab,
        uint32_t req_slab_len,
        uint8_t* resp_slab,
        uint32_t resp_slab_cap
    ) noexcept;

    uint32_t register_builtins(uint64_t handle) noexcept;

private:
    RuntimePin pin(uint64_t handle, bool single_attempt = false) noexcept;

    RuntimeSlot slots_[kMaxRuntimes]{};
    std::mutex  alloc_mu_;
    bool        membarrier_enabled_ = false;
};

} // namespace reaktor::ffi
