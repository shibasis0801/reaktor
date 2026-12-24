# `reaktor-cluster` Formal Verification Boundary

- **Tier:** B (Single-Sided Slice: TLA+ only) · **Status:** `planned` · **Bond:** `planned`
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Planned Scope

- **Top slice (TLA+):** Distributed build/workload admission and host coordination (`Admission.kt`, `WorktreeRegistration.kt`, `Storage.kt`) — capacity slot reservation without over-commit, exclusive shared-source vs. concurrent worktree lock safety, lease expiry on dead hosts, and stale observation handling (`truth = Stale` never grants ownership).
- **No Lean 4 slice:** Core failure modes here are concurrency, partial host observations, and lease races rather than bit-level layouts or algebraic compilers.

## Bond Plan (Anti-Shelfware)

- **Bond 1 (TLA+ ↔ Code):** Emit JSONL admission/lease/heartbeat/release traces (`formal/trace.schema.json`) from cluster admission tests and replay them against TLC.

## Explicitly Assumed / Out of Scope

- SSH/rsync transport execution, OS process table accuracy (`HostProbe`), and external device CLI wrappers (`reaktor-devices` / `reaktor-idb` are Tier C).

## Dynamic Gap Checks

- `:reaktor-cluster:jvmTest` admission, lease expiry, storage budget, and routed-build fixture suites.
