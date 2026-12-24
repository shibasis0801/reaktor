#ifndef RS_SHERMES_H
#define RS_SHERMES_H

#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static inline double rs_now_ns(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (double)ts.tv_sec * 1e9 + (double)ts.tv_nsec;
}

static inline void* rs_alloc(int bytes) {
  void* p = calloc(1, (size_t)bytes);
  return p;
}

static inline void rs_free(void* p) {
  free(p);
}

static inline double rs_load_f64(const void* base, int off) {
  double v;
  memcpy(&v, (const uint8_t*)base + off, 8);
  return v;
}

static inline int rs_load_i32(const void* base, int off) {
  int32_t v;
  memcpy(&v, (const uint8_t*)base + off, 4);
  return (int)v;
}

static inline uint32_t rs_load_u32(const void* base, int off) {
  uint32_t v;
  memcpy(&v, (const uint8_t*)base + off, 4);
  return v;
}

static inline int rs_load_u8(const void* base, int off) {
  return (int)((const uint8_t*)base)[off];
}

static inline void rs_store_f64(void* base, int off, double v) {
  memcpy((uint8_t*)base + off, &v, 8);
}

static inline void rs_store_i32(void* base, int off, int v) {
  int32_t x = (int32_t)v;
  memcpy((uint8_t*)base + off, &x, 4);
}

static inline void rs_store_u32(void* base, int off, uint32_t v) {
  memcpy((uint8_t*)base + off, &v, 4);
}

static inline void rs_store_u8(void* base, int off, int v) {
  ((uint8_t*)base)[off] = (uint8_t)v;
}

static inline void rs_zero(void* base, int off, int len) {
  memset((uint8_t*)base + off, 0, (size_t)len);
}

#endif
