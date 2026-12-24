#include "RffiRegistry.hpp"
#include "RffiStructVerify.hpp"

#include <algorithm>
#include <bit>
#include <cstdlib>
#include <cstring>
#include <thread>

namespace reaktor::ffi {

static inline uint32_t handle_index(uint64_t h) noexcept {
    return static_cast<uint32_t>(h & 0xFFFFFFFFull);
}

static inline uint32_t handle_gen(uint64_t h) noexcept {
    return static_cast<uint32_t>(h >> 32);
}

static inline uint64_t make_handle(uint32_t gen, uint32_t idx) noexcept {
    return (static_cast<uint64_t>(gen) << 32) | static_cast<uint64_t>(idx);
}

static int32_t signed_error(uint32_t status) noexcept {
    const uint32_t code = status <= INT32_MAX ? status : static_cast<uint32_t>(RFFI_ERR_REJECTED);
    return -static_cast<int32_t>(code);
}

bool RuntimeSlot::try_acquire(uint32_t expected_gen, bool single_attempt) noexcept {
    if (expected_gen == 0) return false;
    const uint64_t generation = static_cast<uint64_t>(expected_gen) << 32;
    uint64_t state = gen_state.load(std::memory_order_acquire);
    do {
        if ((state & ~kActiveMask64) != generation || (state & kActiveMask64) == kActiveMask64) return false;
        if (gen_state.compare_exchange_strong(state, state + 1u, std::memory_order_acquire)) return true;
    } while (!single_attempt);
    return false;
}

void RuntimeSlot::release() noexcept {
    gen_state.fetch_sub(1u, std::memory_order_release);
}

HandlerSlot RuntimeSlot::lookup(uint32_t op_id) noexcept {
    std::lock_guard<std::mutex> lock(handlers_mu);
    return lookup_locked(op_id);
}

HandlerSlot RuntimeSlot::lookup_locked(uint32_t op_id) noexcept {
    if (op_id < kHotOpSlots) return dense_hot[op_id];
    if (op_id < kDenseOpSlots) return dense_ext[op_id - kHotOpSlots];
    const auto it = overflow.find(op_id);
    return it == overflow.end() ? HandlerSlot{} : it->second;
}

void RuntimeSlot::publish_locked(uint32_t op_id, HandlerSlot handler) {
    if (op_id < kHotOpSlots) dense_hot[op_id] = handler;
    else if (op_id < kDenseOpSlots) dense_ext[op_id - kHotOpSlots] = handler;
    else overflow[op_id] = handler;
}

void RuntimeSlot::reset() noexcept {
    std::fill_n(dense_hot, kHotOpSlots, HandlerSlot{});
    std::fill_n(dense_ext, kDenseOpSlots - kHotOpSlots, HandlerSlot{});
    decltype(overflow){}.swap(overflow);
    decltype(stream_handlers){}.swap(stream_handlers);
    decltype(kv_store){}.swap(kv_store);
}

class DispatchFrame;
static thread_local DispatchFrame* dispatch = nullptr;

class DispatchFrame {
public:
    DispatchFrame(const RuntimeSlot& slot, bool leaf = false) noexcept
        : slot_(&slot), leaf_(leaf), previous_(std::exchange(dispatch, this)) {}
    ~DispatchFrame() { dispatch = previous_; }

    static bool is_leaf() noexcept { return dispatch && dispatch->leaf_; }

