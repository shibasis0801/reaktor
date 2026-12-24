# `reaktor-service` Formal Verification Boundary

- **Tier:** A (Full Sandwich: TLA+ + Lean 4) · **Status:** `planned` · **Bond:** `planned`
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Planned Scope

- **Top slice (TLA+):** Call/stream/queue delivery state machine (`Link.kt`, `Served.kt`), retry/hedging policies under `Effect` classes, deduplicating receiver guarantees, and timeout-to-`OutcomeUnknown` transitions (no silent double-execution of non-idempotent effects).
- **Bottom slice (Lean 4):** Total ordering of `Effect` classes (`Operation.kt`), bijective 4-way `Outcome` algebra (`Rejected` / `Unavailable` / `OutcomeUnknown` / `ContractDrift`), interceptor-stage ordering (`Interceptor.kt`), and observational equivalence across the F0 / F1 / F2 execution ladder (`BinaryWire.kt`).

## Bond Plan (Anti-Shelfware)

- **Bond 1 (TLA+ ↔ Code):** Record call/retry/timeout/dedup transitions from `Link` and `Interceptor` deterministic test doubles as JSONL (`formal/trace.schema.json`) and validate against TLC.
- **Bond 2 (Lean 4 ↔ Code):** Export the canonical `(Effect, Outcome) -> MayAutoRetry` decision table and `fnv1a32` / `Service.fingerprint` golden vectors from Lean 4 and assert exact match in `commonTest`.

## Explicitly Assumed / Out of Scope

- Transport framing details (owned by `reaktor-ffi/formal/`), HTTP/Ktor socket I/O, and application-level business payloads.

## Dynamic Gap Checks

- `:reaktor-service:jvmTest` / `commonTest` interceptor, retry, timeout, and binary-wire conformance suites.
