# `reaktor-graph-runtime` Formal Verification Boundary

- **Tier:** A (Full Sandwich: TLA+ + Lean 4) · **Status:** `active` · **Bond:** `design-only` (review by `2027-02-15`)
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Scope (Proved & Planned)

- **Top slice (TLA+):**
  - [`FiberLifecycle.tla`](./FiberLifecycle.tla) (`FiberLifecycle.cfg`) — Inertial four-phase dynamic composition calculus (`Inactive`/`Activating`/`Active`/`Deactivating`, `O-Retire`, `L-Begin`, `L-Iter`, `L-Finish`, `L-Divert`, `L-Leave`, `L-Unload` guarded by `~Relied`) for `composition/FiberLifecycle.kt` and `composition/FiberRuntime.kt`. Verifies `TypeOK`, `CommittedViewAlwaysInstalled`, `ProviderOutlivesConsumer`, `InactiveTableEmpty`, `NoLifecycleDeadlock`, and `QuiescentMatchesSupportSet`.
  - Planned extension: wiring barrier (`launchWhenWired`) and migration target for [`../../reaktor-graph/experiments/tla/SessionSlotLifecycle.tla`](../../reaktor-graph/experiments/tla/SessionSlotLifecycle.tla).
- **Bottom slice (Lean 4, planned):**
  - Nearest-owner hierarchical scope resolution, realm delimiter equivalence, and `Digraph.kt` acyclicity invariants.

## Bond Plan (Anti-Shelfware)

- **Bond 1 (TLA+ ↔ Code):** Emit JSONL lifecycle traces (`formal/trace.schema.json`) from `FiberCompositionTest` and replay against `FiberLifecycle.tla` via TLC.
- **Bond 2 (Lean 4 ↔ Code):** Generate canonical nested-scope and realm-reassignment topologies from Lean 4 and verify identical wiring decisions in `commonTest`.

## Explicitly Assumed / Out of Scope

- Kotlin coroutine dispatcher scheduling fairness, outside-boundary emissions (governed by `reaktor-service` effect contracts), Compose UI rendering (`reaktor-graph` is Tier C), and actor mailbox/supervision internals (owned by `reaktor-actor`).

## Dynamic Gap Checks

- `:reaktor-graph-runtime:jvmTest` (`FiberCompositionTest`, `AwaitConnectedRaceTest`) and `:reaktor-graph-runtime:jsNodeTest`.
