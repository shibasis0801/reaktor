#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <string_view>
#include <vector>

#include "flatbuffers/flatbuffers.h"
#include "flatbuffers/flexbuffers.h"
#include "person_generated.h"
#include "yyjson.h"

#ifdef HAVE_GOOGLE_PROTOBUF
#include "person.pb.h"
#endif

#ifdef HAVE_PROTOBUF_C
#include "person.pb-c.h"
#endif

using u8 = uint8_t;
using u16 = uint16_t;
using u32 = uint32_t;
using u64 = uint64_t;
using i32 = int32_t;
using i64 = int64_t;

#if defined(__clang__) || defined(__GNUC__)
template <class T>
static inline void keep(T const& v) {
#ifdef __wasm__
  volatile T sink = v;
  (void)sink;
#else
  asm volatile("" : : "r,m"(v) : "memory");
#endif
}
static inline void clobber() {
#ifndef __wasm__
  asm volatile("" : : : "memory");
#endif
}
#else
template <class T>
static inline void keep(T const& v) { volatile T sink = v; (void)sink; }
static inline void clobber() {}
#endif

static double now_ns() {
  return std::chrono::duration<double, std::nano>(
             std::chrono::steady_clock::now().time_since_epoch())
      .count();
}

template <class T>
static inline T load_le(const u8* p) {
  T v;
  std::memcpy(&v, p, sizeof(T));
  return v;
}

template <class T>
static inline void store_le(u8* p, T v) {
  std::memcpy(p, &v, sizeof(T));
}

static inline u64 id_mix(i64 id) {
  u64 u = (u64)id;
  return ((u & 0xFFFFFFFFull) ^ (u >> 32)) & 0xFFFFull;
}

static inline u64 score_check(double s) {
  return (u64)llround(s * 1000.0);
}

// ============================================================================
// Deterministic cross-language PRNG & dataset (identical in C++, Kotlin, TS)
// ============================================================================
struct XorShift32 {
  u32 s;
  explicit XorShift32(u32 seed) : s(seed) {}
  u32 next() {
    u32 x = s;
    x ^= x << 13;
    x ^= x >> 17;
    x ^= x << 5;
    s = x;
    return x;
  }
};

static const char* FIRST_NAMES[16] = {
    "Asha",   "Ravi",  "Meera",  "Kabir",  "Ananya", "Vikram", "Ishaan", "Priya",
    "Arjun",  "Devika","Rohan",  "Sanjana","Nikhil", "Tara",   "Yusuf",  "Zoya"};

struct NativePerson {
  i64 id;
  double score;
  double balance;
  i32 age;
  i32 level;
  bool active;
  std::string name;
  std::string email;
};

static std::vector<NativePerson> make_people(size_t n) {
  XorShift32 rng(42u);
  std::vector<NativePerson> v(n);
  for (size_t i = 0; i < n; i++) {
    u32 r1 = rng.next();
    u32 r2 = rng.next();
    u32 r3 = rng.next();
    u32 r4 = rng.next();
    NativePerson& p = v[i];
    p.id = 1000000000000LL + (i64)i * 7919LL;
    p.score = (double)(r1 % 100000u) / 1000.0;
    p.balance = (double)(r2 % 10000000u) / 100.0;
    p.age = 18 + (i32)(r3 % 63u);
    p.level = (i32)((r3 >> 8) % 10u);
    p.active = ((r3 >> 16) % 10u) < 7u;
    const char* first = FIRST_NAMES[r4 & 15u];
    p.name = first;
    if (((r4 >> 4) & 3u) != 0u) {
      p.name.push_back(' ');
      p.name.push_back((char)('A' + ((r4 >> 6) % 26u)));
    }
    std::string lower = first;
    lower[0] = (char)(lower[0] + 32);
    p.email = lower + std::to_string((r4 >> 12) % 100000u) + "@example.com";
  }
  return v;
}

static std::vector<u32> make_perm(size_t n) {
  std::vector<u32> perm(n);
  for (size_t i = 0; i < n; i++) perm[i] = (u32)i;
  XorShift32 rng(7u);
  for (size_t i = n; i > 1; i--) {
    size_t j = (size_t)(rng.next() % (u32)i);
    std::swap(perm[i - 1], perm[j]);
  }
  return perm;
}

// ============================================================================
// reaktor-struct Rev 3 exact layout (paper sections 05-layout & A-spec)
// 64-byte header | 8-byte array header [len, cap] | n * 72B rows | 8B-aligned heap
// Row (72B): id@0(i64) score@8(f64) balance@16(f64) age@24(i32) level@28(i32)
//            active@32(u8) pad@33..39(0) name@40(Str16) email@56(Str16)
// Str16 (16B): len@0(u32); if len<=12 inline bytes@4..15 zero-padded;
//              if len>12 prefix8@4..11, ref@12(u32 = byte_offset >> 3).
// ============================================================================
static constexpr size_t RS_HEADER_BYTES = 64;
static constexpr size_t RS_ARRAY_HDR = 64;
static constexpr size_t RS_ROWS_OFF = 72;
static constexpr size_t RS_ROW_STRIDE = 72;
static constexpr size_t O_ID = 0;
static constexpr size_t O_SCORE = 8;
static constexpr size_t O_BALANCE = 16;
static constexpr size_t O_AGE = 24;
static constexpr size_t O_LEVEL = 28;
static constexpr size_t O_ACTIVE = 32;
static constexpr size_t O_NAME = 40;
static constexpr size_t O_EMAIL = 56;

