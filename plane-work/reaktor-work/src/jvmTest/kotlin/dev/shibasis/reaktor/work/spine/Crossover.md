# V3 and Work mirror crossover

## Decision

Keep both backends and preserve explicit selection. The V3 load sweep crossed over between 1 and 8 holds on
the measured JVM. Kotlin won all measured Work sizes. One arm64 host and a single input distribution per
operation give insufficient evidence to remove a supported implementation or set a universal cutoff.

## Live selection

Both `V3Spine.select()` and `WorkSpine.select()` default to `Auto`. On a 64-bit JVM with JDK 22 or later, each
loader tries its configured library path (system property, then environment variable), the local
`build/native` artifact, or the system library when no path is set. Loading checks required symbols, ABI
version and spec fingerprint. Auto falls back to Kotlin if the mirror is unavailable. Explicit `NativeCpp`
requires a compatible library. Both Auto selections resolved to native in the measurements.

| Module | Live callers | Operations |
| --- | --- | --- |
| V3 | Authority | `validateHold`, `checkGrantAttenuation` |
| V3 | Snapshot, QueryExpr | `sweepPeakLoad`, `rankAttestations` |
| Work | Adoption, JournalConsumers | `resolveAdoption`, `cursorPhase` |
| Work | Attempts, Planner | `computeEffectKey`, `reverseUndo` |

The Work reducer is included for comparison. No production selector call to `reduce` was found.

## Evidence

Both modules' `parity/run_parity.py` suites passed, including native and C ABI tests. Command-line C++,
Kotlin and JVM FFM agreed on 561 V3 and 1,000 Work vectors. The timing test also checks typed results
for equality at each measured size before timing either backend.

Median nanoseconds per call, Kotlin / native. Inputs are constructed once. The timed call includes native
allocation, copying, invocation, result conversion and arena close. It excludes library loading, building
domain inputs and application I/O. Each result is consumed by a volatile write.

| Operation | 1 | 8 | 64 | 512 | 4,096 |
| --- | ---: | ---: | ---: | ---: | ---: |
| validateHold | 1 / 44 | | | | |
| checkGrantAttenuation | 6 / 74 | | | | |
| cursorPhase | 2 / 35 | | | | |
| resolveAdoption | 2 / 72 | | | | |
| computeEffectKey | 256 / 501 | | | | |
| sweepPeakLoad | 22 / 113 | 252 / 182 | 3352 / 876 | 35859 / 8083 | 296906 / 129424 |
| rankAttestations | 5 / 68 | 33 / 106 | 255 / 378 | 2092 / 2551 | 17302 / 20403 |
| reverseUndo | 3 / 61 | 94 / 111 | 327 / 405 | 2483 / 2662 | 20455 / 22755 |
| reduce | 24 / 167 | 151 / 346 | 498 / 1563 | 3726 / 12973 | 37343 / 99757 |

## Reproduction

Measured on Apple M4 Pro, macOS arm64, Temurin 25.0.5, Kotlin 2.5.0 and Apple Clang 21
with C++23, `-O3 -DNDEBUG`. Use each module's `src/commonMain/cpp` CMake project in Release mode.
Set `REAKTOR_V3_LIBRARY` and `REAKTOR_WORK_LIBRARY` to the absolute paths of the resulting shared libraries.
Pass the corresponding JVM test runtime classpath to each parity script via `--kotlin-classpath`.

Run `REAKTOR_SPINE_BENCH=1 ./gradlew :reaktor-work:jvmTest --tests '*CrossoverTest' --rerun` for a sample.
For the table, run the same JUnit test in three fresh JVMs with `-Xbatch -Xmx448m -XX:ActiveProcessorCount=2`
and `--enable-native-access=ALL-UNNAMED`. Take the median of each fork's seven-round median after five
warm-up rounds. The test alternates backend order and reports batch size. Treat tiny scalar timings as
sensitive to JIT inlining and fixed inputs. Repeat on deployment hardware and realistic workloads before
changing selection or removing a mirror.
