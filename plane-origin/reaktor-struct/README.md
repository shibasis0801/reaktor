# reaktor-struct

One record layout for memory, foreign calls, and the wire. A record is a row of typed fields at fixed offsets, laid
out as a C compiler lays out a struct, so C++, Kotlin Multiplatform, TypeScript, Static Hermes, Python, and C# read
and write the same bytes in place.

> **ABI Stability:** See [`ABI_STABILITY.md`](ABI_STABILITY.md) for the normative Rev 4 / 4.1 wire layout, 64-byte header offsets, `V1`–`V15` verifier contract, `@Tag` & `WireOffer` N-1 evolution rules, cross-language layout oracle, and stability tiers.

## Rev 4.1 admission and storage

`BlockTemplate.admit` verifies a private snapshot and returns a `VerifiedImage` for the requested root shape ID. Remote admission requires the canonical image digest and recomputes the parsed shape fingerprints (V15). Local-file admission accepts legacy images with no digest. Both check ownership, shape depth, row padding, and strictly sorted UTF-8 map keys. Use `VerifiedImage.arrayLength(ref, elemSize)` before allocating from an array reference.

`ReaktorStructFormat` encodes enums with explicit, unique `@Tag` values when every entry declares one. Untagged enums retain their ordinal encoding. Custom codecs can use `EnumTags` to look up the same stable identities.