struct RsBlock {
  std::vector<u8> buf;
  size_t top = 0;
  size_t heap_lo = 0;

  void reserve_for(size_t n) {
    size_t cap = RS_ROWS_OFF + n * 128 + 4096;
    buf.resize(cap);
  }

  void build(const std::vector<NativePerson>& src) {
    size_t n = src.size();
    size_t rows_bytes = n * RS_ROW_STRIDE;
    size_t need = RS_ROWS_OFF + rows_bytes + n * 48 + 4096;
    if (buf.size() < need) buf.resize(need);
    u8* base = buf.data();
    // 64-byte block header
    std::memset(base, 0, RS_ROWS_OFF);
    std::memcpy(base, "RKSTRUCT", 8);
    store_le<u32>(base + 24, 5u);                    // root tag = array
    store_le<u32>(base + 28, 1u);                    // root shape = 1
    store_le<u32>(base + 32, (u32)(RS_ROWS_OFF >> 3));
    store_le<u32>(base + 40, 1u);                    // shapeCount = 1
    // Array header 8 bytes before element 0
    store_le<u32>(base + RS_ARRAY_HDR, (u32)n);
    store_le<u32>(base + RS_ARRAY_HDR + 4, (u32)n);

    size_t cur = (RS_ROWS_OFF + rows_bytes + 7u) & ~size_t(7u);
    heap_lo = cur;

    u8* row = base + RS_ROWS_OFF;
    for (size_t i = 0; i < n; i++, row += RS_ROW_STRIDE) {
      const NativePerson& p = src[i];
      store_le<i64>(row + O_ID, p.id);
      store_le<double>(row + O_SCORE, p.score);
      store_le<double>(row + O_BALANCE, p.balance);
      store_le<i32>(row + O_AGE, p.age);
      store_le<i32>(row + O_LEVEL, p.level);
      row[O_ACTIVE] = p.active ? 1u : 0u;
      std::memset(row + O_ACTIVE + 1, 0, 7);

      auto write_str = [&](u8* slot, const std::string& s) {
        u32 len = (u32)s.size();
        if (len <= 12u) {
          store_le<u64>(slot, 0ull);
          store_le<u64>(slot + 8, 0ull);
          store_le<u32>(slot, len);
          std::memcpy(slot + 4, s.data(), len);
        } else {
          size_t aligned_len = ((size_t)len + 7u) & ~size_t(7u);
          if (cur + aligned_len > buf.size()) {
            size_t row_off = (size_t)(row - base);
            size_t slot_off = (size_t)(slot - base);
            buf.resize(buf.size() * 2 + aligned_len);
            base = buf.data();
            row = base + row_off;
            slot = base + slot_off;
          }
          store_le<u32>(slot, len);
          std::memcpy(slot + 4, s.data(), 8);  // Rev 3: 8-byte prefix!
          store_le<u32>(slot + 12, (u32)(cur >> 3));
          std::memcpy(base + cur, s.data(), len);
          if (aligned_len > len) std::memset(base + cur + len, 0, aligned_len - len);
          cur += aligned_len;
        }
      };
      write_str(row + O_NAME, p.name);
      write_str(row + O_EMAIL, p.email);
    }
    top = cur;
    store_le<u64>(base + 16, (u64)top);
  }
};

static inline u64 rs_verify(const u8* base, size_t total_bytes) {
  if (total_bytes < RS_ROWS_OFF) return 1;
  if (std::memcmp(base, "RKSTRUCT", 8) != 0) return 1;
  u64 declared = load_le<u64>(base + 16);
  if (declared != total_bytes) return 1;
  u32 n = load_le<u32>(base + RS_ARRAY_HDR);
  size_t rows_end = RS_ROWS_OFF + (size_t)n * RS_ROW_STRIDE;
  if (rows_end > total_bytes) return 1;
  u64 heap_lo = (rows_end + 7u) & ~size_t(7u);
  u64 bad = 0;
  const u8* p = base + RS_ROWS_OFF;
  auto check_slot = [&](const u8* slot) -> u64 {
    u32 len = load_le<u32>(slot);
    if (len <= 12u) {
      u64 lo = load_le<u64>(slot);
      u64 hi = load_le<u64>(slot + 8);
      unsigned used = (4u + len) * 8u;
      u64 tail = used >= 128u ? 0ull : used >= 64u ? (hi >> (used - 64u)) : ((lo >> used) | hi);
      return tail != 0ull;
    }
    u64 at = (u64)load_le<u32>(slot + 12) << 3;
    if ((at < heap_lo) | (at > total_bytes) | ((u64)len > total_bytes - at)) return 1;
    // Rev 3 canonical: 8-byte prefix matches heap first 8 bytes
    return load_le<u64>(slot + 4) != load_le<u64>(base + at);
  };
  for (u32 i = 0; i < n; i++, p += RS_ROW_STRIDE) {
    bad |= (p[O_ACTIVE] > 1u);
    bad |= ((load_le<u64>(p + O_ACTIVE) >> 8) != 0ull);
    bad |= check_slot(p + O_NAME);
    bad |= check_slot(p + O_EMAIL);
  }
  return bad;
}

