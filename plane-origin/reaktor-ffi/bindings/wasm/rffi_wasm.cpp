#include <reaktor/ffi/RffiAbi.h>
#include "rffi/RffiStructVerify.hpp"
#include <emscripten/emscripten.h>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>

static uint64_t g_wasm_rt = 0;

extern "C" {

EMSCRIPTEN_KEEPALIVE
int32_t rffi_wasm_init(void) {
    g_wasm_rt = rffi_runtime_create();
    if (!g_wasm_rt) return -1;
    return static_cast<int32_t>(rffi_register_builtin_ops(g_wasm_rt));
}

EMSCRIPTEN_KEEPALIVE
int32_t rffi_wasm_call(uint32_t op_id, const uint8_t* req_ptr, uint32_t req_len, uint8_t* resp_ptr, uint32_t resp_cap) {
    return rffi_call_sync_len(g_wasm_rt, op_id, req_ptr, req_len, resp_ptr, resp_cap);
}

EMSCRIPTEN_KEEPALIVE
int32_t rffi_wasm_batch(
    uint32_t op_id,
    uint32_t count,
    uint32_t req_stride,
    const uint8_t* req_slab,
    uint32_t resp_stride,
    uint8_t* resp_slab
) {
    if (count > 256u) return -1;
    rffi_batch_item_t items[256];
    for (uint32_t i = 0; i < count; ++i) {
        items[i].op_id = op_id;
        items[i].req_off = i * req_stride;
        items[i].req_len = req_stride;
        items[i].resp_off = 0u;
        items[i].resp_len = 0u;
        items[i].status = RFFI_OK;
    }
    const uint32_t rc = rffi_batch_call(
        g_wasm_rt, items, count, req_slab, count * req_stride, resp_slab, count * resp_stride);
    if (rc != RFFI_OK) return -static_cast<int32_t>(rc);
    int32_t ok = 0;
    for (uint32_t i = 0; i < count; ++i) {
        if (items[i].status == RFFI_OK) ++ok;
    }
    return ok;
}

EMSCRIPTEN_KEEPALIVE
int32_t rffi_wasm_json_reduce(const uint8_t* req_ptr, uint32_t req_len, uint8_t* resp_ptr, uint32_t resp_cap) {
    uint64_t sum = 0, cur = 0;
    bool inNum = false;
    for (uint32_t i = 0; i < req_len; ++i) {
        const uint8_t c = req_ptr[i];
        if (c >= '0' && c <= '9') {
            cur = cur * 10ull + static_cast<uint64_t>(c - '0');
            inNum = true;
        } else if (inNum) {
            sum += cur;
            cur = 0;
            inNum = false;
        }
    }
    if (inNum) sum += cur;
    return std::snprintf(reinterpret_cast<char*>(resp_ptr), resp_cap, "{\"sum\":%llu}", static_cast<unsigned long long>(sum));
}

EMSCRIPTEN_KEEPALIVE
uint8_t* rffi_wasm_alloc(uint32_t bytes) {
    return static_cast<uint8_t*>(std::calloc(1, bytes));
}

EMSCRIPTEN_KEEPALIVE
void rffi_wasm_free(uint8_t* p) {
    std::free(p);
}

}