    static bool holds(const RuntimeSlot& slot) noexcept {
        for (auto frame = dispatch; frame; frame = frame->previous_) {
            if (frame->slot_ == &slot) return true;
        }
        return false;
    }

private:
    const RuntimeSlot* slot_;
    bool leaf_;
    DispatchFrame* previous_;
};

uint32_t PinnedStream::invoke(rffi_slice_t request, rffi_stream_ctx_t* context) const noexcept {
    if (DispatchFrame::is_leaf()) return RFFI_ERR_REJECTED;
    DispatchFrame frame(pin.slot());
    if (request.len > RFFI_MAX_CALL_BYTES || (request.len && !request.data)) return RFFI_ERR_INVALID_ARG;
    try {
        return handler.fn(handler.ctx, request, context);
    } catch (...) {
        return RFFI_ERR_REJECTED;
    }
}

RuntimeTable::RuntimeTable() noexcept = default;

RuntimeTable& RuntimeTable::instance() noexcept {
    static RuntimeTable tbl;
    return tbl;
}

RuntimePin RuntimeTable::pin(uint64_t handle, bool single_attempt) noexcept {
    const uint32_t index = handle_index(handle);
    if (index >= kMaxRuntimes) return RuntimePin{};
    RuntimeSlot& slot = slots_[index];
    return RuntimePin(slot.try_acquire(handle_gen(handle), single_attempt) ? &slot : nullptr);
}

uint64_t RuntimeTable::create() noexcept {
    if (DispatchFrame::is_leaf()) return 0;
    std::lock_guard<std::mutex> lock(alloc_mu_);
    for (uint32_t index = 0; index < kMaxRuntimes; ++index) {
        RuntimeSlot& slot = slots_[index];
        if (slot.in_use.load(std::memory_order_acquire)) continue;
        std::unique_lock close_lock(slot.close_mu, std::try_to_lock);
        if (!close_lock.owns_lock()) continue;
        const uint32_t gen = handle_gen(slot.gen_state.load(std::memory_order_relaxed));
        if (gen == 0) continue;
        slot.gen_state.store(static_cast<uint64_t>(gen) << 32, std::memory_order_release);
        slot.in_use.store(true, std::memory_order_release);
        return make_handle(gen, index);
    }
    return 0;
}

uint32_t RuntimeTable::close(uint64_t handle) noexcept {
    const uint32_t index = handle_index(handle);
    const uint32_t gen = handle_gen(handle);
    if (index >= kMaxRuntimes) return RFFI_ERR_INVALID_ARG;
    RuntimeSlot& slot = slots_[index];
    if (DispatchFrame::holds(slot) || DispatchFrame::is_leaf()) return RFFI_ERR_REJECTED;
    std::unique_lock close_lock(slot.close_mu, std::try_to_lock);
    if (!close_lock.owns_lock()) return RFFI_ERR_TIMEOUT;
    if (!slot.in_use.load(std::memory_order_acquire) ||
        handle_gen(slot.gen_state.load(std::memory_order_acquire)) != gen) return RFFI_ERR_CLOSED;
    const auto deadline = std::chrono::steady_clock::now() + kCloseTimeout;
    slot.gen_state.fetch_or(kClosingBit64, std::memory_order_acq_rel);

    while ((slot.gen_state.load(std::memory_order_acquire) & kActiveMask64) != 0) {
        const auto now = std::chrono::steady_clock::now();
        if (now >= deadline) return RFFI_ERR_TIMEOUT;
        std::this_thread::sleep_until(std::min(deadline, now + std::chrono::milliseconds(1)));
    }
    slot.reset();
    const uint32_t next = gen == UINT32_MAX ? 0u : gen + 1u;
    slot.gen_state.store((static_cast<uint64_t>(next) << 32) | kClosingBit64, std::memory_order_relaxed);
    slot.in_use.store(false, std::memory_order_release);
    return RFFI_OK;
}

static uint32_t op_chain_step(void*, rffi_slice_t, rffi_out_buf_t*) noexcept;

uint32_t RuntimeTable::register_handler(
    uint64_t handle, uint32_t op_id, rffi_handler_fn fn, void* ctx, uint32_t flags
) noexcept {
    if (DispatchFrame::is_leaf()) return RFFI_ERR_REJECTED;
    if (handle_index(handle) >= kMaxRuntimes || !fn || (flags & ~RFFI_OP_LEAF) != 0) return RFFI_ERR_INVALID_ARG;
    if (flags && (fn != op_chain_step || op_id < 10 || op_id > 14)) return RFFI_ERR_REJECTED;
    auto active = pin(handle);
    if (!active) return RFFI_ERR_CLOSED;
    auto& slot = active.slot();
    try {
        std::lock_guard<std::mutex> lock(slot.handlers_mu);
        slot.publish_locked(op_id, HandlerSlot{fn, ctx, flags});
    } catch (...) {
        return RFFI_ERR_UNAVAILABLE;
    }
    return RFFI_OK;
}

uint32_t RuntimeTable::register_stream_handler(
    uint64_t handle, uint32_t op_id, uint32_t mode, rffi_stream_handler_fn fn, void* ctx
) noexcept {
    if (DispatchFrame::is_leaf()) return RFFI_ERR_REJECTED;
    if (handle_index(handle) >= kMaxRuntimes || !fn) return RFFI_ERR_INVALID_ARG;
    auto active = pin(handle);
    if (!active) return RFFI_ERR_CLOSED;
    auto& slot = active.slot();
    try {
        std::lock_guard<std::mutex> lock(slot.handlers_mu);
        slot.stream_handlers[op_id] = StreamHandlerSlot{fn, ctx, mode};
    } catch (...) {
        return RFFI_ERR_UNAVAILABLE;
    }
    return RFFI_OK;
}

PinnedStream RuntimeTable::lookup_stream_handler(uint64_t handle, uint32_t op_id) noexcept {
    if (DispatchFrame::is_leaf()) return {RuntimePin{}, {}};
    auto active = pin(handle);
    if (!active) return {RuntimePin{}, {}};
    auto& slot = active.slot();
    std::lock_guard<std::mutex> lock(slot.handlers_mu);
    const auto it = slot.stream_handlers.find(op_id);
    if (it == slot.stream_handlers.end()) return {RuntimePin{}, {}};
    return {std::move(active), it->second};
}

uint32_t RuntimeTable::op_flags(uint64_t handle, uint32_t op_id) noexcept {
    if (DispatchFrame::is_leaf()) return 0;
    auto active = pin(handle);
    return active ? active.slot().lookup(op_id).flags : 0;
}

int32_t RuntimeTable::call_leaf(
    uint64_t handle, uint32_t op_id, rffi_slice_t request, rffi_out_buf_t response
) noexcept {
    if (dispatch || request.len > RFFI_MAX_LEAF_BYTES || response.cap > RFFI_MAX_LEAF_BYTES ||
        op_id < 10 || op_id > 14) return RFFI_LEAF_UNAVAILABLE;
    auto active = pin(handle, true);
    if (!active) return RFFI_LEAF_UNAVAILABLE;
    auto& slot = active.slot();
    std::unique_lock<std::mutex> lock(slot.handlers_mu, std::try_to_lock);
    if (!lock.owns_lock()) return RFFI_LEAF_UNAVAILABLE;
    const auto handler = slot.lookup_locked(op_id);
    lock.unlock();
    if (handler.fn != op_chain_step || handler.flags != RFFI_OP_LEAF) return RFFI_LEAF_UNAVAILABLE;
    if ((request.len && !request.data) || (response.cap && !response.data)) return -static_cast<int32_t>(RFFI_ERR_INVALID_ARG);
    const auto capacity = response.cap;
    DispatchFrame frame(slot, true);
    const auto status = handler.fn(handler.ctx, request, &response);
    if (status != RFFI_OK) return signed_error(status);
    if (response.len > capacity || response.cap != capacity) return -static_cast<int32_t>(RFFI_ERR_CONTRACT_DRIFT);
    return static_cast<int32_t>(response.len);
}

namespace {
// Only the allocator can change the trusted pointer and capacity. The callback sees a separate descriptor.
struct Output {
    rffi_out_buf_t owned;

