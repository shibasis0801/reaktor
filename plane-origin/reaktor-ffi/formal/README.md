# `reaktor-ffi` Formal Verification Boundary

- **Tier:** A (Full Sandwich: TLA+ + Lean 4) · **Status:** `active` · **Bond:** `design-only` (review by `2027-01-15`)
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Scope (Proved)

- **Top slice (TLA+):**
  - [`RffiLifecycle.tla`](./RffiLifecycle.tla) (`RffiLifecycle.cfg`) — 64-bit `gen_state` handle table, timed-out close retry, and ABA slot reuse (`NoUseAfterFree`, `NoExecutionWhileUnallocated`, `ActiveCountExact`).
  - [`RffiShmRing.tla`](./RffiShmRing.tla) (`RffiShmRing.cfg`) — lock-free Tier-2 SHM ring & zero-write `kWaitBit` doorbell (`RingBounds`, `ExactFifoIntegrity`, `NoLostWakeup`, liveness `EventuallyAllDelivered`; 150 states, 0 errors).
  - [`RffiNetPipeline.tla`](./RffiNetPipeline.tla) (`RffiNetPipeline.cfg`) — Tier-3 `CREDIT(items, bytes)` flow control and 1-RTT promise pipelining (`CreditBound`, `CausalPipelineSoundness`, liveness `AllFlightsResolve`; 101 states, 0 errors).
- **Bottom slice (Lean 4):** [`ReaktorFfi.lean`](./ReaktorFfi.lean) — 11 theorems (`0 sorry`, `Std.Tactic.BVDecide`): 32-bit `RffiFrameHeader` bit-vector round-trip, total 4-way `ServiceOutcome` partition (`unknown_never_auto_retried`), 64-bit `gen_state` `ldaddal` non-interference, SHM slice bounds & `kWaitBit` clearance, and `(k-1)`-RTT pipeline savings.

## Bond Plan (Anti-Shelfware)

- **Bond 1 (TLA+ ↔ Code):** Emit JSONL traces (`formal/trace.schema.json`) from `RffiRegistry.cpp`, `RffiShmRing.cpp`, and `RffiNetTransport.cpp` deterministic test runs and replay against the three `.tla` specs in CI.
- **Bond 2 (Lean 4 ↔ Code):** Cross-check Lean-exported 16-byte `RFFI/1` frame headers, `rffi_status_t` ↔ `CallFailure` tables, and `gen_state` bit-masks against `RffiAbi.h` and `RffiProtocol.kt`.

## Explicitly Assumed / Out of Scope

- OS kernel wait/wake syscalls (`__ulock_wait`, Linux `SYS_futex`), TCP/WebSocket framing below the socket layer, JIT/AOT compilers (HotSpot, ART, V8, Hermes, LLVM), and bounded slot/flight counts in `.cfg` files.
- SHM deadlines: `RffiShmRing.tla` models unbounded waits. In code every wait ends at the channel deadline; a call that timed out after publishing is abandoned and its late answer is skipped by call id, so FIFO matching holds for live calls.

## Dynamic Gap Checks

- C++23 Release + ASan/UBSan tests (`src/commonTest/cpp`), `:reaktor-ffi:jvmTest` (`RffiEndToEndTest`), and cross-surface checksum benchmarks (`bindings/surfaces/`).