`RsDelta` reads both the existing fixed-size RSDLTA01 patches and the variable-size [RSDLTA02 format](../reaktor-rffi/README.md#rsdlta02). `ChunkDigest` stores independent SHA-256/128 leaves for 64 KiB chunks in an `RSCHNK01` sidecar. Parallel readers can verify individual leaves. Updates can reuse untouched leaves by supplying all changed byte ranges to `rehashTouched`. The sidecar is separate from the canonical image digest.

A `LayerRoot` owns an immutable `.rstruct` image. Numeric rows use direct 64-bit keys for sparse layers
or 16/32-bit dictionary indices for repeated targets. `buildNamed` interns addresses and unit paths,
checks the full address on SHA-256 prefix hits, and uses `coveredPaths` to delete files with no new rows.
Admission checks offsets, ordinals, masks and Bloom words. Queries return read-only views over the admitted image.

Use one key format per `StackManifest`. Append a complete replacement for each changed path or pass explicit
`removed` addresses. The newest definition wins, including deletions. Appending a ninth layer merges the smallest
adjacent pair by encoded size. Partial merges retain masks for older layers. `flatten()` emits only live rows.

### Streaming verified images

Use one `BlockStream(session, callId, rootShapeId)` per open RFH1 stream. `item(next, base)` uses RSDLTA02
only when both peers negotiated `RS_DELTA`, the peer has confirmed the base and the patch is smaller.
Pass the confirmed base explicitly. Call `item(next)` to send a full image for initial sync or recovery.
Null indicates insufficient send credit. The transport owns ordered acknowledgements and resync requests.

Feed the session's delivered frame to `accept(event)`. For layers, use
`accept(event) { LayerRoot.admit(it) }` to check the schema and index before replacing `retained`.
Rejecting a frame leaves the prior snapshot and all its borrows intact. The receiver enforces the
negotiated frame size and the configured image limits independently.

`VerifiedImage.patched(delta)` also works with fixed-size RSDLTA01. The receiver reuses unchanged
64 KiB leaves and exposes the number actually hashed as `chunks.hashedChunkCount`. The full-image
digests required by the delta and remote block formats are still checked.

## Tagged records and minor negotiation

Give every property of a tagged serializable record a distinct positive `@Tag` and keep its serial name stable.
Retain a tag when renaming a field and never recycle it. Use a default for fields added to a newer reader.
`ReaktorStructFormat` reserves a presence bit for each nullable or defaulted property even when a value is absent.
A null value in a declared nullable slot remains distinct from a field missing in the previous schema.

Kotlin `taggedShape` and C++ `tagged_shape` encode tags as `#` and eight lowercase hexadecimal digits in the
Rev 4 field directory. Sort by tag, number optional bits in that order, then pack by descending alignment with
tag order breaking ties. Untagged generated records retain their declaration order for alignment ties. The
compiler and KSP fixture checks compare row size, offsets and available fingerprints against the runtime.
Producers of tagged generated records must supply these same wire keys and order.

Exchange `WireOffer` values before choosing a builder. The highest shared supported minor selects the feature
intersection and must cover both required masks. Rev 4.0 supports the digest, and Rev 4.1 also supports the
string intern pool. The default offer requires the digest. Admit the resulting image through the negotiated
profile to reject a change of minor, feature bits, length or canonical shape identity.

## Architecture

`reaktor-struct` is a single `plane-origin` module combining Core A (C++23) and Core B (Kotlin Multiplatform) under
one `src/` tree (mirroring `reaktor-flexbuffer`), paired with two reusable Origin compiler modules:

- **`plane-origin/reaktor-struct`** (`:reaktor-struct`): Dual-core runtime (`src/commonMain/cpp` +
  `src/commonMain/kotlin`, plus `jvmMain`, `androidMain`, `iosMain`, `jsMain` direct memory backends) and standard
  Dependeasy `CMakeLists.txt` (`ReaktorStruct` native library).
- **`plane-origin/reaktor-ksp`** (`:reaktor-ksp`): General-purpose Reaktor KSP2 symbol processor module; its `struct/`
  package emits Kotlin zero-copy `Schema`/`View`/`Ref`/`ArrayView`/`Codec`/`@JvmRecord Snapshot` plus polyglot C++23,
  TypeScript, Static Hermes, C#, and Python bindings.
- **`plane-origin/reaktor-compiler-plugin`** (`:reaktor-compiler-plugin`): General-purpose Reaktor Kotlin K2 FIR/IR
  compiler plugin; its `struct/` passes synthesize `@JvmRecord` + `java.lang.Record` on immutable `@Struct data class`
  declarations on JVM (skipping mutable `var` structs) and lower `Str16.eqConst(buf, off, "<lit>")` to compile-time
  64-bit word constants (`Str16.eqWords`).

## Source layout

```
reaktor-struct/
├── build.gradle.kts                 # Single Dependeasy library (Targets.All + native ReaktorStruct + KSP + K2 plugin)
├── CMakeLists.txt                   # Standard Dependeasy native entrypoint
├── spec/                            # rev4.spec.json + gen_spec.py (emits C++23, KMM, and KSP wire constants)
├── parity/                          # run_parity.py (SHA-256 parity, 1,024-case fuzzing, C++23 interop)
├── src/
│   ├── commonMain/
│   │   ├── cpp/                     # Core A (C++23): include/reaktor_struct/, crypto/, schema/, wire/, evolution/, delta/, simd/, abi/
│   │   └── kotlin/.../struct/       # Core B (KMM):   StructAnnotations.kt, spec/, memory/, crypto/, schema/, wire/, evolution/, delta/
│   ├── jvmMain/kotlin/.../struct/   # VarHandle + JDK 22+/25 FFM MemorySegment + KmmParityMain
│   ├── androidMain/kotlin/.../      # API-26+ safe little-endian accessors
│   ├── iosMain/kotlin/.../          # Kotlin/Native LLVM getLongAt/setLongAt intrinsics
│   ├── jsMain/kotlin/.../           # 32-bit-half ops avoiding boxed Longs
│   ├── commonTest/
│   │   ├── cpp/                     # CMakeLists.txt, ReaktorStructTest.cpp, ParityCli.cpp
│   │   └── kotlin/.../struct/       # CryptoAndUtf8Test, VerifierRulesTest, EvolutionAndCompactionTest, DeltaAndInternPoolTest
│   └── jvmTest/kotlin/.../struct/   # StructTestModels (@Struct) + CompilerAndKspEndToEndTest
├── bench/                           # 6-platform x 5-language benchmarks
└── formal/                          # Tier A Lean 4 (15 theorems) + TLA+ seqlock proofs (see formal/README.md)
```

## Formal verification

`reaktor-struct` is a **Tier A** full-sandwich module (Lean 4 + TLA+). See [`formal/README.md`](formal/README.md) for verified invariants, Bond 1/2 hooks, and `python3 formal/check.py --lint --module reaktor-struct`.

## Build and verify

### 1. Regenerate wire constants (C++23, KMM, and KSP)
```sh
python3 plane-origin/reaktor-struct/spec/gen_spec.py
```

### 2. Integrated Reaktor Gradle build & tests
```sh
./gradlew :reaktor-compiler-plugin:jar :reaktor-ksp:jar \
  :reaktor-struct:jvmTest :reaktor-struct:testDebugUnitTest :reaktor-struct:jsNodeTest \
  :reaktor-struct:compileKotlinIosArm64 :reaktor-struct:iphonesimulatorCMake
```

### 3. Host C++23 tests (Release + ASan/UBSan) and cross-core parity gate
```sh
cmake -S plane-origin/reaktor-struct/src/commonTest/cpp -B build/rs_cpp_release -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build/rs_cpp_release -j && ./build/rs_cpp_release/test_reaktor_struct

cmake -S plane-origin/reaktor-struct/src/commonTest/cpp -B build/rs_cpp_asan -G Ninja -DCMAKE_BUILD_TYPE=Debug -DREAKTOR_STRUCT_ASAN=ON
cmake --build build/rs_cpp_asan -j && ./build/rs_cpp_asan/test_reaktor_struct

python3 plane-origin/reaktor-struct/parity/run_parity.py \
  --cpp-cli build/rs_cpp_release/rs_parity_cli \
  --kmm-cp "plane-origin/reaktor-struct/build/libs/reaktor-struct-jvm.jar:<path-to-kotlin-stdlib.jar>" \
  --ksp-cpp-dir plane-origin/reaktor-struct/build/generated/ksp/jvm/jvmTest/resources/polyglot/cpp \
  --cpp-include plane-origin/reaktor-struct/src/commonMain/cpp/include \
  --cpp-lib build/rs_cpp_release/libreaktor_struct.a \
  --fuzz-count 1000
```
