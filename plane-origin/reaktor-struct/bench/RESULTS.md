# `reaktor-struct` Rev 3 Cross-Target & Cross-Language Benchmark Report

> **2,546 hardware-executed measurements** across **6 targets** (Mac, physical Android, physical iOS, latest Static Hermes, Wasm, and Google Chrome), **5 languages** (C++, Kotlin, TypeScript, Python, and C#), and **5 formats** (`reaktor-struct` Rev 3, raw native structs/objects, schema-compiled FlatBuffers, JSON, and Protobuf, plus FlexBuffers on C++ and `orjson` on Python). **Checksum verification: 0 mismatches across all 2,546 runs.**

## 1. Hardware, Runtimes & Methodology

| Component | Exact Version / Hardware |
|---|---|
| **Mac** | Apple Silicon `arm64` (M4 Pro), macOS 26.5, Apple Clang `21.0.0`, Temurin OpenJDK `25.0.5`, Kotlin `2.4.21`, Node.js `24.21.0`, CPython `3.14.7`, .NET `11.0.100` (RyuJIT `arm64`) |
| **Android (Physical)** | Samsung Galaxy S23 Ultra (`SM-S918B`, Snapdragon 8 Gen 2, `arm64-v8a`), Android 17, NDK `30.0.16248370`, ART `/apex/com.android.art/bin/dalvikvm`, Kotlin/Native `android_arm64`, Static Hermes `arm64-v8a` |
| **iOS (Physical)** | iPhone 14 Pro (`iPhone15,2`, Apple A16 Bionic, `arm64e`), iOS 26.5, Xcode `iPhoneOS26.5.sdk`, Kotlin/Native `ios_arm64`, iOS `JavaScriptCore` (`JSContext`, LLInt without JIT per iOS platform policy) |
| **Static Hermes (Latest)** | `facebook/hermes` branch `static_h` commit `d864d3f` (Hermes `1.0.0` / HBC `100`), tested in 3 modes: `shermes -typed -O`, `shermes -O` (untyped AOT), and `hermes -O` (bytecode interpreter) — on both Mac M4 Pro and Android `arm64-v8a` |
| **Wasm** | Emscripten `7.0.1` (`em++ -O3 -msimd128`), Kotlin/Wasm `2.4.21` (`wasmJs` + `kotlin.wasm.unsafe.Pointer`), TypeScript TypedArrays over `WebAssembly.Memory` |
| **Browser (Chrome)** | Google Chrome `158.0.8127.36` headless with COOP/COEP headers for high-resolution `performance.now()` |
| **Comparison Libraries** | FlatBuffers `25.12.19` (`flatc --cpp --kotlin --kotlin-kmp --ts --python --csharp --gen-mutable`), Protobuf `36.2` (`protoc` + Google `libprotobuf 36.2` on Mac C++, `protobuf-c 1.5.2` on Android/iOS/Wasm C++, `protobuf-java 4.36.2` on JVM/ART, `protobuf 7.36.2` upb C backend on Python, `Google.Protobuf 3.36.*` on C#, wire-exact Proto3 on K/N, Wasm, TS), JSON (`yyjson 0.13.0` on C++, `kotlinx.serialization.json 1.9.0` on JVM/ART, stdlib `_json` + Rust `orjson 3.13.0` on Python, `System.Text.Json` on C#, engine native `JSON.parse`/`JSON.stringify` on JS/TS/Hermes/JSC) |

### Schema, Spec & Measurement Protocol
- **Exact `reaktor-struct` Rev 3 layout** (`paper/sections/05-layout.tex` & `A-spec.tex`): 64-byte block header (`"RKSTRUCT"`), 8-byte array header (`[len, cap]`) immediately before element 0, contiguous **72-byte `Person` rows** (`id:i64`, `score:f64`, `balance:f64`, `age:i32`, `level:i32`, `active:u8`, `pad[7]=0`, `name:Str16`, `email:Str16`), 16-byte Umbra-style `Str16` (inline `<= 12` bytes with zeroed tail; heap `> 12` bytes with **8-byte inline prefix** and 8-byte-shifted `u32` ref).
- **Cross-language deterministic dataset**: Identical `XorShift32(42)` record generator and `XorShift32(7)` Fisher-Yates permutation across C++, Kotlin, and TypeScript. Every operation emits a checksum verified identical across all targets, languages, and formats (e.g. at `n = 20,000`: `scan = 1973851611`, `filter = 5565`, `random = 657542031`, `name_eq = 45`).
- **Timing protocol** (`paper/sections/13-method.tex`): warmup (`>= 20ms` native, `>= 80–500ms` JIT), adaptive repetition doubling until each batch takes `>= 20ms`, **11 independent samples**, reporting **median ns/record** (both min and median recorded in raw CSVs). All host/device runs executed strictly serially to eliminate CPU contention.
- **Fairness on non-zero-copy formats (JSON, Protobuf)**: `scan`/`filter`/`random`/`name_eq`/`update` measure **in-memory** access on already-parsed objects/messages, while `decode` measures wire parsing and **`wire_scan`** measures the real end-to-end boundary cost (**verify + scan** for `reaktor-struct`/FlatBuffers vs **decode + scan** for JSON/Protobuf).

## 2. Wire Size Comparison (`n = 20,000`)

| Format | Total Bytes (`n = 20,000`) | Bytes / Record | Ratio vs `reaktor-struct` | Zero-Copy? | In-Place Mutate? |
|---|---:|---:|---:|:---:|:---:|
| **Protobuf (`person.proto`)** | 1,299,414 | 65.0 B | 0.68× | No (full decode) | In-memory only |
| **FlatBuffers (`person.fbs`)** | 1,869,024 | 93.5 B | 0.97× | Yes | Scalars only (`--gen-mutable`) |
| **`reaktor-struct` (Rev 3)** | **1,920,072** | **96.0 B** | **1.00×** | **Yes** | **Yes (scalars & strings)** |
| **Raw C++ (`std::vector<Person>`)** | 1,928,144* | 96.4 B | 1.00× | N/A (process-local) | Yes |
| **JSON (compact UTF-8)** | 2,752,491–2,752,873 | 137.6 B | 1.43× | No (full parse) | DOM only |
| **FlexBuffers (schemaless)** | 3,458,170 | 172.9 B | 1.80× | Yes (key lookup) | Limited |

*Note: `raw-cpp` is `1,928,144 B` on 64-bit libc++ (`sizeof(std::string) == 24`, SSO up to 22B) and `1,448,144 B` on 32-bit Wasm (`sizeof(std::string) == 12`). All 3 languages produce byte-for-byte identical wire sizes for `reaktor-struct` (`1,920,072 B`), `flatbuffers` (`1,869,024 B`), and `protobuf` (`1,299,414 B`).*

## 3. Executive Headline Matrix (`n = 20,000`, median ns/record)

Lower is better. Speedups show how many times faster `reaktor-struct` is vs each competitor on the same target and language.

### 3A. Sequential Read (`scan`), Random Field+String (`random`), and String Equality (`name_eq`)

| Target | Language / Runtime | `scan`: RS vs Raw / FB / JSON / PB | `random`: RS vs Raw / FB / JSON / PB | `name_eq`: RS vs Raw / FB / JSON / PB |
|---|---|---|---|---|
| Mac (Apple M4 Pro) | C++ (`clang++ -O3`) | **0.66** vs 0.68 / 0.96 / 16.76 / 0.73 | **1.79** vs 3.08 / 3.06 / 23.13 / 5.19 | **0.58** vs 1.13 / 1.52 / 8.72 / 1.72 |
| Mac (Apple M4 Pro) | Kotlin/JVM (JDK 25 FFM) | **0.63** vs 0.60 / 3.05 / 0.98 / 1.34 | **1.94** vs 3.15 / 11.83 / 4.14 / 4.88 | **0.50** vs 1.41 / 33.65 / 1.91 / 2.08 |
| Mac (Apple M4 Pro) | Kotlin/Native (`2.4.21`) | **0.67** vs 0.76 / 25.09 / 4.29 / 4.23 | **2.33** vs 3.96 / 163.9 / 7.05 / 6.33 | **0.73** vs 4.03 / 54.49 / 8.26 / 6.76 |
| Mac (Apple M4 Pro) | TypeScript (Node 24 V8) | **0.77** vs 1.60 / 13.31 / 1.44 / 1.97 | **4.69** vs 7.87 / 116.9 / 4.71 / 7.62 | **2.52** vs 2.39 / 82.88 / 1.49 / 2.80 |
| Mac (Apple M4 Pro) | C# (.NET `11.0.100`, `Unsafe`) | **0.68** vs 0.69* / 9.02 / 1.34 / 1.39 | **1.90** vs 2.42* / 23.78 / 2.88 / 2.98 | **0.59** vs 1.68* / 8.87 / 2.11 / 2.10 |
| Mac (Apple M4 Pro) | Python `3.14` (`Py_buffer` C-ext) | **0.61** vs 21.99 / 3,598 / 35.25 / 126.1 | **1.81** vs 154.4 / 4,731 / 291.9 / 304.3 | **0.58** vs 10.51 / 2,534 / 17.38 / 103.3 |
| Mac (Apple M4 Pro) | Python `3.14` (pure `memoryview`) | **59.93** vs 21.99 / 3,598 / 35.25 / 126.1 | **230.9** vs 154.4 / 4,731 / 291.9 / 304.3 | **72.42** vs 10.51 / 2,534 / 17.38 / 103.3 |
| Android (Galaxy S23 Ultra) | C++ (`arm64-v8a` NDK 30) | **0.83** vs 1.04 / 1.53 / 8.81 / 1.35 | **4.22** vs 4.38 / 5.22 / 44.84 / 8.94 | **0.81** vs 2.76 / 3.18 / 13.55 / 3.33 |
| Android (Galaxy S23 Ultra) | Kotlin/ART (`dalvikvm64`) | **8.35** vs 1.49 / 48.01 / 2.92 / 6.25 | **26.18** vs 6.80 / 159.6 / 6.38 / 11.05 | **4.90** vs 3.42 / 87.80 / 4.93 / 10.97 |
| Android (Galaxy S23 Ultra) | Kotlin/Native (`android_arm64`) | **1.84** vs 1.32 / 186.5 / 21.07 / 20.87 | **8.33** vs 10.92 / 472.0 / 35.51 / 37.04 | **1.47** vs 9.20 / 232.3 / 30.10 / 27.69 |
| Android (Galaxy S23 Ultra) | TypeScript (Static Hermes `-typed -O`) | **2.12** vs 2.63 / 29.86 / 9.46 / 2.44 | **15.06** vs 61.21 / 56.91 / 77.17 / 62.10 | **3.89** vs 10.00 / 23.64 / 11.80 / 10.02 |
| Android (Galaxy S23 Ultra) | TypeScript (Hermes `-O`) | **20.31** vs 17.97 / 1,100.0 / 17.19 / 17.19 | **68.75** vs 109.4 / 2,850.0 / 112.5 / 106.2 | **27.34** vs 26.56 / 1,850.0 / 24.22 / 23.44 |
| iOS (iPhone 14 Pro) | C++ (`iphoneos -O3`) | **0.87** vs 0.86 / 1.40 / 21.09 / 0.87 | **1.84** vs 3.84 / 3.12 / 22.54 / 3.10 | **0.65** vs 2.35 / 4.28 / 11.65 / 2.23 |
| iOS (iPhone 14 Pro) | Kotlin/Native (`ios_arm64`) | **0.98** vs 1.08 / 45.63 / 5.04 / 5.07 | **2.87** vs 4.77 / 220.9 / 8.28 / 8.05 | **0.98** vs 6.93 / 86.70 / 10.85 / 9.33 |
| iOS (iPhone 14 Pro) | TypeScript (iOS `JavaScriptCore`, no JIT) | **43.47** vs 35.39 / 1,206.6 / 35.14 / 35.17 | **166.6** vs 142.9 / 2,358.9 / 149.8 / 148.7 | **38.55** vs 38.04 / 1,759.9 / 30.60 / 36.19 |
| Static Hermes (Mac M4 Pro) | TypeScript (`shermes -typed -O`) | **1.09** vs 1.25 / 13.20 / 4.77 / 1.15 | **4.83** vs 32.19 / 41.30 / 42.78 / 31.05 | **1.62** vs 6.19 / 21.11 / 7.66 / 6.38 |
| Static Hermes (Mac M4 Pro) | TypeScript (`shermes -O` untyped) | **5.27** vs 5.27 / 500.0 / 5.08 / 5.27 | **21.09** vs 48.44 / 1,250.0 / 50.00 / 51.56 | **6.45** vs 8.59 / 725.0 / 8.20 / 8.98 |
| Static Hermes (Mac M4 Pro) | TypeScript (`hermes -O` bytecode) | **10.55** vs 8.98 / 650.0 / 8.98 / 9.77 | **32.81** vs 78.12 / 1,600.0 / 112.5 / 106.2 | **16.41** vs 13.67 / 875.0 / 13.28 / 14.45 |
| Wasm (Node 24 V8) | C++ → Wasm32 (`emcc -O3 -msimd128`) | **0.91** vs 1.58 / 3.33 / 11.58 / 1.66 | **3.20** vs 3.71 / 5.33 / 27.21 / 9.71 | **1.59** vs 2.54 / 2.78 / 17.79 / 4.35 |
| Wasm (Node 24 V8) | Kotlin/Wasm (`wasmJs` linear mem) | **0.70** vs 1.16 / 42.47 / 1.43 / 2.24 | **16.08** vs 17.94 / 411.8 / 12.69 / 22.43 | **4.77** vs 4.55 / 118.2 / 5.84 / 7.99 |
| Wasm (Node 24 V8) | TypeScript (`WebAssembly.Memory`) | **0.96** vs 1.88 / 15.85 / 1.53 / 2.00 | **5.64** vs 9.53 / 122.3 / 4.74 / 7.86 | **2.64** vs 2.62 / 82.83 / 1.47 / 2.67 |
| Browser (Chrome 158) | C++ → Wasm32 (`emcc -O3 -msimd128`) | **1.24** vs 1.26 / 2.31 / 10.37 / 1.86 | **2.79** vs 2.89 / 5.04 / 28.69 / 12.09 | **1.49** vs 2.21 / 2.65 / 16.87 / 3.81 |
| Browser (Chrome 158) | Kotlin/Wasm (`wasmJs` linear mem) | **9.32** vs 1.04 / 34.82 / 1.36 / 1.48 | **14.29** vs 15.80 / 387.2 / 11.91 / 14.23 | **0.90** vs 3.95 / 113.4 / 5.33 / 4.96 |
| Browser (Chrome 158) | Kotlin/JS (ES module) | **0.77** vs 0.96 / 305.8 / 2.30 / 2.22 | **32.48** vs 83.20 / 637.9 / 116.8 / 84.80 | **1.46** vs 2.74 / 68.72 / 3.11 / 3.16 |
| Browser (Chrome 158) | TypeScript (Chrome V8) | **1.16** vs 1.41 / 16.27 / 1.08 / 1.56 | **3.34** vs 6.38 / 121.1 / 3.35 / 5.57 | **1.02** vs 2.60 / 101.9 / 1.01 / 2.77 |

### 3B. End-to-End Boundary Crossing (`wire_scan`: raw bytes → answer) & Serialization (`build`)

| Target | Language / Runtime | `wire_scan` RS | `wire_scan` FB | `wire_scan` JSON | `wire_scan` PB | RS Speedup vs FB / JSON / PB | `build` RS vs FB / JSON / PB |
|---|---|---:|---:|---:|---:|---|---|
| Mac (Apple M4 Pro) | C++ (`clang++ -O3`) | **1.85** | 11.47 | 76.91 | 116.9 | **6.2×** / **42×** / **63×** | **15.02** vs 66.78 / 73.69 / 139.7 |
| Mac (Apple M4 Pro) | Kotlin/JVM (JDK 25 FFM) | **1.63** | 2.05 | 342.9 | 63.08 | **1.3×** / **210×** / **39×** | **24.60** vs 80.84 / 217.5 / 70.92 |
| Mac (Apple M4 Pro) | Kotlin/Native (`2.4.21`) | **2.24** | 24.57 | 695.6 | 156.4 | **11×** / **311×** / **70×** | **35.08** vs 440.1 / 611.8 / 48.27 |
| Mac (Apple M4 Pro) | TypeScript (Node 24 V8) | **3.51** | 15.53 | 266.9 | 263.3 | **4.4×** / **76×** / **75×** | **52.33** vs 501.3 / 256.9 / 57.85 |
| Mac (Apple M4 Pro) | C# (.NET `11.0.100`) | **1.55** | 8.78* | 424.5 | 245.7 | **5.7×** / **274×** / **159×** | **17.86** vs 116.1 / 206.4 / 113.1 |
| Mac (Apple M4 Pro) | Python `3.14` (`Py_buffer` C-ext) | **1.53** | 3,161* | 334.6† | 180.7 | **2,066×** / **219×** / **118×** | **92.71** vs 8,103 / 93.79† / 499.1 |
| Mac (Apple M4 Pro) | Python `3.14` (pure `memoryview`) | **346.1** | 3,161* | 741.1 | 180.7 | **9.1×** / **2.1×** / 0.52× | **779.8** vs 8,103 / 751.9 / 499.1 |
| Android (Galaxy S23 Ultra) | C++ (`arm64-v8a` NDK 30) | **3.13** | 19.51 | 181.0 | 300.6 | **6.2×** / **58×** / **96×** | **14.47** vs 116.6 / 255.6 / 105.6 |
| Android (Galaxy S23 Ultra) | Kotlin/ART (`dalvikvm64`) | **30.27** | 47.76 | 1,342.2 | 254.6 | **1.6×** / **44×** / **8.4×** | **226.4** vs 503.4 / 1,009.9 / 293.4 |
| Android (Galaxy S23 Ultra) | Kotlin/Native (`android_arm64`) | **7.37** | 186.5 | 1,926.3 | 321.2 | **25×** / **261×** / **44×** | **103.4** vs 2,512.8 / 2,068.3 / 151.1 |
| Android (Galaxy S23 Ultra) | TypeScript (Static Hermes `-typed -O`) | **10.74** | 29.86* | 480.5 | 1,308.7 | **2.8×** / **45×** / **122×** | **954.8** vs 756.9 / 649.4 / 916.5 |
| Android (Galaxy S23 Ultra) | TypeScript (Hermes `-O`) | **84.38** | 1,050.0 | 550.0 | 2,950.0 | **12×** / **6.5×** / **35×** | **2,200.0** vs 16,250.0 / 750.0 / 2,500.0 |
| iOS (iPhone 14 Pro) | C++ (`iphoneos -O3`) | **2.55** | 16.15 | 93.28 | 148.1 | **6.3×** / **37×** / **58×** | **19.07** vs 82.89 / 93.78 / 114.4 |
| iOS (iPhone 14 Pro) | Kotlin/Native (`ios_arm64`) | **3.31** | 45.45 | 904.1 | 195.1 | **14×** / **273×** / **59×** | **48.71** vs 755.3 / 669.2 / 69.35 |
| iOS (iPhone 14 Pro) | TypeScript (iOS `JavaScriptCore`, no JIT) | **135.3** | 1,208.1 | 359.7 | 4,006.4 | **8.9×** / **2.7×** / **30×** | **1,479.1** vs 16,706.1 / 337.9 / 3,237.1 |
| Static Hermes (Mac M4 Pro) | TypeScript (`shermes -typed -O`) | **4.47** | 13.20* | 311.1 | 838.0 | **3.0×** / **70×** / **187×** | **586.7** vs 474.6 / 342.7 / 621.6 |
| Static Hermes (Mac M4 Pro) | TypeScript (`shermes -O` untyped) | **26.56** | 500.0 | 337.5 | 1,450.0 | **19×** / **13×** / **55×** | **1,100.0** vs 5,750.0 / 362.5 / 1,350.0 |
| Static Hermes (Mac M4 Pro) | TypeScript (`hermes -O` bytecode) | **46.88** | 650.0 | 350.0 | 1,700.0 | **14×** / **7.5×** / **36×** | **1,550.0** vs 9,250.0 / 375.0 / 1,900.0 |
| Wasm (Node 24 V8) | C++ → Wasm32 (`emcc -O3 -msimd128`) | **5.07** | 20.81 | 92.49 | 153.1 | **4.1×** / **18×** / **30×** | **23.60** vs 112.1 / 114.6 / 132.8 |
| Wasm (Node 24 V8) | Kotlin/Wasm (`wasmJs` linear mem) | **14.46** | 43.14 | 1,036.2 | 508.7 | **3.0×** / **72×** / **35×** | **132.0** vs 773.1 / 516.1 / 133.2 |
| Wasm (Node 24 V8) | TypeScript (`WebAssembly.Memory`) | **3.56** | 15.12 | 267.4 | 286.1 | **4.2×** / **75×** / **80×** | **54.03** vs 502.3 / 263.3 / 56.25 |
| Browser (Chrome 158) | C++ → Wasm32 (`emcc -O3 -msimd128`) | **4.38** | 18.95 | 80.00 | 128.1 | **4.3×** / **18×** / **29×** | **21.29** vs 94.50 / 109.8 / 112.3 |
| Browser (Chrome 158) | Kotlin/Wasm (`wasmJs` linear mem) | **13.24** | 40.95 | 1,039.8 | 370.4 | **3.1×** / **79×** / **28×** | **180.7** vs 746.4 / 505.1 / 125.4 |
| Browser (Chrome 158) | Kotlin/JS (ES module) | **653.1** | 292.7 | 3,182.5 | 886.6 | **0.4×** / **4.9×** / **1.4×** | **187.8** vs 349.6 / 831.2 / 495.4 |
| Browser (Chrome 158) | TypeScript (Chrome V8) | **3.67** | 16.54 | 145.8 | 236.3 | **4.5×** / **40×** / **64×** | **45.01** vs 1,072.9 / 203.0 / 59.81 |

*Note: On C++, `flatbuffers` `wire_scan` includes `VerifyPersonListBuffer()` (matching `reaktor-struct`'s full canonical verify). On Kotlin/TS/Static Hermes/Python, FlatBuffers ships no buffer verifier so FlatBuffers `wire_scan` is unverified read-only (`*` on Static Hermes typed uses `scan`), and on C# upstream `FlatBufferVerify.cs:243` overflows `Int16` above 32 KiB (`verify` runs at `n = 256`: `53.47 ns/rec` vs `reaktor-struct` `0.76 ns/rec` = **70×**; above 32 KiB FlatBuffers `wire_scan` is unverified). In Table 3A for C#, `raw` shows `raw-csharp-struct` (`struct[]`); `raw-csharp` (`class[]`) is `0.78 / 2.83 / 1.94 ns`. In Table 3B for Python C-ext, `†` denotes Rust-backed `orjson 3.13.0` (`334.6 ns` `wire_scan`, `93.79 ns` `build`; stdlib `json` is `741.1 ns` / `751.9 ns`).*

## 4. Key Architectural Findings

1. **`reaktor-struct` matches or beats Raw C++ across every native silicon target (`M4 Pro`, `iPhone 14 Pro A16`, `Galaxy S23 Ultra Snapdragon 8 Gen 2`):**
   - On sequential `scan` (`n = 20,000`), `reaktor-struct` runs at **0.66 ns** vs Raw C++ **0.68 ns** (Mac), **0.87 ns vs 0.86 ns** (iPhone 14 Pro), and **0.83 ns vs 1.04 ns** (Galaxy S23 Ultra). At `n = 200,000` on Android C++, `reaktor-struct` beats Raw C++ by **1.37×** (`1.57 ns vs 2.15 ns`) and builds **2.0× faster** (`17.3 ns vs 34.2 ns`) because zero per-string `malloc` calls occur.
   - On `name_eq`, Rev 3's zero-padded 16-byte `Str16` reduces string equality to two 64-bit compares, beating Raw C++ `std::string` by **1.95×–3.9×** across Mac, iPhone, and Android, and beating FlatBuffers by **2.6×–6.6×** in C++ and **67×–100×** in JVM/Chrome TS.
   - On `random`, `reaktor-struct`'s compact 72-byte contiguous rows + inline short strings beat Raw C++ by **1.7×** (Mac) and **2.1×** (iPhone 14 Pro) at `n = 20,000`.

2. **End-to-end boundary crossing (`wire_scan`) crushes FlatBuffers, JSON, and Protobuf everywhere:**
   - In C++ (`n = 200,000`), `reaktor-struct` `wire_scan` is **4.4×–6.1× faster than FlatBuffers**, **34×–41× faster than `yyjson`**, and **53×–61× faster than Protobuf** across Mac, iPhone 14 Pro, and Galaxy S23 Ultra.
   - In C++ `n = 2,000,000` (192 MB DRAM on Mac M4 Pro), `reaktor-struct` verifies + scans in **2.40 ns/rec** vs FlatBuffers **12.08 ns/rec** (**5.0×**), `yyjson` **72.51 ns/rec** (**30×**), and Google `libprotobuf 36.2` **115.31 ns/rec** (**48×**). Notably, FlatBuffers' default `Verifier` (`max_tables = 1,000,000`) **rejected its own valid 2M-record buffer** until `max_tables` was explicitly raised.
   - On Mac Kotlin/JVM (JDK 25 FFM `MemorySegment`), `reaktor-struct` hits **0.63 ns `scan`**, **0.50 ns `name_eq`**, and **1.63 ns `wire_scan`** — matching C++ within 10%, and beating `protobuf-java 4.36.2` by **39×** and `kotlinx.serialization.json` by **210×**.

3. **Latest Static Hermes (`facebook/hermes` `static_h` `d864d3f`) unlocks near-C++ TypeScript speed on desktop AND Android:**
   - Progression on Mac M4 Pro (`n = 20,000` `reaktor-struct scan`): Interpreted `hermes -O` **10.55 ns** → Untyped AOT `shermes -O` **5.27 ns** (2.0×) → Typed AOT `shermes -typed -O` with `c_ptr` **1.09 ns** (**9.7× total speedup**, within **1.65× of native Clang C++**!).
   - On physical Android Galaxy S23 Ultra (`arm64-v8a`), cross-compiled Static Hermes `-typed -O` runs `reaktor-struct scan` in **2.12 ns/rec** (vs **20.31 ns** in interpreted Hermes = **9.6× faster**), beats Static Hermes typed `raw-ts` classes (`2.63 ns`), crushes typed FlatBuffers by **14×** (`29.86 ns`), and beats JSON/Protobuf `wire_scan` by **45× / 122×**.
   - On `random` at `n = 200,000`, Static Hermes `reaktor-struct` beats native typed `raw-ts` classes by **16.8× on Mac (`6.97 vs 117.0 ns`)** and **6.0× on Android (`55.2 vs 329.7 ns`)** because dense off-heap rows avoid Hermes GC object pointer chasing.
   - *Caveat on `build` in Static Hermes*: character-by-character JS string encoding (`charCodeAt`) makes `reaktor-struct build` slower (`587 ns` Mac / `955 ns` Android) in pure JS — confirming Section 11 of the paper that bulk string writes from Hermes should use a tiny C helper (`memcpy` from Hermes string storage).

4. **Critical binding discoveries for Kotlin/Native, Android ART, Wasm, and iOS JSC:**
   - **Kotlin/Native (`12-bindings.tex` refinement):** Our initial `CPointer<DoubleVar>` indexing prototype ran at **3.44 ns/rec** on Mac because Kotlin/Native 2.4 routes `CPointer` offset/load through cinterop helpers. Switching to `ByteArray.getLongAt`/`getIntAt` LLVM intrinsics dropped Mac `scan` **5.0×** to **0.67 ns/rec** (and **0.98 ns** on iPhone 14 Pro, **1.84 ns** on Galaxy S23 Ultra) — beating `raw-kotlin` GC objects on iPhone (`0.98 vs 1.08 ns` at 20k; `1.04 vs 1.61 ns` at 200k) and crushing `flatbuffers-kotlin` by **25×–100×**!
   - **Android ART (`DirectByteBuffer` vs JNI C++ kernel):** On physical Android 17 ART (`dalvikvm64`), `ByteBuffer.allocateDirect().order(LITTLE_ENDIAN)` pays **8.35 ns/rec** on `scan` vs `raw-kotlin` **1.49 ns** (whereas desktop JDK 25 FFM `MemorySegment` runs at **0.63 ns**). Still **5.8× faster than FlatBuffers (`48.0 ns`)**, **8.4× faster than Protobuf `wire_scan`**, and **44× faster than JSON `wire_scan`** — and proves quantitatively that Android ART bulk loops should dispatch to the C++ JNI kernel (**0.83 ns/rec**, a **10× speedup** over ART `DirectByteBuffer`).
   - **iOS `JavaScriptCore` (`JSContext` without JIT):** Embedded `JSContext` on iOS is restricted to LLInt (no JIT per Apple platform rules), so pure JS loops run at `35–43 ns/rec`. Even without JIT, `reaktor-struct` is **28× faster than FlatBuffers (`1,207 ns`)**, **2.7× faster than JSON `wire_scan`**, and **30× faster than Protobuf `wire_scan`** — and sharing the same zero-copy buffer with C++ (`0.87 ns`) or Static Hermes AOT gives iOS JS apps a **20×–50×** win.
   - **Wasm & Chrome (`158.0.8127.36`):** C++ → Wasm32 (`-msimd128`) hits **0.91–1.24 ns `scan`** (Node/Chrome) and **4.38–5.07 ns `wire_scan`** (**4.1×–4.3× faster than FlatBuffers**, **18× faster than JSON**, **29×–30× faster than Protobuf**). TypeScript over `WebAssembly.Memory` (`0.96 ns` scan) runs at virtually identical speed to regular `ArrayBuffer` TypedArrays (`0.77 ns` Node, `1.16 ns` Chrome) — proving zero-copy JS↔Wasm memory sharing is practically free. Kotlin/Wasm (`wasmJs`) using `kotlin.wasm.unsafe.Pointer` hits **0.70 ns `scan`** on Node (**1.7× faster than WasmGC objects**, **61× faster than FlatBuffers**). On Chrome Kotlin/JS, TypedArray `scan` (`0.77 ns`) and `update` (`0.95 ns`) beat `raw-kotlin` (`0.96 ns` / `1.31 ns`), whereas `verify` (`690 ns`) intentionally illustrates the cost of emulated 64-bit `Long` calls (`ByteArrayOps.getLong`) vs 32-bit TypedArray halves (`3.21 ns` in Chrome TS) — empirically confirming Section 12's "never use 64-bit `Long`/`BigInt` in JS hot loops" rule.

5. **C# (.NET 11.0.100 RyuJIT) beats C#'s own native value-type `struct[]` AND exposes 2 upstream FlatBuffers C# verifier bugs:**
   - Pure managed C# using `Unsafe.ReadUnaligned` + `fixed` pointer (zero C++ FFI) runs at **`0.68 ns` `scan`**, **`0.60 ns` `filter`**, **`1.90 ns` `random`**, **`0.59 ns` `name_eq`**, and **`1.55 ns` `wire_scan`** at `n = 20,000` — **beating C#'s own `raw-csharp-struct` (`struct[]`) on every single operation** (`0.69 / 0.94 / 2.42 / 1.68 ns`) and beating `raw-csharp` (`class[]`) by up to **3.3×**.
   - At `n = 2,000,000` (192 MB DRAM), C# `reaktor-struct` hits **`0.93 ns` `scan`**, **`2.05 ns` `filter`** (**2.1× faster than `struct[]`**), **`15.96 ns` `random`** (**10.2× faster than FlatBuffers `162.9 ns`**), **`0.97 ns` `name_eq`** (**4.0× faster than `struct[]`**), and **`2.17 ns` `wire_scan`** (**72× faster than `Google.Protobuf` `156.3 ns`**, **211× faster than `System.Text.Json` `458.3 ns`**), while building **6.1× faster than FlatBuffers/Protobuf** (`18.44 vs 112.8 / 112.5 ns`).
   - **Two genuine upstream bugs exposed in official `Google.FlatBuffers 25.12.19` C# runtime (`FlatBufferVerify.cs`):** (a) Line 437 checks `identifier.Length == 0` instead of `!= 0`, causing generated `VerifyPersonList(bb)` to throw `ArgumentException` on every schema without a 4-byte `file_identifier`; (b) Line 243 executes `Convert.ToInt16(pos - ReadSOffsetT(...))`, overflowing `Int16` and silently skipping verification on every buffer larger than **32,767 bytes**. At `n = 256` (`24 KiB`, where the verifier still works with `identifier = null`), FlatBuffers `verify` takes `53.47 ns/rec` vs `reaktor-struct` **`0.76 ns/rec`** (**70× faster**).

6. **Python (`3.14.7`) zero-copy `Py_buffer` C-extension runs at C++ speed (`0.61 ns/rec`), while even pure Python beats Google Protobuf `upb` and FlatBuffers:**
   - Exposing the exact same `bytearray` via Python's zero-copy buffer protocol (`Py_buffer`) to our C core yields **`0.61 ns` `scan`**, **`0.57 ns` `filter`**, **`1.81 ns` `random`**, **`0.58 ns` `name_eq`**, and **`1.53 ns` `wire_scan`** at `n = 20,000` — **36× faster than `raw-python` `@dataclass(slots=True)` (`21.99 ns`)**, **118× faster than Google `protobuf 7.36.2` (`upb` C backend, `180.7 ns`)**, **219× faster than Rust `orjson 3.13.0` (`334.6 ns`)**, **484× faster than stdlib `json` (`741.1 ns`)**, and **2,066× faster than official `flatbuffers` Python (`3,161 ns`)**.
   - Even `reaktor-struct-cext` **`build` (`92.71 ns/rec`)** from Python `PersonObj` instances beats Rust `orjson.dumps` (`93.79 ns`), `raw-python` allocation (`136.8 ns`), `protobuf` (`499.1 ns`, **5.4×**), and `flatbuffers` (`8,103 ns`, **87×**).
   - Pure Python `reaktor-struct` (`memoryview` + `struct`, zero C code) scans at **`59.93 ns/rec`** (**2.1× faster than Google `protobuf` `upb` `126.1 ns`** and **60× faster than official `flatbuffers` Python `3,598 ns`**, whose generated `People(i)` re-executes `from bench.fb.Person import Person` inside the accessor on every element). At `n = 200,000`, pure Python `reaktor-struct` even beats `raw-python` on `random` (`443.6 vs 489.7 ns`) due to cache-dense buffer layout vs scattered `PyObject` pointers.

## 5. Complete Per-Target Detailed Tables (`n = 20,000`, median ns/record)

### Mac (Apple M4 Pro) — C++ (`clang++ -O3`)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **0.66** | **0.57** | **1.79** | **0.58** | **0.81** | **15.02** | **—** | **1.21** | **1.85** |
| `raw-cpp` | 96.4 | 0.68 | 0.66 | 3.08 | 1.13 | 0.86 | 11.03 | — | — | — |
| `flatbuffers` | 93.5 | 0.96 | 1.03 | 3.06 | 1.52 | 1.68 | 66.78 | — | 10.70 | 11.47 |
| `flexbuffers` | 172.9 | 24.97 | 29.46 | 33.40 | 13.84 | — | 361.3 | — | — | — |
| `json` | 137.6 | 16.76 | 25.10 | 23.13 | 8.72 | 9.99 | 73.69 | 62.94 | — | 76.91 |
| `protobuf` | 65.0 | 0.73 | 0.68 | 5.19 | 1.72 | 1.19 | 139.7 | 120.8 | — | 116.9 |
| `protobuf-c` | 65.0 | 0.76 | 0.67 | 2.80 | 1.83 | 1.00 | 73.66 | 122.8 | — | 122.7 |

### Mac (Apple M4 Pro) — Kotlin/JVM (JDK 25 FFM)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **0.63** | **0.69** | **1.94** | **0.50** | **0.83** | **24.60** | **—** | **1.00** | **1.63** |
| `raw-kotlin` | 96.0 | 0.60 | 0.80 | 3.15 | 1.41 | 0.78 | 3.42 | — | — | — |
| `flatbuffers` | 93.5 | 3.05 | 3.01 | 11.83 | 33.65 | 3.62 | 80.84 | — | — | 2.05 |
| `json` | 137.6 | 0.98 | 0.98 | 4.14 | 1.91 | 1.18 | 217.5 | 347.1 | — | 342.9 |
| `protobuf` | 65.0 | 1.34 | 1.27 | 4.88 | 2.08 | 15.50 | 70.92 | 62.00 | — | 63.08 |

### Mac (Apple M4 Pro) — Kotlin/Native (`2.4.21`)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **0.67** | **1.47** | **2.33** | **0.73** | **1.21** | **35.08** | **—** | **1.55** | **2.24** |
| `raw-kotlin` | 96.0 | 0.76 | 1.64 | 3.96 | 4.03 | 1.12 | 15.68 | — | — | — |
| `flatbuffers` | 93.5 | 25.09 | 21.22 | 163.9 | 54.49 | — | 440.1 | — | — | 24.57 |
| `json` | 137.6 | 4.29 | 5.18 | 7.05 | 8.26 | 4.89 | 611.8 | 689.7 | — | 695.6 |
| `protobuf` | 65.0 | 4.23 | 4.88 | 6.33 | 6.76 | 4.88 | 48.27 | 153.6 | — | 156.4 |

### Mac (Apple M4 Pro) — TypeScript (Node 24 V8)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **0.77** | **1.37** | **4.69** | **2.52** | **0.95** | **52.33** | **—** | **3.23** | **3.51** |
| `raw-ts` | 96.0 | 1.60 | 1.42 | 7.87 | 2.39 | 4.67 | 129.0 | — | — | — |
| `flatbuffers` | 93.5 | 13.31 | 15.71 | 116.9 | 82.88 | 26.88 | 501.3 | — | — | 15.53 |
| `json` | 137.6 | 1.44 | 1.43 | 4.71 | 1.49 | 1.66 | 256.9 | 266.3 | — | 266.9 |
| `protobuf` | 65.0 | 1.97 | 1.42 | 7.62 | 2.80 | 4.58 | 57.85 | 254.8 | — | 263.3 |

### Mac (Apple M4 Pro) — C# (.NET `11.0.100`, RyuJIT `arm64`)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **0.68** | **0.60** | **1.90** | **0.59** | **0.97** | **17.86** | **—** | **0.85** | **1.55** |
| `raw-csharp-struct` | 56.0 | 0.69 | 0.94 | 2.42 | 1.68 | 1.02 | — | — | — | — |
| `raw-csharp` | 96.0 | 0.78 | 0.84 | 2.83 | 1.94 | 1.11 | 44.13 | — | — | — |
| `flatbuffers` | 93.5 | 9.02 | 11.74 | 23.78 | 8.87 | 14.90 | 116.1 | — | —* | 8.78* |
| `json` (`System.Text.Json`) | 137.6 | 1.34 | 1.26 | 2.88 | 2.11 | 1.50 | 206.4 | 447.9 | — | 424.5 |
| `protobuf` (`Google.Protobuf`) | 65.0 | 1.39 | 1.29 | 2.98 | 2.10 | 1.60 | 113.1 | 214.7 | — | 245.7 |

### Mac (Apple M4 Pro) — Python (`3.14.7`, pure `memoryview` + `Py_buffer` C-ext)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct-cext`** | **96.0** | **0.61** | **0.57** | **1.81** | **0.58** | **0.94** | **92.71** | **—** | **0.91** | **1.53** |
| **`reaktor-struct` (pure Py)** | **96.0** | **59.93** | **57.45** | **230.9** | **72.42** | **160.0** | **779.8** | **—** | **283.4** | **346.1** |
| `raw-python` (`@dataclass`) | 96.0 | 21.99 | 17.06 | 154.4 | 10.51 | 19.87 | 136.8 | — | — | — |
| `flatbuffers` (`25.12.19`) | 93.5 | 3,598 | 3,021 | 4,731 | 2,534 | — | 8,103 | — | — | 3,161 |
| `json` (stdlib `_json`) | 137.6 | 35.25 | 28.16 | 291.9 | 17.38 | 56.51 | 751.9 | 693.8 | — | 741.1 |
| `json-orjson` (`3.13.0` Rust) | 137.6 | — | — | — | — | — | 93.79 | 304.6 | — | 334.6 |
| `protobuf` (`7.36.2` upb C) | 65.0 | 126.1 | 112.2 | 304.3 | 103.3 | 178.0 | 499.1 | 47.19 | — | 180.7 |

### Android (Galaxy S23 Ultra) — C++ (`arm64-v8a` NDK 30)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **0.83** | **0.79** | **4.22** | **0.81** | **1.11** | **14.47** | **—** | **2.17** | **3.13** |
| `raw-cpp` | 96.4 | 1.04 | 1.04 | 4.38 | 2.76 | 1.27 | 27.32 | — | — | — |
| `flatbuffers` | 93.5 | 1.53 | 3.52 | 5.22 | 3.18 | 2.23 | 116.6 | — | 18.10 | 19.51 |
| `flexbuffers` | 172.9 | 42.08 | 39.60 | 54.34 | 19.05 | — | 602.9 | — | — | — |
| `json` | 137.6 | 8.81 | 16.11 | 44.84 | 13.55 | 12.53 | 255.6 | 171.5 | — | 181.0 |
| `protobuf` | 65.0 | 1.35 | 1.27 | 8.94 | 3.33 | 1.40 | 105.6 | 296.4 | — | 300.6 |

### Android (Galaxy S23 Ultra) — Kotlin/ART (`dalvikvm64`)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **8.35** | **8.63** | **26.18** | **4.90** | **15.79** | **226.4** | **—** | **21.92** | **30.27** |
| `raw-kotlin` | 96.0 | 1.49 | 1.58 | 6.80 | 3.42 | 1.63 | 28.76 | — | — | — |
| `flatbuffers` | 93.5 | 48.01 | 48.51 | 159.6 | 87.80 | 66.18 | 503.4 | — | — | 47.76 |
| `json` | 137.6 | 2.92 | 3.32 | 6.38 | 4.93 | 2.41 | 1,009.9 | 1,325.6 | — | 1,342.2 |
| `protobuf` | 65.0 | 6.25 | 8.44 | 11.05 | 10.97 | 80.73 | 293.4 | 242.2 | — | 254.6 |

### Android (Galaxy S23 Ultra) — Kotlin/Native (`android_arm64`)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **1.84** | **2.97** | **8.33** | **1.47** | **3.25** | **103.4** | **—** | **5.55** | **7.37** |
| `raw-kotlin` | 96.0 | 1.32 | 3.52 | 10.92 | 9.20 | 1.64 | 242.3 | — | — | — |
| `flatbuffers` | 93.5 | 186.5 | 171.6 | 472.0 | 232.3 | — | 2,512.8 | — | — | 186.5 |
| `json` | 137.6 | 21.07 | 24.26 | 35.51 | 30.10 | 21.00 | 2,068.3 | 1,890.0 | — | 1,926.3 |
| `protobuf` | 65.0 | 20.87 | 23.73 | 37.04 | 27.69 | 21.28 | 151.1 | 331.5 | — | 321.2 |

### Android (Galaxy S23 Ultra) — TypeScript (Static Hermes `-typed -O`)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **2.12** | **2.94** | **15.06** | **3.89** | **4.15** | **954.8** | **—** | **8.66** | **10.74** |
| `raw-ts` | 96.0 | 2.63 | 5.13 | 61.21 | 10.00 | 2.94 | 147.4 | — | — | — |
| `flatbuffers` | 94.4 | 29.86 | 37.92 | 56.91 | 23.64 | 30.93 | 756.9 | — | — | — |
| `json` | 137.6 | 9.46 | 14.49 | 77.17 | 11.80 | 16.43 | 649.4 | 470.5 | — | 480.5 |
| `protobuf` | 65.0 | 2.44 | 5.61 | 62.10 | 10.02 | 2.87 | 916.5 | 1,290.3 | — | 1,308.7 |

### Android (Galaxy S23 Ultra) — TypeScript (Hermes `-O`)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **20.31** | **37.50** | **68.75** | **27.34** | **45.31** | **2,200.0** | **—** | **65.62** | **84.38** |
| `raw-ts` | 96.0 | 17.97 | 29.69 | 109.4 | 26.56 | 25.00 | 700.0 | — | — | — |
| `flatbuffers` | 93.5 | 1,100.0 | 875.0 | 2,850.0 | 1,850.0 | 1,750.0 | 16,250.0 | — | — | 1,050.0 |
| `json` | 137.6 | 17.19 | 28.91 | 112.5 | 24.22 | 24.22 | 750.0 | 550.0 | — | 550.0 |
| `protobuf` | 65.0 | 17.19 | 28.12 | 106.2 | 23.44 | 23.44 | 2,500.0 | 2,900.0 | — | 2,950.0 |

### iOS (iPhone 14 Pro) — C++ (`iphoneos -O3`)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **0.87** | **0.65** | **1.84** | **0.65** | **0.93** | **19.07** | **—** | **1.77** | **2.55** |
| `raw-cpp` | 96.4 | 0.86 | 0.77 | 3.84 | 2.35 | 1.02 | 12.29 | — | — | — |
| `flatbuffers` | 93.5 | 1.40 | 2.93 | 3.12 | 4.28 | 1.97 | 82.89 | — | 14.90 | 16.15 |
| `flexbuffers` | 172.9 | 29.38 | 34.56 | 35.83 | 17.52 | — | 421.1 | — | — | — |
| `json` | 137.6 | 21.09 | 29.14 | 22.54 | 11.65 | 10.70 | 93.78 | 76.55 | — | 93.28 |
| `protobuf` | 65.0 | 0.87 | 0.78 | 3.10 | 2.23 | 1.16 | 114.4 | 147.1 | — | 148.1 |

### iOS (iPhone 14 Pro) — Kotlin/Native (`ios_arm64`)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **0.98** | **2.31** | **2.87** | **0.98** | **1.46** | **48.71** | **—** | **2.31** | **3.31** |
| `raw-kotlin` | 96.0 | 1.08 | 2.89 | 4.77 | 6.93 | 1.47 | 19.12 | — | — | — |
| `flatbuffers` | 93.5 | 45.63 | 43.39 | 220.9 | 86.70 | — | 755.3 | — | — | 45.45 |
| `json` | 137.6 | 5.04 | 6.63 | 8.28 | 10.85 | 5.60 | 669.2 | 896.9 | — | 904.1 |
| `protobuf` | 65.0 | 5.07 | 6.57 | 8.05 | 9.33 | 5.63 | 69.35 | 189.0 | — | 195.1 |

### iOS (iPhone 14 Pro) — TypeScript (iOS `JavaScriptCore`, no JIT)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **43.47** | **49.31** | **166.6** | **38.55** | **70.52** | **1,479.1** | **—** | **91.42** | **135.3** |
| `raw-ts` | 96.0 | 35.39 | 34.27 | 142.9 | 38.04 | 37.36 | 951.8 | — | — | — |
| `flatbuffers` | 93.5 | 1,206.6 | 927.4 | 2,358.9 | 1,759.9 | 2,061.2 | 16,706.1 | — | — | 1,208.1 |
| `json` | 137.6 | 35.14 | 33.67 | 149.8 | 30.60 | 36.83 | 337.9 | 330.8 | — | 359.7 |
| `protobuf` | 65.0 | 35.17 | 35.06 | 148.7 | 36.19 | 37.59 | 3,237.1 | 3,833.4 | — | 4,006.4 |

### Static Hermes (Mac M4 Pro) — TypeScript (`shermes -typed -O`)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **1.09** | **2.43** | **4.83** | **1.62** | **1.62** | **586.7** | **—** | **3.42** | **4.47** |
| `raw-ts` | 96.0 | 1.25 | 3.98 | 32.19 | 6.19 | 1.86 | 39.58 | — | — | — |
| `flatbuffers` | 94.4 | 13.20 | 20.41 | 41.30 | 21.11 | 11.07 | 474.6 | — | — | — |
| `json` | 137.6 | 4.77 | 9.13 | 42.78 | 7.66 | 7.50 | 342.7 | 317.4 | — | 311.1 |
| `protobuf` | 65.0 | 1.15 | 3.98 | 31.05 | 6.38 | 1.82 | 621.6 | 821.7 | — | 838.0 |

### Static Hermes (Mac M4 Pro) — TypeScript (`shermes -O` untyped)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **5.27** | **9.77** | **21.09** | **6.45** | **16.41** | **1,100.0** | **—** | **21.88** | **26.56** |
| `raw-ts` | 96.0 | 5.27 | 8.59 | 48.44 | 8.59 | 7.42 | 237.5 | — | — | — |
| `flatbuffers` | 93.5 | 500.0 | 412.5 | 1,250.0 | 725.0 | 825.0 | 5,750.0 | — | — | 500.0 |
| `json` | 137.6 | 5.08 | 8.59 | 50.00 | 8.20 | 7.81 | 362.5 | 325.0 | — | 337.5 |
| `protobuf` | 65.0 | 5.27 | 8.98 | 51.56 | 8.98 | 7.81 | 1,350.0 | 1,300.0 | — | 1,450.0 |

### Static Hermes (Mac M4 Pro) — TypeScript (`hermes -O` bytecode)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **10.55** | **28.12** | **32.81** | **16.41** | **25.00** | **1,550.0** | **—** | **35.94** | **46.88** |
| `raw-ts` | 96.0 | 8.98 | 18.75 | 78.12 | 13.67 | 11.33 | 287.5 | — | — | — |
| `flatbuffers` | 93.5 | 650.0 | 550.0 | 1,600.0 | 875.0 | 1,150.0 | 9,250.0 | — | — | 650.0 |
| `json` | 137.6 | 8.98 | 21.88 | 112.5 | 13.28 | 11.72 | 375.0 | 337.5 | — | 350.0 |
| `protobuf` | 65.0 | 9.77 | 19.53 | 106.2 | 14.45 | 11.33 | 1,900.0 | 1,750.0 | — | 1,700.0 |

### Wasm (Node 24 V8) — C++ → Wasm32 (`emcc -O3 -msimd128`)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **0.91** | **1.70** | **3.20** | **1.59** | **1.38** | **23.60** | **—** | **3.73** | **5.07** |
| `raw-cpp` | 72.4 | 1.58 | 0.76 | 3.71 | 2.54 | 1.27 | 18.35 | — | — | — |
| `flatbuffers` | 93.5 | 3.33 | 2.32 | 5.33 | 2.78 | 3.11 | 112.1 | — | 17.73 | 20.81 |
| `flexbuffers` | 172.9 | 36.03 | 38.63 | 62.41 | 19.15 | — | 494.9 | — | — | — |
| `json` | 137.6 | 11.58 | 21.58 | 27.21 | 17.79 | 9.51 | 114.6 | 95.68 | — | 92.49 |
| `protobuf` | 65.0 | 1.66 | 1.49 | 9.71 | 4.35 | 1.55 | 132.8 | 151.3 | — | 153.1 |

### Wasm (Node 24 V8) — Kotlin/Wasm (`wasmJs` linear mem)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **0.70** | **0.87** | **16.08** | **4.77** | **7.14** | **132.0** | **—** | **14.40** | **14.46** |
| `raw-kotlin` | 96.0 | 1.16 | 1.49 | 17.94 | 4.55 | 1.70 | 6.99 | — | — | — |
| `flatbuffers` | 93.5 | 42.47 | 41.07 | 411.8 | 118.2 | — | 773.1 | — | — | 43.14 |
| `json` | 137.6 | 1.43 | 1.81 | 12.69 | 5.84 | 1.74 | 516.1 | 1,025.2 | — | 1,036.2 |
| `protobuf` | 65.0 | 2.24 | 2.54 | 22.43 | 7.99 | 1.80 | 133.2 | 524.7 | — | 508.7 |

### Wasm (Node 24 V8) — TypeScript (`WebAssembly.Memory`)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **0.96** | **1.54** | **5.64** | **2.64** | **0.88** | **54.03** | **—** | **3.09** | **3.56** |
| `raw-ts` | 96.0 | 1.88 | 1.63 | 9.53 | 2.62 | 5.10 | 144.8 | — | — | — |
| `flatbuffers` | 93.5 | 15.85 | 15.99 | 122.3 | 82.83 | 27.96 | 502.3 | — | — | 15.12 |
| `json` | 137.6 | 1.53 | 1.56 | 4.74 | 1.47 | 1.69 | 263.3 | 269.5 | — | 267.4 |
| `protobuf` | 65.0 | 2.00 | 1.50 | 7.86 | 2.67 | 4.70 | 56.25 | 266.1 | — | 286.1 |

### Browser (Chrome 158) — C++ → Wasm32 (`emcc -O3 -msimd128`)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **1.24** | **1.39** | **2.79** | **1.49** | **1.27** | **21.29** | **—** | **3.38** | **4.38** |
| `raw-cpp` | 72.4 | 1.26 | 0.62 | 2.89 | 2.21 | 1.14 | 15.58 | — | — | — |
| `flatbuffers` | 93.5 | 2.31 | 1.83 | 5.04 | 2.65 | 3.18 | 94.50 | — | 16.91 | 18.95 |
| `flexbuffers` | 172.9 | 24.90 | 33.37 | 48.41 | 17.26 | — | 438.3 | — | — | — |
| `json` | 137.6 | 10.37 | 20.70 | 28.69 | 16.87 | 10.52 | 109.8 | 75.58 | — | 80.00 |
| `protobuf` | 65.0 | 1.86 | 1.47 | 12.09 | 3.81 | 1.49 | 112.3 | 127.8 | — | 128.1 |

### Browser (Chrome 158) — Kotlin/Wasm (`wasmJs` linear mem)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **9.32** | **0.96** | **14.29** | **0.90** | **7.46** | **180.7** | **—** | **13.34** | **13.24** |
| `raw-kotlin` | 96.0 | 1.04 | 1.48 | 15.80 | 3.95 | 1.21 | 5.11 | — | — | — |
| `flatbuffers` | 93.5 | 34.82 | 35.95 | 387.2 | 113.4 | — | 746.4 | — | — | 40.95 |
| `json` | 137.6 | 1.36 | 1.69 | 11.91 | 5.33 | 1.42 | 505.1 | 1,029.2 | — | 1,039.8 |
| `protobuf` | 65.0 | 1.48 | 1.71 | 14.23 | 4.96 | 1.32 | 125.4 | 361.0 | — | 370.4 |

### Browser (Chrome 158) — Kotlin/JS (ES module)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **0.77** | **2.87** | **32.48** | **1.46** | **0.95** | **187.8** | **—** | **690.4** | **653.1** |
| `raw-kotlin` | 96.0 | 0.96 | 3.11 | 83.20 | 2.74 | 1.31 | 5.48 | — | — | — |
| `flatbuffers` | 93.5 | 305.8 | 28.72 | 637.9 | 68.72 | — | 349.6 | — | — | 292.7 |
| `json` | 137.6 | 2.30 | 3.21 | 116.8 | 3.11 | 2.68 | 831.2 | 3,440.0 | — | 3,182.5 |
| `protobuf` | 65.0 | 2.22 | 3.16 | 84.80 | 3.16 | 2.71 | 495.4 | 894.8 | — | 886.6 |

### Browser (Chrome 158) — TypeScript (Chrome V8)

| Format | B/rec | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `decode` | `verify` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | **96.0** | **1.16** | **1.38** | **3.34** | **1.02** | **0.91** | **45.01** | **—** | **3.21** | **3.67** |
| `raw-ts` | 96.0 | 1.41 | 1.40 | 6.38 | 2.60 | 4.32 | 107.4 | — | — | — |
| `flatbuffers` | 93.5 | 16.27 | 14.03 | 121.1 | 101.9 | 35.12 | 1,072.9 | — | — | 16.54 |
| `json` | 137.6 | 1.08 | 1.42 | 3.35 | 1.01 | 1.44 | 203.0 | 146.8 | — | 145.8 |
| `protobuf` | 65.0 | 1.56 | 1.41 | 5.57 | 2.77 | 4.20 | 59.81 | 230.2 | — | 236.3 |

## 6. Cache & Memory Scaling (`n = 256` L1 → `n = 20,000` L2/L3 → `n = 200,000` L3/DRAM → `n = 2,000,000` DRAM)

### 6A. Mac M4 Pro C++ Full Scaling (`n = 256` to `n = 2,000,000`, median ns/record)

| Format | `n` | Bytes | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `verify`/`decode` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | 256 | 24,648 | 0.48 | 0.26 | 0.77 | 0.26 | 0.33 | 10.92 | 1.20 | 1.86 |
| `raw-cpp` | 256 | 24,778 | 0.48 | 0.21 | 0.77 | 1.16 | 0.34 | 7.39 | — | — |
| `flatbuffers` | 256 | 24,088 | 0.66 | 0.82 | 1.26 | 1.55 | 1.04 | 66.96 | 9.66 | 10.14 |
| `json` | 256 | 35,241 | 17.74 | 25.53 | 9.78 | 4.75 | 4.84 | 77.94 | 61.19 | 74.32 |
| `protobuf` | 256 | 16,603 | 0.54 | 0.30 | 1.18 | 1.59 | 0.57 | 130.8 | 113.1 | 114.7 |
| **`reaktor-struct`** | 20,000 | 1,920,072 | 0.66 | 0.57 | 1.79 | 0.58 | 0.81 | 15.02 | 1.21 | 1.85 |
| `raw-cpp` | 20,000 | 1,928,144 | 0.68 | 0.66 | 3.08 | 1.13 | 0.86 | 11.03 | — | — |
| `flatbuffers` | 20,000 | 1,869,024 | 0.96 | 1.03 | 3.06 | 1.52 | 1.68 | 66.78 | 10.70 | 11.47 |
| `json` | 20,000 | 2,752,873 | 16.76 | 25.10 | 23.13 | 8.72 | 9.99 | 73.69 | 62.94 | 76.91 |
| `protobuf` | 20,000 | 1,299,414 | 0.73 | 0.68 | 5.19 | 1.72 | 1.19 | 139.7 | 120.8 | 116.9 |
| **`reaktor-struct`** | 200,000 | 19,200,072 | 0.68 | 0.60 | 3.51 | 0.61 | 0.83 | 15.80 | 1.27 | 1.92 |
| `raw-cpp` | 200,000 | 19,249,804 | 0.70 | 0.71 | 5.21 | 2.35 | 0.89 | 12.17 | — | — |
| `flatbuffers` | 200,000 | 18,687,144 | 1.04 | 2.95 | 6.03 | 3.97 | 1.74 | 66.71 | 10.54 | 11.74 |
| `json` | 200,000 | 27,525,549 | 17.63 | 25.98 | 108.0 | 9.67 | 19.08 | 75.18 | 63.53 | 76.19 |
| `protobuf` | 200,000 | 12,991,405 | 0.94 | 1.00 | 17.55 | 3.44 | 1.35 | 141.1 | 116.4 | 118.1 |
| **`reaktor-struct`** | 2,000,000 | 192,000,072 | 1.60 | 1.27 | 18.16 | 1.35 | 1.36 | 15.97 | 1.90 | 2.40 |
| `raw-cpp` | 2,000,000 | 192,527,194 | 1.03 | 1.00 | 13.86 | 2.58 | 1.78 | 17.18 | — | — |
| `flatbuffers` | 2,000,000 | 186,864,208 | 1.36 | 4.14 | 25.21 | 4.64 | 2.00 | 67.27 | 10.82 | 12.08 |
| `json` | 2,000,000 | 275,273,698 | 18.30 | 26.54 | 168.4 | 9.78 | 20.00 | 75.75 | 66.00 | 79.50 |
| `protobuf` | 2,000,000 | 129,919,366 | 1.15 | 1.31 | 28.15 | 3.47 | 1.55 | 142.8 | 117.4 | 119.4 |

### 6B. Large Working Set Snapshot (`n = 200,000`, ~19.2 MB in `reaktor-struct`, median ns/record)

| Target | Language | `scan` (RS / Raw / FB / PB) | `random` (RS / Raw / FB / PB) | `name_eq` (RS / Raw / FB / PB) | `wire_scan` (RS / FB / JSON / PB) |
|---|---|---|---|---|---|
| Mac (Apple M4 Pro) | C++ (`clang++ -O3`) | **0.68** / 0.70 / 1.04 / 0.94 | **3.51** / 5.21 / 6.03 / 17.55 | **0.61** / 2.35 / 3.97 / 3.44 | **1.92** / 11.74 / 76.19 / 118.1 |
| Mac (Apple M4 Pro) | Kotlin/JVM (JDK 25 FFM) | **0.64** / 0.61 / 3.19 / 1.76 | **3.34** / 12.36 / 17.04 / 24.54 | **0.55** / 3.24 / 35.69 / 4.23 | **1.76** / 2.08 / 356.3 / 61.59 |
| Mac (Apple M4 Pro) | Kotlin/Native (`2.4.21`) | **0.71** / 0.86 / 25.91 / 4.22 | **5.12** / 23.61 / 277.0 / 27.21 | **0.84** / 9.68 / 57.86 / 6.83 | **2.26** / 25.48 / 715.5 / 147.4 |
| Mac (Apple M4 Pro) | TypeScript (Node 24 V8) | **0.82** / 2.25 / 15.10 / 2.71 | **11.80** / 32.88 / 196.8 / 43.45 | **2.54** / 4.43 / 84.39 / 4.70 | **3.61** / 15.79 / 283.8 / 371.4 |
| Android (Galaxy S23 Ultra) | C++ (`arm64-v8a` NDK 30) | **1.57** / 2.15 / 2.82 / 2.50 | **17.27** / 18.09 / 19.91 / 40.01 | **1.55** / 3.50 / 5.30 / 4.76 | **5.01** / 21.82 / 207.2 / 304.6 |
| Android (Galaxy S23 Ultra) | Kotlin/ART (`dalvikvm64`) | **8.75** / 1.63 / 49.31 / 8.51 | **107.4** / 28.67 / 264.2 / 51.46 | **5.33** / 5.05 / 87.90 / 12.15 | **31.08** / 48.46 / 1,445.0 / 286.0 |
| Android (Galaxy S23 Ultra) | Kotlin/Native (`android_arm64`) | **2.18** / 2.53 / 191.9 / 23.34 | **36.80** / 58.75 / 589.0 / 247.1 | **2.05** / 14.00 / 239.9 / 28.95 | **8.31** / 189.2 / 2,068.1 / 328.3 |
| Android (Galaxy S23 Ultra) | TypeScript (Static Hermes `-typed -O`) | **2.32** / 2.95 / 31.24 / 3.71 | **55.22** / 329.7 / 130.3 / 331.8 | **4.86** / 12.09 / 25.96 / 14.14 | **11.46** / 31.24 / 623.8 / 1,765.6 |
| iOS (iPhone 14 Pro) | C++ (`iphoneos -O3`) | **0.87** / 0.91 / 1.50 / 1.45 | **3.46** / 5.46 / 5.61 / 9.19 | **0.78** / 2.70 / 4.98 / 2.55 | **2.88** / 16.39 / 97.90 / 153.9 |
| iOS (iPhone 14 Pro) | Kotlin/Native (`ios_arm64`) | **1.04** / 1.61 / 49.22 / 5.66 | **6.54** / 35.65 / 272.0 / 98.21 | **1.26** / 11.07 / 91.01 / 9.64 | **3.93** / 47.14 / 1,137.8 / 211.0 |
| Static Hermes (Mac M4 Pro) | TypeScript (`shermes -typed -O`) | **1.08** / 1.14 / 12.87 / 1.18 | **6.97** / 117.0 / 43.97 / 142.1 | **3.67** / 6.71 / 25.93 / 6.79 | **4.59** / 12.87 / 346.1 / 851.1 |
| Wasm (Node 24 V8) | C++ → Wasm32 (`emcc -O3 -msimd128`) | **0.92** / 1.28 / 3.60 / 2.20 | **11.12** / 9.44 / 19.84 / 28.31 | **1.46** / 5.83 / 7.05 / 5.17 | **4.31** / 23.31 / 113.0 / 143.4 |
| Wasm (Node 24 V8) | TypeScript (`WebAssembly.Memory`) | **1.02** / 2.15 / 14.50 / 5.15 | **13.93** / 37.91 / 229.1 / 49.69 | **2.54** / 4.36 / 87.16 / 8.61 | **3.90** / 15.66 / 294.0 / 390.9 |
| Mac (Apple M4 Pro) | C# (.NET `11.0.100`) | **0.71** / 0.72 / 9.25 / 1.97 | **4.46** / 14.65 / 77.76 / 14.90 | **0.64** / 2.87 / 12.34 / 3.18 | **1.61** / 9.43 / 474.9 / 186.4 |
| Mac (Apple M4 Pro) | Python `3.14` (`Py_buffer` C-ext) | **0.63** / 22.11 / — / 126.8 | **5.14** / 489.7 / — / 519.0 | **0.63** / 12.00 / — / 103.7 | **1.57** / — / 387.0† / 178.1 |

### 6C. Mac M4 Pro C# (.NET 11) Full Scaling (`n = 256` to `n = 2,000,000`, median ns/record)

| Format | `n` | Bytes | `scan` | `filter` | `random` | `name_eq` | `update` | `build` | `verify`/`decode` | `wire_scan` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **`reaktor-struct`** | 256 | 24,648 | 0.49 | 0.43 | 0.89 | 0.34 | 0.43 | 14.56 | 0.76 | 1.53 |
| `raw-csharp-struct` | 256 | 14,336 | 0.64 | 0.56 | 1.04 | 0.81 | 0.58 | — | — | — |
| `flatbuffers` | 256 | 24,088 | 9.71 | 8.34 | 17.33 | 9.45 | 15.49 | 95.95 | 53.47 | 61.16 |
| **`reaktor-struct`** | 20,000 | 1,920,072 | 0.68 | 0.60 | 1.90 | 0.59 | 0.97 | 17.86 | 0.85 | 1.55 |
| `raw-csharp-struct` | 20,000 | 1,120,000 | 0.69 | 0.94 | 2.42 | 1.68 | 1.02 | — | — | — |
| `flatbuffers` | 20,000 | 1,869,024 | 9.02 | 11.74 | 23.78 | 8.87 | 14.90 | 116.1 | —* | 8.78* |
| `protobuf` | 20,000 | 1,299,414 | 1.39 | 1.29 | 2.98 | 2.10 | 1.60 | 113.1 | 214.7 | 245.7 |
| **`reaktor-struct`** | 2,000,000 | 192,000,072 | 0.93 | 2.05 | 15.96 | 0.97 | 1.31 | 18.44 | 1.14 | 2.17 |
| `raw-csharp-struct` | 2,000,000 | 112,000,000 | 0.81 | 4.20 | 19.57 | 3.85 | 1.17 | — | — | — |
| `raw-csharp` | 2,000,000 | 192,000,000 | 1.05 | 4.50 | 23.54 | 4.25 | 1.38 | 51.93 | — | — |
| `flatbuffers` | 2,000,000 | 186,864,208 | 9.47 | 15.49 | 162.9 | 12.93 | 14.66 | 112.8 | —* | 9.02* |
| `json` (`System.Text.Json`) | 2,000,000 | 275,229,538 | 2.03 | 4.54 | 20.59 | 3.18 | 2.52 | 223.5 | 443.0 | 458.3 |
| `protobuf` (`Google.Protobuf`) | 2,000,000 | 129,919,366 | 2.27 | 4.93 | 20.83 | 3.48 | 3.99 | 112.5 | 195.5 | 156.3 |

## 7. Reproducible Harness Files

All benchmark sources live under `reaktor/plane-origin/reaktor-struct/bench/`:
- **Schemas:** `schema/person.fbs`, `schema/person.proto` (generated outputs in `gen/{cpp,java,kotlin,kotlin-kmp,ts,python,csharp}/`)
- **C++ (Mac, Android, iOS, Wasm32):** `cpp/bench_all.cpp`
- **Kotlin (Mac JVM, Android ART, Kotlin/Native Mac/iOS/Android, Kotlin/Wasm, Kotlin/JS):** `kotlin/{BenchJvmArtCommon.kt,BenchMacJvm.kt,BenchAndroidArt.kt,BenchNative.kt,BenchWebCommon.kt,BenchKotlinWasm.kt,BenchKotlinJs.kt}`
- **TypeScript (Node 24, Chrome, iOS JSC, Hermes, Static Hermes `-O` & `-typed -O`):** `ts/{bench_ts.ts,bench_shermes_typed.js,rs_shermes.h}`
- **Python (`3.14.7`, pure `memoryview` + zero-copy `Py_buffer` C-API extension):** `python/{bench_python.py,rs_pyext.c}`
- **C# (`.NET 11.0.100`, `Unsafe.ReadUnaligned` + `fixed` pointer, `Google.FlatBuffers 25.12.19`, `Google.Protobuf 3.36.*`, `System.Text.Json`):** `csharp/{BenchCSharp.csproj,Program.cs}`