    static uint8_t* reserve(rffi_out_buf_t* out, uint32_t needed) noexcept {
        if (!out || !out->owner || needed > RFFI_MAX_CALL_BYTES) return nullptr;
        auto& actual = static_cast<Output*>(out->owner)->owned;
        if (!actual.grow || actual.data != out->data || actual.cap != out->cap) return nullptr;
        auto* next = actual.grow(&actual, needed);
        if (!next || next != actual.data || actual.cap > RFFI_MAX_CALL_BYTES || actual.cap < needed) return nullptr;
        out->data = next;
        out->cap = actual.cap;
        return next;
    }

    uint32_t invoke(HandlerSlot handler, rffi_slice_t req, uint32_t* length) noexcept {
        if (length) *length = 0;
        rffi_out_buf_t view{owned.data, owned.cap, 0u, owned.grow ? reserve : nullptr, owned.grow ? this : nullptr};
        try {
            const auto status = handler.fn(handler.ctx, req, &view);
            if (status != RFFI_OK) return status;
            if (view.data != owned.data || view.cap != owned.cap || view.len > owned.cap ||
                (view.len && !owned.data)) return RFFI_ERR_CONTRACT_DRIFT;
            if (length) *length = view.len;
            return RFFI_OK;
        } catch (...) {
            return RFFI_ERR_REJECTED;
        }
    }
};
} // namespace

uint32_t RuntimeTable::call_sync_with_grow(
    uint64_t handle, uint32_t op_id, const uint8_t* req_ptr, uint32_t req_len,
    uint8_t* resp_ptr, uint32_t resp_cap, rffi_out_grow_fn grow_fn, void* grow_owner, uint32_t* out_resp_len
) noexcept {
    if (DispatchFrame::is_leaf()) return RFFI_ERR_REJECTED;
    if (out_resp_len) *out_resp_len = 0;
    if (handle_index(handle) >= kMaxRuntimes || req_len > RFFI_MAX_CALL_BYTES || resp_cap > RFFI_MAX_CALL_BYTES ||
        (req_len && !req_ptr) || (resp_cap && !resp_ptr)) {
        return RFFI_ERR_INVALID_ARG;
    }
    auto active = pin(handle);
    if (!active) return RFFI_ERR_CLOSED;
    auto& slot = active.slot();
    const HandlerSlot handler = slot.lookup(op_id);
    if (!handler.fn) return RFFI_ERR_UNKNOWN_OP;
    DispatchFrame frame(slot);
    rffi_slice_t req{req_ptr, req_len, RFFI_FLAG_NONE};
    Output out{{resp_ptr, resp_cap, 0u, grow_fn, grow_owner}};
    return out.invoke(handler, req, out_resp_len);
}

uint32_t RuntimeTable::call_sync(
    uint64_t handle, uint32_t op_id, const uint8_t* req_ptr, uint32_t req_len,
    uint8_t* resp_ptr, uint32_t resp_cap, uint32_t* out_resp_len
) noexcept {
    return call_sync_with_grow(handle, op_id, req_ptr, req_len, resp_ptr, resp_cap, nullptr, nullptr, out_resp_len);
}

namespace {

struct HeapGrowState {
    uint8_t* buf = nullptr;
    uint32_t cap = 0u;
    uint32_t max_cap = 0u;
};

uint8_t* heap_grow_cb(rffi_out_buf_t* out, uint32_t needed) noexcept {
    if (!out || !out->owner) return nullptr;
    auto* st = static_cast<HeapGrowState*>(out->owner);
    if (needed > st->max_cap) return nullptr;
    if (needed <= st->cap && st->buf) return st->buf;
    const uint64_t doubled = std::max<uint64_t>(st->cap, 64u) * 2ull;
    const uint32_t next_cap = static_cast<uint32_t>(std::min<uint64_t>(st->max_cap, std::max<uint64_t>(needed, doubled)));
    uint8_t* next = static_cast<uint8_t*>(std::realloc(st->buf, next_cap));
    if (!next) return nullptr;
    std::memset(next + st->cap, 0, next_cap - st->cap);
    st->buf = next;
    st->cap = next_cap;
    out->data = next;
    out->cap = next_cap;
    return next;
}

} // namespace

uint32_t RuntimeTable::call_sync_grow(
    uint64_t handle, uint32_t op_id, const uint8_t* req_ptr, uint32_t req_len,
    uint32_t initial_cap, uint32_t max_cap, uint8_t** out_data, uint32_t* out_len
) noexcept {
    if (out_data) *out_data = nullptr;
    if (out_len) *out_len = 0u;
    if (!out_data || !out_len || req_len > RFFI_MAX_CALL_BYTES || max_cap > RFFI_MAX_CALL_BYTES ||
        initial_cap > RFFI_MAX_CALL_BYTES) return RFFI_ERR_INVALID_ARG;
    if (DispatchFrame::is_leaf()) return RFFI_ERR_REJECTED;
    if (handle_index(handle) >= kMaxRuntimes || (req_len && !req_ptr)) return RFFI_ERR_INVALID_ARG;

    HeapGrowState state{};
    state.max_cap = max_cap;
    const uint32_t init = std::min(initial_cap, max_cap);
    if (init > 0u) {
        state.buf = static_cast<uint8_t*>(std::calloc(1, init));
        if (!state.buf) return RFFI_ERR_UNAVAILABLE;
        state.cap = init;
    }

    uint32_t written = 0u;
    const uint32_t status = call_sync_with_grow(
        handle, op_id, req_ptr, req_len, state.buf, state.cap, heap_grow_cb, &state, &written);
    if (status != RFFI_OK) {
        std::free(state.buf);
        *out_len = written;
        return status;
    }
    if (written > state.cap) {
        std::free(state.buf);
        return RFFI_ERR_CONTRACT_DRIFT;
    }
    if (written == 0u) {
        std::free(state.buf);
        *out_data = nullptr;
        *out_len = 0u;
        return RFFI_OK;
    }
    *out_data = state.buf;
    *out_len = written;
    return RFFI_OK;
}

uint32_t RuntimeTable::batch_call(
    uint64_t handle,
    rffi_batch_item_t* items,
    uint32_t count,
    const uint8_t* req_slab,
    uint32_t req_slab_len,
    uint8_t* resp_slab,
    uint32_t resp_slab_cap
) noexcept {
    if (DispatchFrame::is_leaf()) return RFFI_ERR_REJECTED;
    if (count > RFFI_MAX_CALL_BYTES / sizeof(rffi_batch_item_t) || req_slab_len > RFFI_MAX_CALL_BYTES ||
        resp_slab_cap > RFFI_MAX_CALL_BYTES || (reinterpret_cast<uintptr_t>(items) % alignof(rffi_batch_item_t)) ||
        handle_index(handle) >= kMaxRuntimes || (!items && count) ||
        (!req_slab && req_slab_len) || (!resp_slab && resp_slab_cap)) return RFFI_ERR_INVALID_ARG;
    auto active = pin(handle);
    if (!active) return RFFI_ERR_CLOSED;
    auto& slot = active.slot();
    DispatchFrame frame(slot);

    uint32_t resp_cursor = 0u;
    for (uint32_t i = 0; i < count; ++i) {
        rffi_batch_item_t& it = items[i];
        if (__builtin_expect(static_cast<uint64_t>(it.req_off) + it.req_len > req_slab_len, 0)) {
            it.status = RFFI_ERR_INVALID_ARG;
            it.resp_off = 0u;
            it.resp_len = 0u;
            continue;
        }
        const HandlerSlot h = slot.lookup(it.op_id);
        if (__builtin_expect(!h.fn, 0)) {
            it.status = RFFI_ERR_UNKNOWN_OP;
            it.resp_off = 0u;
            it.resp_len = 0u;
            continue;
        }
        const uint64_t aligned = (static_cast<uint64_t>(resp_cursor) + 7u) & ~7ull;
        resp_cursor = static_cast<uint32_t>(std::min<uint64_t>(aligned, resp_slab_cap));
        const uint32_t rem = resp_slab_cap - resp_cursor;
        rffi_slice_t req{req_slab ? (req_slab + it.req_off) : nullptr, it.req_len, RFFI_FLAG_NONE};
        Output out{{resp_slab ? (resp_slab + resp_cursor) : nullptr, rem, 0u, nullptr, nullptr}};
        it.status = out.invoke(h, req, &it.resp_len);
        it.resp_off = it.status == RFFI_OK ? resp_cursor : 0;
        resp_cursor += it.resp_len;
    }
    return RFFI_OK;
}

/* ---- Built-in Reference Operations ---- */

static uint32_t op_echo(void*, rffi_slice_t req, rffi_out_buf_t* out) noexcept {
    if (req.len >= 64u && load_u32_le(req.data) == RFFI_STRUCT_MAGIC) {
        const uint32_t vr = verify_struct_block_fast(req.data, req.len);
        if (vr != RFFI_OK) return vr;
    }
    if (req.len > out->cap && !rffi_out_buf_reserve(out, req.len)) {
        out->len = req.len;
        return RFFI_ERR_BUFFER_TOO_SMALL;
    }
    if (req.len > 0 && req.data && out->data) {
        std::memmove(out->data, req.data, req.len);
    }
    out->len = req.len;
    return RFFI_OK;
}

static uint32_t op_struct_reduce(void*, rffi_slice_t req, rffi_out_buf_t* out) noexcept {
    const uint32_t vr = verify_struct_block_fast(req.data, req.len);
    if (__builtin_expect(vr != RFFI_OK, 0)) return vr;
    if (load_u32_le(req.data) != RFFI_STRUCT_MAGIC) return RFFI_ERR_BAD_STRUCT_BLOCK;
    const uint32_t heap_off = load_u32_le(req.data + 24);
    const uint32_t total = load_u32_le(req.data + 12);
    uint64_t acc = 0;
    const uint8_t* p = req.data + heap_off;
    const uint32_t words = (total - heap_off) >> 3;
    for (uint32_t i = 0; i < words; ++i) {
        acc += load_u64_le(p + (i << 3));
    }
    uint8_t payload[8];
    store_u64_le(payload, acc);
    if (out->cap < 72u && !rffi_out_buf_reserve(out, 72u)) {
        out->len = 72u;
        return RFFI_ERR_BUFFER_TOO_SMALL;
    }
    const uint32_t written = write_minimal_struct_block(out->data, out->cap, 0x5253545200000002ull, payload, 8u);
    if (__builtin_expect(written == 0u, 0)) {
        out->len = 72u;
        return RFFI_ERR_BUFFER_TOO_SMALL;
    }
    out->len = written;
    return RFFI_OK;
}

/* Op 5: True O(1) Zero-Copy In-Place Struct Verify & Header/Tail Sample (0 payload bytes copied!) */
static uint32_t op_verify_in_place(void*, rffi_slice_t req, rffi_out_buf_t* out) noexcept {
    const uint32_t vr = verify_struct_block_fast(req.data, req.len);
    if (__builtin_expect(vr != RFFI_OK, 0)) return vr;
    const uint32_t total = struct_block_total_bytes(req.data, req.len);
    const uint64_t head_w = (total >= 72u) ? load_u64_le(req.data + 64u) : 0ull;
    const uint64_t tail_w = (total >= 72u) ? load_u64_le(req.data + total - 8u) : 0ull;
    uint8_t summary[8];
    store_u64_le(summary, static_cast<uint64_t>(total) ^ head_w ^ tail_w);
    if (out->cap < 72u && !rffi_out_buf_reserve(out, 72u)) {
        out->len = 72u;
        return RFFI_ERR_BUFFER_TOO_SMALL;
    }
    const uint32_t written = write_minimal_struct_block(out->data, out->cap, 0x5253545200000005ull, summary, 8u);
    if (written == 0u) { out->len = 72u; return RFFI_ERR_BUFFER_TOO_SMALL; }
    out->len = written;
    return RFFI_OK;
}

static uint32_t op_kv_put(void* ctx, rffi_slice_t req, rffi_out_buf_t* out) noexcept {
    auto* slot = static_cast<RuntimeSlot*>(ctx);
    const uint8_t* body = req.data;
    uint32_t body_len = req.len;
    if (req.len >= 80u && load_u32_le(req.data) == RFFI_STRUCT_MAGIC) {
        if (verify_struct_block_fast(req.data, req.len) != RFFI_OK) return RFFI_ERR_BAD_STRUCT_BLOCK;
        const uint32_t ho = load_u32_le(req.data + 24);
        body = req.data + ho;
        body_len = struct_block_total_bytes(req.data, req.len) - ho;
    }
    if (!body || body_len < 16u) return RFFI_ERR_INVALID_ARG;
    if (out->cap < 8u && !rffi_out_buf_reserve(out, 8u)) {
        out->len = 8u;
        return RFFI_ERR_BUFFER_TOO_SMALL;
    }
    const uint64_t k = load_u64_le(body);
    const uint64_t v = load_u64_le(body + 8);
    {
        std::lock_guard<std::mutex> lk(slot->kv_mu);
        try { slot->kv_store[k] = v; } catch (...) { return RFFI_ERR_UNAVAILABLE; }
    }
    store_u64_le(out->data, v);
    out->len = 8u;
    return RFFI_OK;
}

static uint32_t op_kv_get(void* ctx, rffi_slice_t req, rffi_out_buf_t* out) noexcept {
    auto* slot = static_cast<RuntimeSlot*>(ctx);
    const uint8_t* body = req.data;
    uint32_t body_len = req.len;
    if (req.len >= 72u && load_u32_le(req.data) == RFFI_STRUCT_MAGIC) {
        if (verify_struct_block_fast(req.data, req.len) != RFFI_OK) return RFFI_ERR_BAD_STRUCT_BLOCK;
        const uint32_t ho = load_u32_le(req.data + 24);
        body = req.data + ho;
        body_len = struct_block_total_bytes(req.data, req.len) - ho;
    }
    if (!body || body_len < 8u) return RFFI_ERR_INVALID_ARG;
    const uint64_t k = load_u64_le(body);
    uint64_t v = 0;
    {
        std::lock_guard<std::mutex> lk(slot->kv_mu);
        auto it = slot->kv_store.find(k);
        if (it == slot->kv_store.end()) return RFFI_ERR_REJECTED;
        v = it->second;
    }
    if (out->cap < 8u && !rffi_out_buf_reserve(out, 8u)) {
        out->len = 8u;
        return RFFI_ERR_BUFFER_TOO_SMALL;
    }
    store_u64_le(out->data, v);
    out->len = 8u;
    return RFFI_OK;
}

static uint32_t op_chain_step(void* ctx, rffi_slice_t req, rffi_out_buf_t* out) noexcept {
    if (!req.data || req.len < 8u) return RFFI_ERR_INVALID_ARG;
    if (out->cap < 8u && !rffi_out_buf_reserve(out, 8u)) {
        out->len = 8u;
        return RFFI_ERR_BUFFER_TOO_SMALL;
    }
    const uintptr_t step = reinterpret_cast<uintptr_t>(ctx);
    const uint64_t x = load_u64_le(req.data);
    uint64_t y = x;
    switch (step) {
        case 10: y = x * 31ull + 7ull; break;
        case 11: y = x ^ 0x9E3779B97F4A7C15ull; break;
        case 12: y = x * 131ull + 17ull; break;
        case 13: y = (x >> 3) + 1024ull; break;
        case 14: y = x ^ 0xA5A5A5A55A5A5A5Aull; break;
        default: y = x + 1ull; break;
    }
    store_u64_le(out->data, y);
    out->len = 8u;
    return RFFI_OK;
}

uint32_t RuntimeTable::register_builtins(uint64_t handle) noexcept {
    const uint32_t idx = handle_index(handle);
    if (idx >= kMaxRuntimes) return RFFI_ERR_INVALID_ARG;
    RuntimeSlot* slot = &slots_[idx];
    uint32_t rc = register_handler(handle, 1u, op_echo, nullptr);
    if (rc != RFFI_OK) return rc;
    rc = register_handler(handle, 2u, op_struct_reduce, nullptr);
    if (rc != RFFI_OK) return rc;
    rc = register_handler(handle, 3u, op_kv_put, slot);
    if (rc != RFFI_OK) return rc;
    rc = register_handler(handle, 4u, op_kv_get, slot);
    if (rc != RFFI_OK) return rc;
    rc = register_handler(handle, 5u, op_verify_in_place, nullptr);
    if (rc != RFFI_OK) return rc;
    for (uintptr_t s = 10; s <= 14; ++s) {
        rc = register_handler(handle, static_cast<uint32_t>(s), op_chain_step, reinterpret_cast<void*>(s), RFFI_OP_LEAF);
        if (rc != RFFI_OK) return rc;
    }
    return RFFI_OK;
}

} // namespace reaktor::ffi

