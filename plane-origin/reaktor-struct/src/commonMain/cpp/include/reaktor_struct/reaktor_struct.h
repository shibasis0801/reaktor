#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct rs_block rs_block;

typedef struct rs_view {
    const uint8_t* base;
    uint64_t length;
    uint64_t generation;
} rs_view;

typedef struct rs_limits {
    uint64_t max_bytes;
    uint32_t max_shapes;
    uint32_t max_depth;
} rs_limits;

typedef struct rs_error {
    int32_t code;
    uint64_t byte_offset;
    char field_name[128];
    char message[256];
} rs_error;

typedef int32_t rs_status;

rs_limits rs_default_limits(void);

rs_status rs_open(const uint8_t* bytes, uint64_t length, const rs_limits* limits,
                  rs_block** out_frozen, rs_error* out_error);
rs_status rs_new(uint64_t capacity, rs_block** out_local);
rs_status rs_freeze(rs_block** local_io, rs_block** out_frozen);
void      rs_retain(rs_block* block);
void      rs_release(rs_block* block);

rs_status rs_borrow(rs_block* block, rs_view* out_view);
void      rs_return(rs_block* block, const rs_view* view);

rs_status rs_verify_bytes(const uint8_t* bytes, uint64_t length,
                          const rs_limits* limits, rs_error* out_error);
rs_status rs_verify_utf8(const uint8_t* bytes, uint64_t length, uint64_t* out_bad_offset);

double   rs_sum_f64_i32_strided(const uint8_t* rows_base, uint32_t count, uint32_t stride,
                                uint32_t f64_off, uint32_t i32_off);
uint64_t rs_count_filter_u8_i32(const uint8_t* rows_base, uint32_t count, uint32_t stride,
                                uint32_t u8_off, uint32_t i32_off, int32_t gt_threshold);
uint32_t rs_filter_indices_u8_i32(const uint8_t* rows_base, uint32_t count, uint32_t stride,
                                  uint32_t u8_off, uint32_t i32_off, int32_t gt_threshold,
                                  uint32_t* out_indices);
uint64_t rs_count_str16_eq(const uint8_t* rows_base, uint32_t count, uint32_t stride,
                           uint32_t str_off, uint64_t k0, uint64_t k1);
double   rs_sum_f64_contiguous(const double* data, uint32_t count);

#ifdef __cplusplus
}
#endif