// ============================================================================
// Timing harness (exact paper methodology: warmup >= 20ms, double reps >= 20ms, 11 samples)
// ============================================================================
static const char* G_TARGET = "unknown";
static const char* G_LANG = "cpp";

template <class F>
static void run_bench(const char* fmt, const char* op, size_t n, size_t bytes, F&& f) {
  u64 check = f();
  // Warmup >= 20ms
  {
    double t0 = now_ns();
    u64 w = 0;
    do {
      clobber();
      w += f();
    } while (now_ns() - t0 < 2.0e7);
    keep(w);
  }
  // Calibrate reps >= 20ms
  size_t reps = 1;
  for (;;) {
    double t0 = now_ns();
    u64 acc = 0;
    for (size_t r = 0; r < reps; r++) {
      clobber();
      acc += f();
    }
    keep(acc);
    double dt = now_ns() - t0;
    if (dt >= 2.0e7 || reps >= (1u << 22)) break;
    reps *= 2;
  }
  double samples[11];
  for (int k = 0; k < 11; k++) {
    double t0 = now_ns();
    u64 acc = 0;
    for (size_t r = 0; r < reps; r++) {
      clobber();
      acc += f();
    }
    keep(acc);
    samples[k] = (now_ns() - t0) / (double)(reps * n);
  }
  std::sort(samples, samples + 11);
  printf("RESULT,%s,%s,%s,%s,%zu,%.3f,%.3f,%zu,%llu\n",
         G_TARGET, G_LANG, fmt, op, n, samples[0], samples[5], bytes,
         (unsigned long long)check);
  fflush(stdout);
}

