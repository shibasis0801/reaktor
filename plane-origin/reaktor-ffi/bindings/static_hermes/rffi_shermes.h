#ifndef RFFI_SHERMES_H
#define RFFI_SHERMES_H

#include <reaktor/ffi/RffiAbi.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static inline double rffi_sh_now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec * 1e9 + (double)ts.tv_nsec;
}

static inline void* rffi_sh_alloc(int bytes) {
    return calloc(1, (size_t)bytes);
}

static inline void rffi_sh_free(void* p) {
    free(p);
}

/* Global handle slot to keep Static Hermes -typed calls purely 32-bit int + c_ptr */
static uint64_t g_rffi_sh_rt = 0;

static inline int rffi_sh_init(void) {
    g_rffi_sh_rt = rffi_runtime_create();
    if (!g_rffi_sh_rt) return -1;
    return (int)rffi_register_builtin_ops(g_rffi_sh_rt);
}

static inline void rffi_sh_close(void) {
    if (g_rffi_sh_rt) {
        rffi_runtime_close(g_rffi_sh_rt);
        g_rffi_sh_rt = 0;
    }
}

static inline int rffi_sh_write_rstr4(void* dst, int cap, int a, int b, int c, int d) {
    if (cap < 96) return -1;
    uint8_t* p = (uint8_t*)dst;
    memset(p, 0, 96);
    uint32_t magic = RFFI_STRUCT_MAGIC;
    uint32_t total = 96u;
    uint32_t off64 = 64u;
    uint32_t plen  = 32u;
    memcpy(p + 0, &magic, 4);
    p[4] = 4; p[6] = 64;
    memcpy(p + 12, &total, 4);
    memcpy(p + 16, &off64, 4);
    memcpy(p + 24, &off64, 4);
    memcpy(p + 32, &plen, 4);
    int64_t v0 = a, v1 = b, v2 = c, v3 = d;
    memcpy(p + 64, &v0, 8);
    memcpy(p + 72, &v1, 8);
    memcpy(p + 80, &v2, 8);
    memcpy(p + 88, &v3, 8);
    return 96;
}

static inline int rffi_sh_call_sync(int op_id, void* req, int req_len, void* resp, int resp_cap) {
    return (int)rffi_call_sync_len(g_rffi_sh_rt, (uint32_t)op_id, (const uint8_t*)req, (uint32_t)req_len,
                                   (uint8_t*)resp, (uint32_t)resp_cap);
}

static inline int rffi_sh_fill_batch(void* req_slab, int count, int a, int b, int c, int d) {
    uint8_t* base = (uint8_t*)req_slab;
    for (int i = 0; i < count; ++i) {
        rffi_sh_write_rstr4(base + i * 96, 96, a, b, c, d);
    }
    return count;
}

static inline int rffi_sh_batch_64(void* req_slab, void* resp_slab, int count) {
    rffi_batch_item_t items[64];
    int n = count > 64 ? 64 : count;
    for (int i = 0; i < n; ++i) {
        items[i].op_id = 2u;
        items[i].req_off = (uint32_t)(i * 96);
        items[i].req_len = 96u;
        items[i].resp_off = 0u;
        items[i].resp_len = 0u;
        items[i].status = 0u;
    }
    uint32_t rc = rffi_batch_call(g_rffi_sh_rt, items, (uint32_t)n,
                                  (const uint8_t*)req_slab, (uint32_t)(n * 96),
                                  (uint8_t*)resp_slab, (uint32_t)(n * 80));
    if (rc != RFFI_OK) return -1;
    int sum = 0;
    for (int i = 0; i < n; ++i) {
        int64_t v = 0;
        memcpy(&v, (const uint8_t*)resp_slab + items[i].resp_off + 64, 8);
        sum += (int)v;
    }
    return sum;
}

static inline int rffi_sh_read_i64_lo(const void* base, int off) {
    int64_t v = 0;
    memcpy(&v, (const uint8_t*)base + off, 8);
    return (int)v;
}

/* Baseline simulating legacy JSON string JSI bridge: parse JSON string, compute sum, format JSON string */
static inline int rffi_sh_json_baseline(const char* json_in, char* json_out, int out_cap) {
    int vals[4] = {0, 0, 0, 0};
    int idx = 0;
    const char* p = json_in;
    while (*p && idx < 4) {
        if (*p == ':') {
            ++p;
            while (*p == ' ') ++p;
            vals[idx++] = (int)strtol(p, (char**)&p, 10);
        } else {
            ++p;
        }
    }
    int sum = vals[0] + vals[1] + vals[2] + vals[3];
    /* Write minimal JSON output */
    int n = 0;
    const char* prefix = "{\"sum\":";
    while (prefix[n] && n < out_cap - 16) { json_out[n] = prefix[n]; ++n; }
    char num[16];
    int k = 0;
    int t = sum;
    if (t == 0) num[k++] = '0';
    else { while (t > 0) { num[k++] = (char)('0' + (t % 10)); t /= 10; } }
    while (k > 0) json_out[n++] = num[--k];
    json_out[n++] = '}';
    json_out[n] = '\0';
    return sum;
}

#endif