static_assert(std::endian::native == std::endian::little);
static_assert(offsetof(rffi_slice_t, len) == sizeof(void*) && offsetof(rffi_slice_t, flags) == sizeof(void*) + 4);
static_assert(offsetof(rffi_out_buf_t, cap) == sizeof(void*) && offsetof(rffi_out_buf_t, len) == sizeof(void*) + 4);
static_assert(offsetof(rffi_out_buf_t, grow) == sizeof(void*) + 8 && offsetof(rffi_out_buf_t, owner) == 2 * sizeof(void*) + 8);
static_assert(sizeof(rffi_batch_item_t) == 24 && offsetof(rffi_batch_item_t, status) == 20);

extern "C" {

uint32_t rffi_abi_identity(uint32_t word) {
    constexpr uint32_t identity[] = {
        0xdb2599ccu, 0xdafe2fb8u, 0xd5395038u, 0x9801c3fbu,
        0xe17878f4u, 0x334155eau, 0x237be4e2u, 0x35f67659u,
        RFFI_ABI_VERSION,
        sizeof(void*) | (sizeof(rffi_slice_t) << 8) | (sizeof(rffi_out_buf_t) << 16) | (sizeof(rffi_batch_item_t) << 24)
    };
    return word < 10 ? identity[word] : 0;
}


uint8_t* rffi_out_buf_reserve(rffi_out_buf_t* out, uint32_t needed) {
    if (!out || needed > RFFI_MAX_CALL_BYTES || out->cap > RFFI_MAX_CALL_BYTES) return nullptr;
    if (needed <= out->cap) return out->data;
    if (!out->grow) return nullptr;
    uint8_t* grown = out->grow(out, needed);
    if (!grown || grown != out->data || out->cap < needed || out->cap > RFFI_MAX_CALL_BYTES) return nullptr;
    return grown;
}

uint32_t rffi_fnv1a32(const char* str, uint32_t len) {
    if (!str && len) return 0u;
    uint32_t hash = 0x811c9dc5u;
    for (uint32_t i = 0; i < len; ++i) {
        hash ^= static_cast<uint8_t>(str[i]);
        hash *= 0x01000193u;
    }
    return hash;
}

uint32_t rffi_verify_struct_block(const uint8_t* data, uint32_t len) {
    return reaktor::ffi::verify_struct_block_fast(data, len);
}

uint64_t rffi_runtime_create(void) {
    return reaktor::ffi::RuntimeTable::instance().create();
}

uint32_t rffi_runtime_close(uint64_t rt_handle) {
    return reaktor::ffi::RuntimeTable::instance().close(rt_handle);
}

uint32_t rffi_register_handler(uint64_t rt_handle, uint32_t op_id, rffi_handler_fn fn, void* user_ctx) {
    return reaktor::ffi::RuntimeTable::instance().register_handler(rt_handle, op_id, fn, user_ctx);
}

uint32_t rffi_register_stream_handler(
    uint64_t rt_handle, uint32_t op_id, uint32_t mode, rffi_stream_handler_fn fn, void* user_ctx
) {
    return reaktor::ffi::RuntimeTable::instance().register_stream_handler(rt_handle, op_id, mode, fn, user_ctx);
}

uint32_t rffi_register_handler_flags(
    uint64_t rt_handle, uint32_t op_id, rffi_handler_fn fn, void* user_ctx, uint32_t op_flags
) {
    return reaktor::ffi::RuntimeTable::instance().register_handler(rt_handle, op_id, fn, user_ctx, op_flags);
}

uint32_t rffi_op_flags(uint64_t rt_handle, uint32_t op_id) {
    return reaktor::ffi::RuntimeTable::instance().op_flags(rt_handle, op_id);
}

int32_t rffi_call_leaf_sync_len(
    uint64_t rt_handle, uint32_t op_id, const uint8_t* req_ptr, uint32_t req_len,
    uint8_t* resp_ptr, uint32_t resp_cap
) {
    return reaktor::ffi::RuntimeTable::instance().call_leaf(
        rt_handle, op_id, {req_ptr, req_len, RFFI_FLAG_NONE}, {resp_ptr, resp_cap, 0u, nullptr, nullptr});
}

uint32_t rffi_call_sync(
    uint64_t rt_handle,
    uint32_t op_id,
    const uint8_t* req_ptr,
    uint32_t req_len,
    uint8_t* resp_ptr,
    uint32_t resp_cap,
    uint32_t* out_resp_len
) {
    return reaktor::ffi::RuntimeTable::instance().call_sync(
        rt_handle, op_id, req_ptr, req_len, resp_ptr, resp_cap, out_resp_len);
}

int32_t rffi_call_sync_len(
    uint64_t rt_handle,
    uint32_t op_id,
    const uint8_t* req_ptr,
    uint32_t req_len,
    uint8_t* resp_ptr,
    uint32_t resp_cap
) {
    uint32_t out_len = 0u;
    const uint32_t st = reaktor::ffi::RuntimeTable::instance().call_sync(
        rt_handle, op_id, req_ptr, req_len, resp_ptr, resp_cap, &out_len);
    if (__builtin_expect(st != RFFI_OK, 0)) return reaktor::ffi::signed_error(st);
    if (out_len > INT32_MAX) return -static_cast<int32_t>(RFFI_ERR_CONTRACT_DRIFT);
    return static_cast<int32_t>(out_len);
}

uint32_t rffi_call_sync_grow(
    uint64_t rt_handle,
    uint32_t op_id,
    const uint8_t* req_ptr,
    uint32_t req_len,
    uint32_t initial_cap,
    uint32_t max_cap,
    uint8_t** out_data,
    uint32_t* out_len
) {
    return reaktor::ffi::RuntimeTable::instance().call_sync_grow(
        rt_handle, op_id, req_ptr, req_len, initial_cap, max_cap, out_data, out_len);
}

void rffi_free_buf(uint8_t* ptr) {
    std::free(ptr);
}

uint32_t rffi_batch_call(
    uint64_t rt_handle,
    rffi_batch_item_t* items,
    uint32_t count,
    const uint8_t* req_slab,
    uint32_t req_slab_len,
    uint8_t* resp_slab,
    uint32_t resp_slab_cap
) {
    return reaktor::ffi::RuntimeTable::instance().batch_call(
        rt_handle, items, count, req_slab, req_slab_len, resp_slab, resp_slab_cap);
}

uint32_t rffi_register_builtin_ops(uint64_t rt_handle) {
    return reaktor::ffi::RuntimeTable::instance().register_builtins(rt_handle);
}

} // extern "C"