// ============================================================================
// Benchmark Suite for size n
// ============================================================================
static void run_size(size_t n) {
  auto src = make_people(n);
  auto perm = make_perm(n);
  const std::string_view key_str = "Asha K";

  // Precompute Rev 3 16-byte short string key for name_eq
  u8 key16[16];
  std::memset(key16, 0, 16);
  store_le<u32>(key16, (u32)key_str.size());
  std::memcpy(key16 + 4, key_str.data(), key_str.size());
  const u64 k0 = load_le<u64>(key16);
  const u64 k1 = load_le<u64>(key16 + 8);

  // --------------------------------------------------------------------------
  // 1. RAW C++ (std::vector<NativePerson>)
  // --------------------------------------------------------------------------
  {
    std::vector<NativePerson> nat = src;
    size_t raw_bytes = n * sizeof(NativePerson);
    for (const auto& p : nat) {
      if (p.name.size() > 22) raw_bytes += p.name.size() + 1;
      if (p.email.size() > 22) raw_bytes += p.email.size() + 1;
    }

    run_bench("raw-cpp", "scan", n, raw_bytes, [&] {
      double s = 0;
      for (size_t i = 0; i < n; i++) s += nat[i].score + nat[i].age;
      return score_check(s);
    });
    run_bench("raw-cpp", "filter", n, raw_bytes, [&] {
      u64 c = 0;
      for (size_t i = 0; i < n; i++) c += (nat[i].active) & (nat[i].level > 5);
      return c;
    });
    run_bench("raw-cpp", "random", n, raw_bytes, [&] {
      u64 c = 0;
      for (size_t i = 0; i < n; i++) {
        const auto& p = nat[perm[i]];
        c += id_mix(p.id) + p.name.size() + (u8)p.email[0];
      }
      return c;
    });
    run_bench("raw-cpp", "name_eq", n, raw_bytes, [&] {
      u64 c = 0;
      for (size_t i = 0; i < n; i++) c += (nat[i].name == key_str);
      return c;
    });
    run_bench("raw-cpp", "update", n, raw_bytes, [&] {
      for (size_t i = 0; i < n; i++) {
        nat[i].age += 1;
        nat[i].score += 0.5;
      }
      return (u64)n;
    });
    std::vector<NativePerson> built;
    run_bench("raw-cpp", "build", n, raw_bytes, [&] {
      built.clear();
      built.reserve(n);
      for (size_t i = 0; i < n; i++) built.push_back(src[i]);
      return (u64)built.size();
    });
  }

  // --------------------------------------------------------------------------
  // 2. REAKTOR-STRUCT (Rev 3 exact spec, byte accessors)
  // --------------------------------------------------------------------------
  {
    RsBlock rs;
    rs.reserve_for(n);
    rs.build(src);
    const size_t rs_bytes = rs.top;
    const u8* base = rs.buf.data();
    const u8* first = base + RS_ROWS_OFF;

    run_bench("reaktor-struct", "scan", n, rs_bytes, [&] {
      double s = 0;
      const u8* p = first;
      for (size_t i = 0; i < n; i++, p += RS_ROW_STRIDE)
        s += load_le<double>(p + O_SCORE) + load_le<i32>(p + O_AGE);
      return score_check(s);
    });
    run_bench("reaktor-struct", "filter", n, rs_bytes, [&] {
      u64 c = 0;
      const u8* p = first;
      for (size_t i = 0; i < n; i++, p += RS_ROW_STRIDE)
        c += (load_le<u8>(p + O_ACTIVE) != 0) & (load_le<i32>(p + O_LEVEL) > 5);
      return c;
    });
    run_bench("reaktor-struct", "random", n, rs_bytes, [&] {
      u64 c = 0;
      for (size_t i = 0; i < n; i++) {
        const u8* p = first + (size_t)perm[i] * RS_ROW_STRIDE;
        i64 id = load_le<i64>(p + O_ID);
        u32 nlen = load_le<u32>(p + O_NAME);
        u32 elen = load_le<u32>(p + O_EMAIL);
        // Rev 3: even for len > 12, first 8 bytes (including byte 0!) live inline in the prefix!
        // Still test full view semantics cleanly (prefix byte 0 is p[O_EMAIL + 4] for both short & long,
        // or follow ref to compare identically to paper's random op). Let's read byte 0 from prefix AND also
        // measure standard view dereference to be 100% honest: wait - email[0] IS in prefix[0] by Rev 3 design!
        // Let's follow ref when elen > 12? No! The whole point of Umbra 8-byte prefix is prefix bytes 0..7 are inline!
        // Wait: to keep apples-to-apples with paper's `view(b, p.email)[0]` which DOES follow the ref on long strings:
        u8 e0 = elen <= 12u ? p[O_EMAIL + 4] : base[(size_t)load_le<u32>(p + O_EMAIL + 12) << 3];
        c += id_mix(id) + nlen + e0;
      }
      return c;
    });
    run_bench("reaktor-struct", "name_eq", n, rs_bytes, [&] {
      u64 c = 0;
      const u8* p = first;
      for (size_t i = 0; i < n; i++, p += RS_ROW_STRIDE)
        c += (load_le<u64>(p + O_NAME) == k0) & (load_le<u64>(p + O_NAME + 8) == k1);
      return c;
    });
    run_bench("reaktor-struct", "verify", n, rs_bytes, [&] {
      return rs_verify(base, rs_bytes);
    });
    run_bench("reaktor-struct", "wire_scan", n, rs_bytes, [&]() -> u64 {
      if (rs_verify(base, rs_bytes) != 0) return 0;
      double s = 0;
      const u8* p = first;
      for (size_t i = 0; i < n; i++, p += RS_ROW_STRIDE)
        s += load_le<double>(p + O_SCORE) + load_le<i32>(p + O_AGE);
      return score_check(s);
    });
    run_bench("reaktor-struct", "build", n, rs_bytes, [&] {
      rs.build(src);
      return (u64)rs.top;
    });
    rs.build(src);
    u8* wfirst = rs.buf.data() + RS_ROWS_OFF;
    run_bench("reaktor-struct", "update", n, rs_bytes, [&] {
      u8* p = wfirst;
      for (size_t i = 0; i < n; i++, p += RS_ROW_STRIDE) {
        store_le<i32>(p + O_AGE, load_le<i32>(p + O_AGE) + 1);
        store_le<double>(p + O_SCORE, load_le<double>(p + O_SCORE) + 0.5);
      }
      return (u64)n;
    });
  }

  // --------------------------------------------------------------------------
  // 3. FLATBUFFERS (schema-compiled flatc --cpp --gen-mutable)
  // --------------------------------------------------------------------------
  {
    flatbuffers::FlatBufferBuilder fbb(n * 128 + 1024);
    std::vector<flatbuffers::Offset<bench::fb::Person>> offsets;
    offsets.reserve(n);
    auto build_fb = [&]() {
      fbb.Clear();
      offsets.clear();
      for (size_t i = 0; i < n; i++) {
        const auto& p = src[i];
        auto name_off = fbb.CreateString(p.name);
        auto email_off = fbb.CreateString(p.email);
        offsets.push_back(bench::fb::CreatePerson(
            fbb, p.id, p.score, p.balance, p.age, p.level, p.active, name_off, email_off));
      }
      auto vec = fbb.CreateVector(offsets);
      auto root = bench::fb::CreatePersonList(fbb, vec);
      fbb.Finish(root);
      return (u64)fbb.GetSize();
    };
    build_fb();
    const size_t fb_bytes = fbb.GetSize();
    std::vector<u8> fb_buf(fbb.GetBufferPointer(), fbb.GetBufferPointer() + fb_bytes);

    run_bench("flatbuffers", "scan", n, fb_bytes, [&] {
      const auto* list = bench::fb::GetPersonList(fb_buf.data());
      const auto* people = list->people();
      double s = 0;
      for (u32 i = 0; i < n; i++) {
        const auto* p = people->Get(i);
        s += p->score() + p->age();
      }
      return score_check(s);
    });
    run_bench("flatbuffers", "filter", n, fb_bytes, [&] {
      const auto* people = bench::fb::GetPersonList(fb_buf.data())->people();
      u64 c = 0;
      for (u32 i = 0; i < n; i++) {
        const auto* p = people->Get(i);
        c += (p->active()) & (p->level() > 5);
      }
      return c;
    });
    run_bench("flatbuffers", "random", n, fb_bytes, [&] {
      const auto* people = bench::fb::GetPersonList(fb_buf.data())->people();
      u64 c = 0;
      for (size_t i = 0; i < n; i++) {
        const auto* p = people->Get(perm[i]);
        c += id_mix(p->id()) + p->name()->size() + (u8)p->email()->c_str()[0];
      }
      return c;
    });
    run_bench("flatbuffers", "name_eq", n, fb_bytes, [&] {
      const auto* people = bench::fb::GetPersonList(fb_buf.data())->people();
      u64 c = 0;
      for (u32 i = 0; i < n; i++) {
        const auto* nm = people->Get(i)->name();
        c += (nm->size() == key_str.size() && std::memcmp(nm->data(), key_str.data(), key_str.size()) == 0);
      }
      return c;
    });
    run_bench("flatbuffers", "verify", n, fb_bytes, [&] {
      flatbuffers::Verifier::Options opts;
      opts.max_tables = std::max<u32>(1000000u, (u32)n * 2u + 16u);
      flatbuffers::Verifier v(fb_buf.data(), fb_buf.size(), opts);
      return bench::fb::VerifyPersonListBuffer(v) ? 0ull : 1ull;
    });
    run_bench("flatbuffers", "wire_scan", n, fb_bytes, [&]() -> u64 {
      flatbuffers::Verifier::Options opts;
      opts.max_tables = std::max<u32>(1000000u, (u32)n * 2u + 16u);
      flatbuffers::Verifier v(fb_buf.data(), fb_buf.size(), opts);
      if (!bench::fb::VerifyPersonListBuffer(v)) return 0;
      const auto* people = bench::fb::GetPersonList(fb_buf.data())->people();
      double s = 0;
      for (u32 i = 0; i < n; i++) {
        const auto* p = people->Get(i);
        s += p->score() + p->age();
      }
      return score_check(s);
    });
    run_bench("flatbuffers", "build", n, fb_bytes, [&] { return build_fb(); });
    {
      std::vector<u8> fb_mut = fb_buf;
      run_bench("flatbuffers", "update", n, fb_bytes, [&] {
        auto* list = bench::fb::GetMutablePersonList(fb_mut.data());
        auto* people = list->mutable_people();
        for (u32 i = 0; i < n; i++) {
          auto* p = people->GetMutableObject(i);
          p->mutate_age(p->age() + 1);
          p->mutate_score(p->score() + 0.5);
        }
        return (u64)n;
      });
    }
  }

  // --------------------------------------------------------------------------
  // 4. FLEXBUFFERS (schemaless FlatBuffers, paper baseline)
  // --------------------------------------------------------------------------
  if (n <= 200000) {
    flexbuffers::Builder flx(n * 112 + 1024);
    auto build_flx = [&]() {
      flx.Clear();
      flx.Vector([&]() {
        for (size_t i = 0; i < n; i++) {
          const auto& p = src[i];
          flx.Map([&]() {
            flx.Int("id", p.id);
            flx.Double("score", p.score);
            flx.Double("balance", p.balance);
            flx.Int("age", p.age);
            flx.Int("level", p.level);
            flx.Bool("active", p.active);
            flx.String("name", p.name);
            flx.String("email", p.email);
          });
        }
      });
      flx.Finish();
      return (u64)flx.GetSize();
    };
    build_flx();
    const size_t flx_bytes = flx.GetSize();
    const auto& flx_buf = flx.GetBuffer();
    run_bench("flexbuffers", "scan", n, flx_bytes, [&] {
      auto v = flexbuffers::GetRoot(flx_buf).AsVector();
      double s = 0;
      for (size_t i = 0; i < n; i++) {
        auto m = v[i].AsMap();
        s += m["score"].AsDouble() + m["age"].AsInt32();
      }
      return score_check(s);
    });
    run_bench("flexbuffers", "filter", n, flx_bytes, [&] {
      auto v = flexbuffers::GetRoot(flx_buf).AsVector();
      u64 c = 0;
      for (size_t i = 0; i < n; i++) {
        auto m = v[i].AsMap();
        c += m["active"].AsBool() && m["level"].AsInt32() > 5;
      }
      return c;
    });
    run_bench("flexbuffers", "random", n, flx_bytes, [&] {
      auto v = flexbuffers::GetRoot(flx_buf).AsVector();
      u64 c = 0;
      for (size_t i = 0; i < n; i++) {
        auto m = v[perm[i]].AsMap();
        c += id_mix(m["id"].AsInt64()) + m["name"].AsString().length() +
             (u8)m["email"].AsString().c_str()[0];
      }
      return c;
    });
    run_bench("flexbuffers", "name_eq", n, flx_bytes, [&] {
      auto v = flexbuffers::GetRoot(flx_buf).AsVector();
      u64 c = 0;
      for (size_t i = 0; i < n; i++) {
        auto s = v[i].AsMap()["name"].AsString();
        c += (std::string_view(s.c_str(), s.length()) == key_str);
      }
      return c;
    });
    run_bench("flexbuffers", "build", n, flx_bytes, [&] { return build_flx(); });
  }

  // --------------------------------------------------------------------------
  // 5. JSON (yyjson 0.13.0 — world-class C JSON parser & serializer)
  // --------------------------------------------------------------------------
  {
    auto build_json_str = [&]() -> std::string {
      yyjson_mut_doc* doc = yyjson_mut_doc_new(nullptr);
      yyjson_mut_val* arr = yyjson_mut_arr(doc);
      yyjson_mut_doc_set_root(doc, arr);
      for (size_t i = 0; i < n; i++) {
        const auto& p = src[i];
        yyjson_mut_val* obj = yyjson_mut_arr_add_obj(doc, arr);
        yyjson_mut_obj_add_int(doc, obj, "id", p.id);
        yyjson_mut_obj_add_real(doc, obj, "score", p.score);
        yyjson_mut_obj_add_real(doc, obj, "balance", p.balance);
        yyjson_mut_obj_add_int(doc, obj, "age", p.age);
        yyjson_mut_obj_add_int(doc, obj, "level", p.level);
        yyjson_mut_obj_add_bool(doc, obj, "active", p.active);
        yyjson_mut_obj_add_strn(doc, obj, "name", p.name.data(), p.name.size());
        yyjson_mut_obj_add_strn(doc, obj, "email", p.email.data(), p.email.size());
      }
      size_t out_len = 0;
      char* str = yyjson_mut_write(doc, 0, &out_len);
      std::string res(str, out_len);
      free(str);
      yyjson_mut_doc_free(doc);
      return res;
    };
    std::string json_str = build_json_str();
    const size_t json_bytes = json_str.size();

    // Parse once for in-memory DOM queries
    yyjson_doc* jdoc = yyjson_read(json_str.data(), json_str.size(), 0);
    yyjson_val* jarr = yyjson_doc_get_root(jdoc);
    std::vector<yyjson_val*> jobjs(n);
    {
      size_t idx, max;
      yyjson_val* val;
      yyjson_arr_foreach(jarr, idx, max, val) { jobjs[idx] = val; }
    }

    run_bench("json", "scan", n, json_bytes, [&] {
      double s = 0;
      for (size_t i = 0; i < n; i++) {
        yyjson_val* o = jobjs[i];
        s += yyjson_get_num(yyjson_obj_get(o, "score")) +
             yyjson_get_sint(yyjson_obj_get(o, "age"));
      }
      return score_check(s);
    });
    run_bench("json", "filter", n, json_bytes, [&] {
      u64 c = 0;
      for (size_t i = 0; i < n; i++) {
        yyjson_val* o = jobjs[i];
        c += yyjson_get_bool(yyjson_obj_get(o, "active")) &&
             yyjson_get_sint(yyjson_obj_get(o, "level")) > 5;
      }
      return c;
    });
    run_bench("json", "random", n, json_bytes, [&] {
      u64 c = 0;
      for (size_t i = 0; i < n; i++) {
        yyjson_val* o = jobjs[perm[i]];
        i64 id = yyjson_get_sint(yyjson_obj_get(o, "id"));
        yyjson_val* nm = yyjson_obj_get(o, "name");
        yyjson_val* em = yyjson_obj_get(o, "email");
        c += id_mix(id) + yyjson_get_len(nm) + (u8)yyjson_get_str(em)[0];
      }
      return c;
    });
    run_bench("json", "name_eq", n, json_bytes, [&] {
      u64 c = 0;
      for (size_t i = 0; i < n; i++) {
        yyjson_val* nm = yyjson_obj_get(jobjs[i], "name");
        c += (yyjson_get_len(nm) == key_str.size() &&
              std::memcmp(yyjson_get_str(nm), key_str.data(), key_str.size()) == 0);
      }
      return c;
    });
    run_bench("json", "decode", n, json_bytes, [&] {
      yyjson_doc* d = yyjson_read(json_str.data(), json_str.size(), 0);
      u64 len = yyjson_arr_size(yyjson_doc_get_root(d));
      yyjson_doc_free(d);
      return len;
    });
    run_bench("json", "wire_scan", n, json_bytes, [&] {
      yyjson_doc* d = yyjson_read(json_str.data(), json_str.size(), 0);
      yyjson_val* a = yyjson_doc_get_root(d);
      double s = 0;
      size_t idx, max;
      yyjson_val* o;
      yyjson_arr_foreach(a, idx, max, o) {
        s += yyjson_get_num(yyjson_obj_get(o, "score")) +
             yyjson_get_sint(yyjson_obj_get(o, "age"));
      }
      yyjson_doc_free(d);
      return score_check(s);
    });
    run_bench("json", "build", n, json_bytes, [&] {
      std::string out = build_json_str();
      return (u64)out.size();
    });
    {
      yyjson_mut_doc* mdoc = yyjson_doc_mut_copy(jdoc, nullptr);
      yyjson_mut_val* marr = yyjson_mut_doc_get_root(mdoc);
      std::vector<yyjson_mut_val*> mobjs(n);
      size_t idx, max;
      yyjson_mut_val* val;
      yyjson_mut_arr_foreach(marr, idx, max, val) { mobjs[idx] = val; }
      run_bench("json", "update", n, json_bytes, [&] {
        for (size_t i = 0; i < n; i++) {
          yyjson_mut_val* av = yyjson_mut_obj_get(mobjs[i], "age");
          yyjson_mut_val* sv = yyjson_mut_obj_get(mobjs[i], "score");
          yyjson_mut_set_sint(av, yyjson_mut_get_sint(av) + 1);
          yyjson_mut_set_real(sv, yyjson_mut_get_num(sv) + 0.5);
        }
        return (u64)n;
      });
      yyjson_mut_doc_free(mdoc);
    }
    yyjson_doc_free(jdoc);
  }

  // --------------------------------------------------------------------------
  // 6a. PROTOBUF — Official Google C++ libprotobuf (when HAVE_GOOGLE_PROTOBUF)
  // --------------------------------------------------------------------------
#ifdef HAVE_GOOGLE_PROTOBUF
  {
    auto build_pb = [&](std::string& out) -> u64 {
      bench::pb::PersonList list;
      list.mutable_people()->Reserve((int)n);
      for (size_t i = 0; i < n; i++) {
        const auto& p = src[i];
        auto* mp = list.add_people();
        mp->set_id(p.id);
        mp->set_score(p.score);
        mp->set_balance(p.balance);
        mp->set_age(p.age);
        mp->set_level(p.level);
        mp->set_active(p.active);
        mp->set_name(p.name);
        mp->set_email(p.email);
      }
      list.SerializeToString(&out);
      return (u64)out.size();
    };
    std::string pb_wire;
    build_pb(pb_wire);
    const size_t pb_bytes = pb_wire.size();

    bench::pb::PersonList parsed;
    parsed.ParseFromArray(pb_wire.data(), (int)pb_wire.size());

    run_bench("protobuf", "scan", n, pb_bytes, [&] {
      const auto& people = parsed.people();
      double s = 0;
      for (int i = 0; i < (int)n; i++) {
        const auto& p = people.Get(i);
        s += p.score() + p.age();
      }
      return score_check(s);
    });
    run_bench("protobuf", "filter", n, pb_bytes, [&] {
      const auto& people = parsed.people();
      u64 c = 0;
      for (int i = 0; i < (int)n; i++) {
        const auto& p = people.Get(i);
        c += (p.active()) & (p.level() > 5);
      }
      return c;
    });
    run_bench("protobuf", "random", n, pb_bytes, [&] {
      const auto& people = parsed.people();
      u64 c = 0;
      for (size_t i = 0; i < n; i++) {
        const auto& p = people.Get((int)perm[i]);
        c += id_mix(p.id()) + p.name().size() + (u8)p.email()[0];
      }
      return c;
    });
    run_bench("protobuf", "name_eq", n, pb_bytes, [&] {
      const auto& people = parsed.people();
      u64 c = 0;
      for (int i = 0; i < (int)n; i++) c += (people.Get(i).name() == key_str);
      return c;
    });
    run_bench("protobuf", "decode", n, pb_bytes, [&] {
      bench::pb::PersonList tmp;
      tmp.ParseFromArray(pb_wire.data(), (int)pb_wire.size());
      return (u64)tmp.people_size();
    });
    run_bench("protobuf", "wire_scan", n, pb_bytes, [&] {
      bench::pb::PersonList tmp;
      tmp.ParseFromArray(pb_wire.data(), (int)pb_wire.size());
      const auto& people = tmp.people();
      double s = 0;
      for (int i = 0; i < (int)n; i++) {
        const auto& p = people.Get(i);
        s += p.score() + p.age();
      }
      return score_check(s);
    });
    run_bench("protobuf", "build", n, pb_bytes, [&] {
      std::string out;
      return build_pb(out);
    });
    run_bench("protobuf", "update", n, pb_bytes, [&] {
      auto* people = parsed.mutable_people();
      for (int i = 0; i < (int)n; i++) {
        auto* p = people->Mutable(i);
        p->set_age(p->age() + 1);
        p->set_score(p->score() + 0.5);
      }
      return (u64)n;
    });
  }
#endif

  // --------------------------------------------------------------------------
  // 6b. PROTOBUF-C (portable generated protoc-c, runs on Mac/Android/iOS/Wasm)
  // --------------------------------------------------------------------------
#ifdef HAVE_PROTOBUF_C
  {
    const char* pb_label =
#ifdef HAVE_GOOGLE_PROTOBUF
        "protobuf-c";
#else
        "protobuf";
#endif
    std::vector<Bench__Pb__Person> pstorage(n);
    std::vector<Bench__Pb__Person*> pptrs(n);
    auto build_pbc = [&](std::vector<u8>& out) -> u64 {
      for (size_t i = 0; i < n; i++) {
        bench__pb__person__init(&pstorage[i]);
        pstorage[i].id = src[i].id;
        pstorage[i].score = src[i].score;
        pstorage[i].balance = src[i].balance;
        pstorage[i].age = src[i].age;
        pstorage[i].level = src[i].level;
        pstorage[i].active = src[i].active;
        pstorage[i].name = const_cast<char*>(src[i].name.c_str());
        pstorage[i].email = const_cast<char*>(src[i].email.c_str());
        pptrs[i] = &pstorage[i];
      }
      Bench__Pb__PersonList list = BENCH__PB__PERSON_LIST__INIT;
      list.n_people = n;
      list.people = pptrs.data();
      size_t sz = bench__pb__person_list__get_packed_size(&list);
      out.resize(sz);
      bench__pb__person_list__pack(&list, out.data());
      return (u64)sz;
    };
    std::vector<u8> pb_wire;
    build_pbc(pb_wire);
    const size_t pb_bytes = pb_wire.size();
    Bench__Pb__PersonList* parsed =
        bench__pb__person_list__unpack(nullptr, pb_wire.size(), pb_wire.data());

    run_bench(pb_label, "scan", n, pb_bytes, [&] {
      double s = 0;
      for (size_t i = 0; i < n; i++) {
        const auto* p = parsed->people[i];
        s += p->score + p->age;
      }
      return score_check(s);
    });
    run_bench(pb_label, "filter", n, pb_bytes, [&] {
      u64 c = 0;
      for (size_t i = 0; i < n; i++) {
        const auto* p = parsed->people[i];
        c += (p->active != 0) & (p->level > 5);
      }
      return c;
    });
    run_bench(pb_label, "random", n, pb_bytes, [&] {
      u64 c = 0;
      for (size_t i = 0; i < n; i++) {
        const auto* p = parsed->people[perm[i]];
        c += id_mix(p->id) + std::strlen(p->name) + (u8)p->email[0];
      }
      return c;
    });
    run_bench(pb_label, "name_eq", n, pb_bytes, [&] {
      u64 c = 0;
      for (size_t i = 0; i < n; i++)
        c += (std::strcmp(parsed->people[i]->name, "Asha K") == 0);
      return c;
    });
    run_bench(pb_label, "decode", n, pb_bytes, [&] {
      auto* tmp = bench__pb__person_list__unpack(nullptr, pb_wire.size(), pb_wire.data());
      u64 cnt = tmp->n_people;
      bench__pb__person_list__free_unpacked(tmp, nullptr);
      return cnt;
    });
    run_bench(pb_label, "wire_scan", n, pb_bytes, [&] {
      auto* tmp = bench__pb__person_list__unpack(nullptr, pb_wire.size(), pb_wire.data());
      double s = 0;
      for (size_t i = 0; i < tmp->n_people; i++) {
        const auto* p = tmp->people[i];
        s += p->score + p->age;
      }
      bench__pb__person_list__free_unpacked(tmp, nullptr);
      return score_check(s);
    });
    run_bench(pb_label, "build", n, pb_bytes, [&] {
      std::vector<u8> out;
      return build_pbc(out);
    });
    run_bench(pb_label, "update", n, pb_bytes, [&] {
      for (size_t i = 0; i < n; i++) {
        parsed->people[i]->age += 1;
        parsed->people[i]->score += 0.5;
      }
      return (u64)n;
    });
    bench__pb__person_list__free_unpacked(parsed, nullptr);
  }
#endif
}

extern "C" void run_cpp_benchmarks(const char* target, const int* sizes, int num_sizes) {
  G_TARGET = target;
  G_LANG = "cpp";
  for (int i = 0; i < num_sizes; i++) {
    run_size((size_t)sizes[i]);
  }
}

#ifndef BENCH_AS_LIBRARY
int main(int argc, char** argv) {
  const char* target =
#ifdef BENCH_TARGET
      BENCH_TARGET;
#else
      "mac-arm64";
#endif
  std::vector<int> sizes;
  if (argc > 1) {
    for (int i = 1; i < argc; i++) sizes.push_back(std::atoi(argv[i]));
  } else {
    sizes = {256, 20000, 200000};
  }
  run_cpp_benchmarks(target, sizes.data(), (int)sizes.size());
  return 0;
}
#endif
