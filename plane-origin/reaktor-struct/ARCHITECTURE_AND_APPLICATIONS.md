# `reaktor-struct`: Dual-Core Architecture (`C++23` + `KMM`), `@Struct` Compiler Stack, Rev 4 Improvements & Applications

> **Engineering Architecture & Roadmap Specification** — grounded in **2,546 verified hardware benchmark rows (0 checksum mismatches)** across **6 platforms** (Apple M4 Pro Mac, physical Android Galaxy S23 Ultra, physical iPhone 14 Pro, Static Hermes `d864d3f`, WebAssembly, Chrome 158) and **5 languages** (C++, Kotlin, TypeScript, Python 3.14, C# .NET 11).

---

## 1. Dual-Core Architecture (`C++23` + `KMM`) & Formal Parity Specification

### 1.1 Strategic Goal: Two Peak-Performance 100%-Compliant Cores Targeting Every Platform

Rather than forcing every runtime through FFI (which adds JNI/cinterop/Wasm boundary friction on pure-managed or pure-web deployments) or relying on a single managed implementation (which cannot match hand-vectorized C++ / Python `Py_buffer` / Static Hermes `c_ptr`), `reaktor-struct` ships **two co-equal, 100% wire-compliant reference cores**:

1. **Core A — `reaktor-struct-cpp` (`C++23` + C ABI `libreaktor_struct.h`):**
   - Zero dependencies, `-fno-exceptions -fno-rtti`, `std::atomic_ref` shared blocks, SIMD kernels (`NEON` / `SVE2` / `AVX2` / `AVX-512` / `Wasm simd128`), `simdutf`-class UTF-8 validation.
   - **Direct targets:** C++ (macOS, Linux, Windows, Android NDK, iOS/Apple), **Python** (zero-copy `Py_buffer` C-API extension — measured **`0.61 ns` `scan`**, **`1.53 ns` `wire_scan`**, **118× faster than Protobuf `upb`**), **Static Hermes `-typed`** (`c_ptr` + C ABI — **`1.09 ns` Mac / `2.12 ns` Android**), **Node/Browser/Workers** (N-API / Wasm32 `-msimd128`), **Swift/Objective-C++** (iOS/macOS C++ interop), **C# P/Invoke** (optional bulk SIMD), and **Android JNI / iOS cinterop bulk kernel offload**.
2. **Core B — `reaktor-struct-kmm` (Pure Kotlin Multiplatform):**
   - Single KMP codebase with target-specialized memory backends (`expect`/`actual` lowered directly by the K2 IR plugin — zero abstraction overhead!):
     - **`jvmMain` (JDK 22+ / 25):** Foreign Function & Memory API (`MemorySegment` + constant `ValueLayout` — measured **`0.63 ns` `scan`**, **`1.63 ns` `wire_scan`**, within 10% of Clang C++).
     - **`androidMain` (Android ART):** `DirectByteBuffer.order(LITTLE_ENDIAN)` for point reads (`O(1)` field access), with **automatic threshold dispatch (`n >= 64`)** to Core A's C++ JNI bulk kernel (**`0.83 ns` vs `8.35 ns` ART `DirectByteBuffer` = 10× win**).
     - **`nativeMain` (iOS `arm64`, Android `arm64`, macOS, Linux):** `ByteArray.getLongAt`/`getIntAt` LLVM intrinsics (empirically **5.0× faster** than cinterop `CPointer<DoubleVar>` — **`0.67 ns` Mac, `0.98 ns` iPhone 14 Pro, `1.84 ns` Galaxy S23 Ultra**!) plus zero-copy pinned pointer handoff (`usePinned`) across C/Swift/Objective-C boundaries.
     - **`wasmJsMain` / `wasmWasiMain`:** `kotlin.wasm.unsafe.Pointer` over Wasm linear memory (measured **`0.70 ns` `scan`**, **61× faster than FlatBuffers**).
     - **`jsMain`:** TypedArrays (`Int32Array`, `Uint32Array`, `Float64Array`, `Uint8Array`) strictly avoiding Kotlin's emulated 64-bit `Long` in hot loops (empirical Chrome discovery: `ByteArrayOps.getLong` caused a **215× cliff**, `690 ns` vs `3.21 ns` with 32-bit halves!).

### 1.2 Platform Coverage Matrix — How Either Core Reaches Every Runtime

| Platform / Language | Primary Core (Default) | Alternative Core (Zero-FFI / Single-Binary Mode) | Measured `scan` / `wire_scan` (`n = 20k`, median) |
|---|---|---|---|
| **C++ (macOS / Linux / Android / iOS)** | Core A (`C++23`) | — | `0.66–0.87 ns` / `1.85–3.13 ns` |
| **Kotlin JVM (Desktop / Server)** | Core B (`KMM jvmMain` FFM) | Core A via Panama FFM downcall (`n >= 4096` SIMD) | `0.63 ns` / `1.63 ns` |
| **Kotlin Android (ART)** | Hybrid: Core B (`DirectByteBuffer` point reads) + Core A (JNI kernels `n >= 64`) | Pure Core B (`DirectByteBuffer` only, no `.so`) | `0.83 ns` (JNI) / `8.35 ns` (ART) |
| **Kotlin/Native (iOS / macOS / Android)** | Core B (`nativeMain` LLVM intrinsics) | Core A via `cinterop` (`n >= 4096` SIMD) | `0.67–1.84 ns` / `2.24–7.37 ns` |
| **TypeScript — Static Hermes (`-typed`)** | Thin generated `c_ptr` views + Core A (`shermes` links `libreaktor_struct.a`) | Thin generated views only | `1.09–2.12 ns` / `4.47–10.74 ns` |
| **TypeScript — V8 (Node / Chrome / Workers)** | Thin generated TypedArray views (zero FFI) + Core A Wasm32 (`n >= 4096`) | Core B (`jsMain` compiled to ESM) | `0.77–1.16 ns` / `3.51–3.67 ns` |
| **Kotlin/Wasm & C++ Wasm32** | Core A (`emcc -msimd128`) or Core B (`wasmJsMain` `Pointer`) | Either core shares the exact same `WebAssembly.Memory`! | `0.70–1.24 ns` / `4.38–14.46 ns` |
| **Python (`3.11+` / `3.14`)** | Core A via zero-copy `Py_buffer` C-API extension | Thin pure-Python `memoryview` + `struct` fallback | `0.61 ns` (`cext`) / `59.9 ns` (pure) |
| **C# (`.NET 8+` / `.NET 11` / Unity / Godot)** | Thin generated `readonly ref struct` + `Unsafe.ReadUnaligned` (zero FFI!) | Core A via `[LibraryImport]` P/Invoke for SIMD/MVCC | `0.68 ns` / `1.55 ns` (beats `struct[]`!) |
| **Swift (iOS / macOS)** | Core A via Swift 5.9+ C++ interop (`Span` / `UnsafeRawBufferPointer`) | Core B via XCFramework (Kotlin/Native) | `~0.87 ns` (C++ ABI parity) |

### 1.3 Do We Need a 3rd Core Language? — Explicit Engineering Verdict

> **Verdict: NO third full core implementation is needed.** Maintaining **exactly two full cores (`C++23` + `KMM`)** plus **thin, compiler-generated view bindings** for TypeScript/Static Hermes, C#, and Python is strictly superior to adding a third core (e.g., Rust or C#).

**Why (backed by our hardware measurements):**
1. **C# doesn't need a full core — thin generated `readonly ref struct` views ALREADY beat native C# `struct[]`!** On `.NET 11`, ~80 lines of generated `Unsafe.ReadUnaligned` / `fixed` pointer accessors + ~30 lines of linear verifier achieved **`0.68 ns` `scan`**, **`0.60 ns` `filter`**, **`0.59 ns` `name_eq`**, and **`1.55 ns` `wire_scan`** (beating `raw-csharp-struct` across every op and beating `Google.Protobuf` by **159×**). Whenever a C# app needs heavy schema inference, JSON transcoding, compaction, or MVCC shared-memory concurrency (`L2`/`L3`), `[LibraryImport]` calls straight into Core A (`C++23`) with zero marshaling overhead.
2. **TypeScript / Static Hermes doesn't need a full core:** V8 TypedArrays (`0.77 ns`) and Static Hermes `-typed` `c_ptr` (`1.09 ns`) run hot-path field reads and scans natively from generated views, while `shermes` already compiles to C and statically links Core A for verify/build/SIMD kernels!
3. **Python doesn't need a full core:** Pure Python (`59.9 ns`) cannot overcome CPython bytecode dispatch, whereas exposing the exact same `bytearray` via `Py_buffer` to Core A hits **`0.61 ns` `scan`** (**98× faster**, literally C++ speed!) with ~150 lines of generated C-API glue.
4. **What about Rust?** Rust would only ever make sense as a *replacement* for Core A (`C++23`), never as a *third* core alongside both C++ and KMM. Since Reaktor already ships C++ across Android NDK, iOS, macOS, Static Hermes C-emit, and Wasm32, keeping `C++23` as Core A avoids duplicating the native toolchain and enables **direct LLVM ThinLTO bitcode inlining across C++ + Static Hermes (`shermes -emit-c`) + Kotlin/Native**.
5. **The N-Core Parity Tax:** Every additional full core multiplies the cross-core differential verification matrix quadratically (`O(K^2)` interactions for `K` cores across evolution, compaction, verifier error codes, and MVCC snapshots). With `K = 2` (`C++23` and `KMM`), parity stays airtight and automatable on every commit.

---

### 1.4 Formal Parity System: Guaranteeing 100% Compliance Between C++ and KMM Forever

Different internal optimizations are explicitly encouraged (`C++23` uses `NEON`/`AVX2` + `std::atomic_ref`; `KMM` uses JDK 25 `MemorySegment`, `ByteArray.getLongAt` LLVM intrinsics, and `DirectByteBuffer` + JNI offload), **while observable wire bytes, schema fingerprints, evolution plans, and verification accept/reject decisions MUST be 100% identical**.

#### A. Single Machine-Readable Specification (`spec/rev4.spec.json`)
Neither core hardcodes magic constants, slot alignment tables, error codes, or header offsets by hand. Both cores generate their constants, enums, and verifier tables from one versioned machine-readable spec (`spec/rev4.spec.json`), including:
- Exact slot kind IDs, byte widths, alignment rules, and canonical padding masks.
- Canonical shape descriptor grammar and 128-bit/64-bit fingerprint algorithm.
- Canonical error taxonomy (`RS_ERR_BAD_MAGIC`, `RS_ERR_TRUNCATED`, `RS_ERR_NONZERO_PAD`, `RS_ERR_INVALID_BOOL`, `RS_ERR_PREFIX_MISMATCH`, `RS_ERR_OVERLAP_OWNERSHIP`, `RS_ERR_INVALID_UTF8`, `RS_ERR_SCHEMA_MISMATCH`, etc.) — BOTH cores must return the **exact same error code AND the exact same offending byte offset** on every malformed input!

#### B. Four Formal Compliance Tiers (`L0`–`L3`)

| Tier | Scope | Required Implementations | Parity Guarantee |
|---|---|---|---|
| **L0 — Core Wire & Views** | Header, shapes, fixed-offset rows, `Str16`, `Bytes16`, arrays, nested structs, refs, canonical builder | Core A (`C++23`), Core B (`KMM` all targets), + all thin generated bindings (TS/Hermes/C#/Python) | **Bit-for-bit identical canonical image**: `sha256(cpp_encode(v)) == sha256(kmm_encode(v))` |
| **L1 — Strict Verifier** | Bounds, alignment, acyclicity, Rule of One Owner bitmap, zeroed padding/tails, `bool ∈ {0,1}`, `Str16` prefix match, strict UTF-8, `rs_limits` | Core A (`C++23`), Core B (`KMM` all targets) | **100% identical accept/reject + identical `(error_code, byte_offset)`** across golden valid + adversarial corpus |
| **L2 — Evolution, Compaction, Maps & JSON** | Shape binding (`rs_bind`), evolution plans (added/removed/widened/reordered fields), presence bitsets, `any`, maps (SipHash-2-4), compaction/export, JSON transcoding | Core A (`C++23`), Core B (`KMM` all targets) | Identical plan resolution, identical rejection field name on incompatibility, identical compact export bytes |
| **L3 — Shared Concurrency & SIMD Kernels** | Writer lock, 4 KiB stripe seqlocks, leases, MVCC snapshots, vectorized filter/sum/gather kernels | Core A (`C++23`) primary; Core B delegates to Core A on native/JVM/Android or uses managed locks/leases where `atomic_ref` is unavailable | Linearizable snapshot isolation; scalar-exact kernel outputs on every length `0..257` and `20,000` |

#### C. Five-Layer Continuous Parity Verification Gate (CI-Enforced on Every PR)

```mermaid
flowchart LR
    Spec["spec/rev4.spec.json<br/>(Single Source of Truth)"] --> Cpp["Core A: C++23"]
    Spec --> Kmm["Core B: KMM<br/>(JVM / ART / K-Native / Wasm / JS)"]
    Cpp --> G["1. Canonical Golden Vectors<br/>sha256(cpp) == sha256(kmm)"]
    Kmm --> G
    Cpp --> F["2. Cross-Core Differential Fuzzing<br/>(libFuzzer + Jazzer, 10M+ muts)"]
    Kmm --> F
    Cpp --> R["3. Ping-Pong Round-Trip<br/>C++ build → KMM verify/mutate → C++ verify"]
    Kmm --> R
    Cpp --> P["4. Perf Regression Gate<br/>(C++ vs KMM latency ratio bounds)"]
    Kmm --> P
```

1. **Golden Canonical Corpus (`> 500` positive + `> 300` adversarial blocks):** Covers every slot type, boundary alignment (`8/16/64 B`), `Str16` lengths (`0, 1, 12, 13, 16, 4096`), empty/singleton/nested arrays, 32 GiB offset arithmetic boundary (`34,359,738,360` via synthetic range check), non-zero padding traps, overlapping ownership attacks, and every invalid UTF-8 sequence (overlong, surrogates, truncated).
2. **Cross-Core Differential Fuzzing (libFuzzer + Jazzer):** On every nightly run, generate random schemas + random mutations + corrupted byte buffers; assert `cpp_verify(buf) == kmm_verify(buf)` (both status AND byte offset) and `cpp_encode(ast) == kmm_encode(ast)` byte-for-byte!
3. **Ping-Pong Mutation & Compaction Matrix:** `C++ build → KMM verify → KMM mutate → KMM compact → C++ verify → Python read → C# read → Static Hermes read` — asserts zero leaked retired bytes and identical checksums across all 5 languages.
4. **Allowed Optimizations vs. Forbidden Divergences:**
   - **Allowed (Internal Freedom):** Auto-vectorization / hand-written NEON/AVX2/Wasm-`simd128` loops; `ByteArray.getLongAt` vs `MemorySegment` vs `Unsafe.ReadUnaligned`; slab pools vs thread-local arenas; SIMD UTF-8 (`simdutf`) vs SWAR ASCII fast-path; JNI bulk kernel offload thresholds (`n >= 64` on ART).
   - **Forbidden (Strict Invariants):** Different field offset calculation or alignment; different canonical heap emit order; silent acceptance of non-zero padding or `bool > 1`; hidden hard-coded verifier table limits (unlike FlatBuffers' 1M table bug or 32 KiB `Int16` overflow!); divergent schema fingerprints.

---

## 2. Exploiting Every Compiler & Toolchain Tool (`@Struct`)

### 2.1 Developer UX: One Kotlin Annotation (`@Struct`), Zero IDL Tax

A developer writes idiomatic Kotlin — **no `.fbs`, no `.proto`, no hand-written byte offsets, no manual builder boilerplate**:

```kotlin
@Struct(
    layout = Layout.ROW,           // ROW (default) | COLUMNAR | TILED_64
    evolution = Evolution.STRICT,  // enforces @FieldId monotonicity at compile time
    targets = [Target.KMM, Target.CPP23, Target.TS, Target.STATIC_HERMES, Target.PYTHON, Target.CSHARP],
)
data class Person(
    @FieldId(1) val id: Long,
    @FieldId(2) @Hot val score: Double,
    @FieldId(3) val balance: Double,
    @FieldId(4) @Hot val age: Int,
    @FieldId(5) @Hot val level: Int,
    @FieldId(6) @Hot val active: Boolean,
    @FieldId(7) val name: String,
    @FieldId(8) val email: String,
)
```

From this **single Kotlin declaration**, our four-stage compiler stack generates peak-performance, zero-copy representations across every target.

---

### 2.2 Automatic `@JvmRecord` Synthesis on JVM Targets (Immutable vs. Mutable)

On JVM targets (`jvmMain`, JDK 17+ / 25), the **Kotlin K2 FIR + IR Compiler Plugin** handles `@Struct` + `@JvmRecord` cleanly and automatically:

1. **Immutable `@Struct data class` (all `val` properties, no mutable `var`):**
   - K2 FIR automatically attaches `@kotlin.jvm.JvmRecord` (`extends java.lang.Record`) — **the user does not need to write `@JvmRecord` manually** (and if they omit `jvmTarget >= 17`, FIR emits a clean diagnostic or gracefully skips record synthesis on Android API < 34).
   - **Why `@JvmRecord` matters on modern JVMs:**
     - **Valhalla / JEP 401 Value Classes Forward-Compatibility:** Immutable JVM records have trusted final fields (`@Stable` / `TrustFinalNonStaticFields` in HotSpot C2), enabling constant folding, escape analysis scalarization, and seamless migration to JVM flattened value objects when Valhalla ships.
     - **Compact Bytecode & Java Interop:** Eliminates synthetic `$default` / verbose `equals`/`hashCode`/`toString` bytecode bloat (uses `ObjectMethods.bootstrap` `invokedynamic`), and exposes idiomatic Java record accessors (`person.score()`, `person.age()`) alongside zero-copy `Person.View`.
   - **Dual Representation:**
     - `Person` itself is a lightweight `@JvmRecord` value object (ideal for passing single snapshots in Kotlin/Java APIs).
     - `Person.View` (synthesized `@JvmInline value class` wrapping `(segment: MemorySegment, offset: Long)`) and `Person.ArrayView` provide **zero-allocation direct-memory access** over the `reaktor-struct` block — **zero heap allocations per row**!
2. **Mutable `@Struct data class` (contains `var` properties):**
   - JVM `Record` strictly forbids non-final (`var`) components (putting `@JvmRecord` on a `var` class is a compile error in Kotlin/Java).
   - Our K2 FIR plugin detects `var` fields automatically and synthesizes:
     - **Mutable zero-copy `Person.Ref`** (direct in-place `MemorySegment.set(...)` / `ByteArray.setLongAt(...)` writes — `0.83 ns/rec`!), AND
     - **Immutable `@JvmRecord data class Person.Snapshot(...)`** (on-demand materialized immutable JVM record projection for thread-safe UI state / Compose / Java callers!), plus `ref.toSnapshot(): Person.Snapshot` and `snapshot.writeTo(builder)`.
   - On Android (`androidMain`), where older `minSdk` levels lack `java.lang.Record`, the K2 plugin automatically gates `@JvmRecord` emission on `targetSdk/minSdk >= 34` (or `jvmMain` only) with zero source changes!

---

### 2.3 Full Four-Layer Compiler & Toolchain Architecture

| Layer | Toolchain Component | Exact Compile-Time Transformations & Optimizations |
|---|---|---|
| **1. Frontend Analysis (K2 FIR Plugin)** | `FirDeclarationGenerationExtension` + `FirAdditionalCheckersExtension` | - Validates `@Struct` legality at IDE typing latency: rejects value cycles (`struct A` containing `struct A` by value), unsupported platform types, duplicate `@FieldId`s, or breaking schema changes against checked-in `.rstruct.lock` manifest.<br>- Computes **deterministic physical field layout** (reordering by alignment descending + packing `Boolean`/enums + folding nullable presence bitmasks into trailing alignment padding, while keeping constructor parameter order intact!).<br>- Synthesizes `@JvmRecord` (on immutable JVM `@Struct`), `Companion.SCHEMA`, `Companion.FINGERPRINT`, `View`, `Ref`, `ArrayView`, `Builder`, and `Snapshot` symbols so IDE autocomplete sees them immediately — **before KSP even runs!** |
| **2. Backend Lowering (K2 IR Plugin)** | `IrGenerationExtension` (runs across JVM, Android, Kotlin/Native, Kotlin/Wasm, Kotlin/JS) | - **View Allocation Elimination (Scalarization):** Rewrites `val p = people[i]; s += p.score + p.age` directly into raw offset loads (`segment.get(JAVA_DOUBLE_UNALIGNED, base + i * 72L + 8L)`) — guaranteed **0 allocations** even if a JIT fails escape analysis!<br>- **Compile-Time `Str16` Constant Lowering:** Rewrites `p.name == "Asha K"` into two compile-time `Long` constants (`0x6168734100000006L`, `0x0000000000004B20L`) on 64-bit targets — or **four 32-bit `Int` compares** on `jsMain`/`wasmJsMain` (permanently preventing the 215× Kotlin/JS `Long` cliff!).<br>- **Collection Loop Fusion & Branchless Lowering:** Recognizes `people.sumOf { it.score + it.age }`, `people.count { it.active && it.level > 5 }`, and `people.filterIndices { ... }` on `ArrayView<T>`, fusing them into tight constant-stride loops with branchless arithmetic (`(active != 0) & (level > 5)`).<br>- **Target-Aware Kernel Dispatch:** On `androidMain` (`ART`), automatically emits `if (size >= 64) nativeKernel(...) else byteBufferLoop(...)`! On `nativeMain`, lowers field access directly to LLVM intrinsics (`ByteArray.getLongAt`/`getIntAt`), delivering the measured **5× speedup** over `CPointer`. |
| **3. Cross-Language Codegen (KSP2)** | `SymbolProcessor` reading `@Struct` metadata + emitting canonical `spec.json` | From the single Kotlin `@Struct` source, emits byte-for-byte parity bindings for every other language:<br>- **C++23 (`*.rstruct.hpp`):** `constexpr` offsets, `static_assert(offsetof(...) == ...)`, `consteval` fingerprint verification, typed `View`/`MutRef`/`ArrayView` + SIMD kernel hooks.<br>- **TypeScript & Static Hermes (`*.rstruct.ts` / `*.shermes.js`):** TypedArray views (`Int32Array`/`Float64Array`, 32-bit-half 64-bit ints, multiplication offsets — never `<< 3`!) AND Static Hermes `-typed` `c_ptr` + `@inline` C-FFI accessors.<br>- **C# (`*.rstruct.cs`):** Zero-allocation `readonly ref struct PersonView` using `Unsafe.ReadUnaligned` + `ReadOnlySpan<byte>` + `MemoryMarshal` (`0.68 ns` scan, zero GC!).<br>- **Python (`*.pyi` + `*_rs_ext.c`):** Typed `.pyi` stubs + CPython `Py_buffer` C-API extension (`0.61 ns` scan, zero-copy `bytearray`/`mmap`/`memoryview`!). |
| **4. Native Optimizer (LLVM / Clang / ThinLTO)** | Clang 21 + LLVM Pass Pipeline + `lld` ThinLTO | - **Alias & Alignment Hints:** Emits `__restrict`, `__builtin_assume_aligned(base, 64)`, and LLVM `!alias.scope` / `!noalias` metadata on verified frozen blocks so LLVM freely auto-vectorizes loops across `Str16` and scalar fields.<br>- **Multi-Versioned SIMD Kernels (`__attribute__((target_clones(...)))` / runtime dispatch):** Generates `NEON` / `SVE2` (Apple Silicon, Snapdragon, iPhone), `AVX2` / `AVX-512` (x86-64 servers), and `wasm_simd128` (`emcc -msimd128`) kernels for filter, aggregate, prefix-match, and `simdutf` UTF-8 verification.<br>- **Cross-Language ThinLTO Bitcode Inlining:** Because **Core A (`C++23`)**, **Static Hermes (`shermes -emit-c`)**, and **Kotlin/Native (`konan` LLVM backend)** ALL lower to **LLVM IR**, linking them with `-flto=thin` allows LLVM to **inline C++ `reaktor-struct` accessors and kernels straight across the Static Hermes / Kotlin/Native language boundary** — reducing cross-language FFI overhead to **0 cycles**! |

---

## 3. Ten Hardware-Driven Improvements to `reaktor-struct` (Rev 4 Proposal)

Every improvement below is directly motivated by a bottleneck or defect uncovered during our 2,546-run hardware benchmark campaign across 6 targets and 5 languages:

| # | Rev 4 Improvement | Empirical Trigger From Our Benchmarks | Concrete Wire / Core Mechanism | Expected Measured Gain |
|---|---|---|---|---|
| **1** | **Canonical Deterministic Encoding + 128-bit Content Digest (Header Bytes `48..63`)** | Header bytes `48..63` are currently unused zeros (`tab:header`); `15-plan.tex` left canonical uniqueness open; dual-core parity needs trivial byte-hash equality. | Define deterministic DFS heap-emit order + optional `XXH3-128` / `BLAKE3-128` digest in header `48..63` (feature bit `0x0001: CANONICAL_DIGEST`). | **O(1) block equality (`16 B` compare)**; instant content-addressed caching; trivial `sha256(cpp) == sha256(kmm)` CI gate. |
| **2** | **First-Class 64-Row AoSoA Column-Group Tiling (`@Struct(layout = TILED_64)`) + `@Hot`/`@Cold` Splitting** | Scanning `score + age` (`12 B`) in a `72 B` AoS row wastes 83% of L1/DRAM bandwidth; pure SoA beats AoS by up to **22×** on single-column scan (`tab:layouts`) but hurts random whole-record access. | Feature bit `0x0002: TILED_64` stores 64-row micro-columns aligned to 64-byte cache lines (`[64×score][64×age]...`), splitting `@Hot` numeric columns from `@Cold` strings. | **4×–8× faster SIMD scan & filter** (`~0.10–0.18 ns/rec`) while keeping **single-tile cache locality** on random record reads! |
| **3** | **Frozen Interned String Pool (`STRING_INTERN_POOL`) + Auto-Packed Padding Reclamation** | `reaktor-struct` wire size (`96.0 B/rec`) is 48% larger than Protobuf (`65.0 B/rec`) due to `7 B` row padding (`active: bool`) + duplicated strings under strict One-Owner. | (a) K2 FIR packs `bool`s/enums/presence bits into padding bytes (`72 B → 64 B` cache-line exact!). (b) Feature bit `0x0004: STRING_INTERN_POOL` allows **frozen** blocks to share verified-once leaf strings in a read-only pool (still acyclic because strings are leaves!). | **20%–45% smaller wire size** (approaching Protobuf `~65–72 B/rec`) + **5× fewer UTF-8 validations** on repeated strings! |
| **4** | **SIMD UTF-8 Verification (`simdutf`) + `SHAPE_NO_HEAP_REFS` O(1) Fast Path** | Scalar UTF-8 validation dominates strict verification (`6.6–10.0 ns/rec` vs `0.85 ns/rec` structural verify — `tab:verify`). | (a) SWAR ASCII fast-path (`(w & 0x8080808080808080ULL) == 0`) + NEON/AVX2 `simdutf` fallback. (b) Shape flag `SHAPE_NO_HEAP_REFS` reduces numeric-struct array verify to **O(1) bounds check** + SIMD `bool <= 1` / zero-pad sweep. | Strict UTF-8 verify drops **8×** (`~0.8–1.2 ns/rec`); flat numeric arrays verify at **`~0.15 ns/rec`**! |
| **5** | **JS-Safe 32-Bit-Half Lowering Rule (Eliminate the 215× Kotlin/JS Cliff)** | Chrome Kotlin/JS `verify` hit **`690.4 ns/rec`** vs Chrome TS **`3.21 ns/rec`** (`215×` slower!) due to Kotlin/JS boxed 64-bit `Long` emulation (`ByteArrayOps.getLong`). | K2 IR plugin forbids `Long` in `jsMain` hot loops, lowering `Str16` equality to **four `Int32Array` compares** and header/offset bounds checks to `Uint32Array` arithmetic (`<= 2^32 - 1` fast-path). | **~150×–200× speedup** on Kotlin/JS `verify` and `wire_scan` (`690 ns → ~3.5 ns`)! |
| **6** | **Kotlin/Native LLVM-Intrinsic Backend (Replacing CInterop `CPointer` Indexing)** | Rev 3 `12-bindings.tex` assumed cinterop `CPointer` had no degradation; hardware tests proved `CPointer<DoubleVar>` cost `3.44 ns/rec` vs `ByteArray.getLongAt` **`0.67 ns/rec` (`5.0×` faster)**! | Standardize `nativeMain` on LLVM intrinsic loads/stores (`getLongAt`/`getIntAt` + K2 IR direct `NativePtr` intrinsics) with `usePinned` zero-copy C++ handoff. | **5.0× faster** on macOS/iOS/Android Kotlin/Native (`0.98 ns` on iPhone 14 Pro — beats `raw-kotlin`!). |
| **7** | **Measured Per-Target Bulk Kernel Offload Thresholds** | Android ART `DirectByteBuffer` (`8.35 ns`) is **10× slower** than Android C++ (`0.83 ns`); Python pure `memoryview` (`59.9 ns`) is **98× slower** than `Py_buffer` C-ext (`0.61 ns`); Static Hermes `-typed` (`1.09–2.12 ns`) needs NO hop! | Bake empirically calibrated thresholds into K2 IR / codegen: `Python` offload at `n >= 8`, `Hermes interp / iOS JSC` at `n >= 32`, `Android ART` JNI at `n >= 64`, `JVM / C# / K-Native / Static Hermes -typed` inline until `n >= 4096` (SIMD). | **10× faster** Android ART bulk queries, **98× faster** Python queries, **0 overhead** on point reads! |
| **8** | **Zero-Copy C String-Builder Helper for Static Hermes & V8** | Static Hermes `-typed` reads at `1.09 ns` (Mac) / `2.12 ns` (Android) but `build` took `587 ns` / `955 ns` because pure-JS `charCodeAt` loops copy strings byte-by-byte. | Expose a 1-call `rs_write_str16_js(ptr, str)` C/JSI helper (`shermes` native call) that copies Hermes' internal ASCII/UTF-8 rope buffer directly via `memcpy`. | **8×–12× faster** block construction in Static Hermes & V8 (`~60–90 ns/rec`)! |
| **9** | **Inline Discriminated Unions (`sealed interface`) + Sparse Delta Patches (`RS_DELTA`)** | Real Kotlin/TS domain models heavily use `sealed interface` state machines and send small UI/graph diffs over large blocks. | (a) Add `union(tag: u8, payload[max_size])` inline slot (no heap pointer hop!). (b) Add `RS_DELTA` sparse patch envelope `(offset_8B: u32, len: u16, bytes[]) + base_digest_128` for O(changed bytes) network/IPC sync. | Zero-allocation `when (event)` dispatch; **100×–1,000× less bandwidth** for incremental state updates! |
| **10** | **First-Class Tier-1 Support for Static Hermes (`-typed c_ptr`) & C# (`readonly ref struct`)** | Our benchmarks proved Static Hermes `-typed` delivers a **9.6×–9.7× speedup** over Hermes bytecode, and C# `.NET 11` `Unsafe` runs at **`0.68 ns` `scan` / `1.55 ns` `wire_scan`** (beating native C# `struct[]`!). | Elevate both to Tier-1 KSP codegen targets with first-class CI golden-vector testing (catching issues like FlatBuffers C#'s 32 KiB `Int16` overflow bug immediately!). | Unlocks native-speed React Native / Static Hermes apps AND Unity/Godot/.NET server interop from the exact same `@Struct` definitions! |

---

## 4. Dedicated Applications of `@Struct` & Newly Unlocked Possibilities

### 4.1 Complete Catalog of `@Struct` Applications

1. **Zero-Copy Polyglot Mobile & Desktop App Cores (Kotlin + C++ + TypeScript/Static Hermes + Swift):**
   - Business logic in C++ or KMM writes state directly into a shared `reaktor-struct` block; Compose (Android/Desktop), SwiftUI (iOS), and React Native / Static Hermes (TypeScript) read only the visible fields at **`0.63–2.12 ns/field`** with **zero JSON serialization, zero GC churn, and zero duplicate object graphs**.
2. **Instant Cold-Start Local-First Databases & `mmap` Caches:**
   - Persist frozen `reaktor-struct` blocks directly to disk (or inside SQLite/LMDB/RocksDB blob columns). On app launch, `mmap()` the file, verify once (**`1.0–2.3 ns/rec`** = **`0.04 ms` for 20,000 records** on iPhone 14 Pro / Galaxy S23 Ultra!), and render the first frame immediately — **zero deserialization latency and zero heap warmup**.
3. **High-Frequency 120 fps Virtualized UI State & Reactive Grids:**
   - Financial order books, telemetry timelines, kanban/work-graph canvases, and 100k-row searchable tables bind directly to `Person.ArrayView` over an off-heap block. Scrolling, sorting, and substring/prefix filtering (`Str16` 8-byte prefix) touch zero managed heap objects — **0 GC pauses**.
4. **Zero-Copy Browser WebWorker / `SharedArrayBuffer` / Wasm Compute Pipelines:**
   - A C++ Wasm32 (`-msimd128`) or Kotlin/Wasm engine computes physics, audio DSP, CAD geometry, or graph layouts inside `WebAssembly.Memory`, and Chrome's main-thread TypeScript UI reads the exact same `SharedArrayBuffer` via TypedArrays at **`0.80–1.16 ns/rec`** — **eliminating `postMessage` structured-clone stalls**.
5. **AI / ML Feature Stores & Python ↔ C++ / Kotlin Inference Bridges:**
   - Python orchestrators (`PyTorch`, `JAX`, `FastAPI`, LLM agent harnesses) receive `reaktor-struct` blocks from C++/Kotlin/C# services via `mmap`, gRPC/HTTP binary bodies, or shared memory (`multiprocessing.shared_memory`). Via `Py_buffer`, Python filters/scans **200,000 records in `0.12 ms` (`0.63 ns/rec`)** — **35× faster than Python `@dataclass`**, **118× faster than Protobuf**, and **2,066× faster than FlatBuffers** — while passing contiguous typed arrays directly into NumPy/PyTorch tensors with zero copies!
6. **Agentic Plane Telemetry, Work Graphs & Event-Sourced Execution Traces:**
   - Multi-agent orchestration runtimes emit millions of structured tool spans, graph nodes, token-accounting events, and DAG snapshots across Kotlin/JVM coordinators, C++ sandboxes, Python tool workers, and TypeScript browser dashboards. One `@Struct` schema spans the entire control plane with **sub-millisecond cross-language verification and instant replay**.
7. **Microservice / Edge RPC & Streaming Analytics:**
   - Replace Protobuf/JSON between internal services (C++, JVM, .NET, Python, Node/Cloudflare Workers) where payload parse CPU (`10–30%` of fleet compute!) dominates tail latency. `wire_scan` drops from **`63–425 ns/rec`** (Protobuf/JSON) to **`1.53–3.51 ns/rec`** (**39×–274× reduction in deserialization CPU**!).
8. **Game Engines, Simulation & Robotics ECS (C# Unity/Godot ↔ C++ Physics/ROS2):**
   - Unity/Godot C# gameplay scripts share live Entity-Component-System (ECS) transforms, lidar point-cloud metadata, and physics state with C++ native plugins via `readonly ref struct` + `Unsafe.ReadUnaligned` at **`0.68 ns/rec`** (faster than C#'s own `struct[]`!) — zero P/Invoke marshaling copies, zero GC spikes inside the 8.33 ms VR/120fps frame budget!

---

### 4.2 Brand-New Possibilities Previously Impossible Due to High Latency & High Friction

To ground what actually changes from "impossible / abandoned in practice" to "effortless default", consider the hard real-time budget of a **120 Hz ProMotion / LTPO display (`8.33 ms` per frame)** and a **200,000-record dataset (`19.2 MB`)**:

| Workload (200,000 Records Crossing a Language / Wire Boundary) | JSON (`wire_scan`) | Protobuf (`wire_scan`) | FlatBuffers (`wire_scan`) | **`reaktor-struct` (`wire_scan`)** | Budget Verdict (`8.33 ms` = 120 fps) |
|---|---:|---:|---:|---:|---|
| **C++ → C# (.NET 11 / Unity)** | `95.0 ms` (11.4 frames!) | `37.3 ms` (4.5 frames!) | `1.89 ms` (unverified!) | **`0.32 ms` (3.8% of 1 frame)** | **Unlocked:** Live 120 fps C++↔C# state sharing! |
| **C++ → Kotlin JVM (Desktop/IDE)** | `71.3 ms` (8.6 frames!) | `12.3 ms` (1.5 frames!) | `0.42 ms` (unverified!) | **`0.35 ms` (4.2% of 1 frame)** | **Unlocked:** 120 fps multi-agent IDE & telemetry! |
| **C++ → Static Hermes (Android S23 Ultra)** | `124.8 ms` (15 frames!) | `353.1 ms` (42 frames!) | `6.25 ms` (unverified!) | **`2.29 ms` (27% of 1 frame)** | **Unlocked:** 120 fps React Native / Static Hermes lists! |
| **C++ → Kotlin/Native (iPhone 14 Pro)** | `227.6 ms` (27 frames!) | `42.2 ms` (5.1 frames!) | `9.43 ms` (unverified!) | **`0.79 ms` (9.5% of 1 frame)** | **Unlocked:** Instant zero-hydration mobile cold start! |
| **C++ → Python 3.14 (`Py_buffer` C-ext)** | `77.4 ms` (`orjson`) / `162.6 ms` | `35.6 ms` (`upb`) | `> 600 ms` | **`0.31 ms` (3.7% of 1 frame)** | **Unlocked:** Real-time Python control loops over C++ state! |

These quantitative orders-of-magnitude shifts unlock **six genuinely new software architectures** that were previously infeasible:

1. **120 fps Cross-Language Reactive UI Without Bridge Throttling:**
   - Previously, React Native (JS↔Native), Flutter/KMP↔C++, and Unity C#↔C++ apps had to heavily debounce, paginate, and cache-invalidate state across the bridge because passing even `20,000` structured items as JSON took `6–27 ms` (`1–3` dropped frames) and triggered immediate GC pressure.
   - With `reaktor-struct`, updating and reading `20,000` records across C++ ↔ Static Hermes (`0.04 ms` Mac / `0.21 ms` Android) or C++ ↔ Kotlin/Native (`0.04–0.07 ms`) consumes **`< 1%` of a single 120 fps frame** — enabling **per-frame reactive state synchronization across languages** with zero throttling!
2. **Instant `0 ms` Cold-Start Mobile & Desktop Hydration (No "Loading..." Skeletons for Local Data):**
   - Previously, launching a local-first mobile app with `200,000` cached messages, notes, or catalog items required reading SQLite rows and allocating `200,000` Kotlin/Swift/JS objects (`200–400 ms` + GC storm on Android/iOS).
   - Mapping a frozen `reaktor-struct` snapshot via `mmap` verifies + renders the first visible viewport on iPhone 14 Pro in **`0.79 ms`** — turning cold-start data hydration from hundreds of milliseconds into sub-millisecond page-table attachment!
3. **1-Million-Row Interactive Client-Side Search-as-You-Type in Browser & Mobile (Zero Backend Round-Trip):**
   - With `Str16` 16-byte word compares (`0.50–1.02 ns/rec` on JVM/C#/Chrome TS/iPhone K-Native!), scanning **1,000,000 records on every single keystroke** takes **`0.5–1.0 ms`** in-browser or on-device — well inside a single 120 Hz frame, with **zero allocations and zero GC jank**!
4. **Live Polyglot Time-Travel Debugging & Universal Binary State Inspector:**
   - Because every `reaktor-struct` block is self-describing (carries its canonical shape table + Rev 4 content digest) and position-independent (32-bit offsets), an application can snapshot its live state every frame or every agent step into an append-only ring buffer at memory-copy speed (`~0.8 ns/rec` = `15 ms` for `20M` bytes, or microseconds via `RS_DELTA`). A separate desktop/browser inspector attaches to the exact same bytes and scrubs backward/forward through **live C++, Kotlin, Python, C#, and TypeScript memory states simultaneously** without writing a single custom debugger serializer!
5. **Speculative Copy-on-Write Polyglot Branching for Autonomous Agents & Simulations:**
   - In multi-agent workflows, planners often want to speculatively fork a rich environment/work-graph state (e.g., 50,000 nodes + attributes), run 4 candidate simulations in parallel across Python/C++/Kotlin workers, score them, and commit the winner. Previously, deep-cloning 50k heap objects across language boundaries took tens of milliseconds and hundreds of megabytes of GC churn. Cloning a compact `reaktor-struct` block is a single **`memcpy` (or `mmap` `MAP_PRIVATE` CoW page fault!) taking `< 0.5 ms`**, immediately readable by all 5 languages!
6. **Eliminating the "IDL & DTO Translation Tax" Across Entire Engineering Organizations:**
   - Historically, polyglot teams paid a brutal dual friction tax: maintaining parallel `.proto`/`.fbs` schemas + hand-written `Entity ↔ ProtoDTO ↔ DomainModel ↔ ViewState` mappers in 4–5 languages, where every new field touched 8 files and invited silent field-mapping bugs (the exact bug that opened the `reaktor-struct` paper!).
   - With Kotlin `@Struct` + K2 FIR/IR + KSP2, **one idiomatic `@Struct data class` IS the in-memory layout, the `@JvmRecord` value type, the FFI ABI, the `mmap` disk format, the wire protocol, and the C++/TS/Static Hermes/Python/C# native binding** — eliminating entire layers of DTO boilerplate and serialization bugs simultaneously.
