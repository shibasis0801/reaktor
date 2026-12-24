# `reaktor-graph-port` Formal Verification Boundary

- **Tier:** A (Full Sandwich: TLA+ + Lean 4) · **Status:** `planned` · **Bond:** `planned`
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Planned Scope

- **Top slice (TLA+):** Dynamic connection, disconnection, and port-interceptor attachment ordering (`PortGraph.kt`, `connect.kt`) ensuring no dangling edge or silent message drop during rewiring.
- **Bottom slice (Lean 4):** Typed port compatibility, role multiplicity bounds, open-graph / subgraph composition laws (`Subgraph.kt`), and V3 compositional refinement boundary invariants (ignoring deprecated Graph V2 IR types).

## Bond Plan (Anti-Shelfware)

- **Bond 1 (TLA+ ↔ Code):** Replay connect/disconnect/rewire event sequences from `PortGraph` tests against TLC.
- **Bond 2 (Lean 4 ↔ Code):** Cross-check Lean-generated valid and invalid port-wiring graphs (type mismatch, duplicate exclusive consumer, cycle, boundary mismatch) against `PortGraph` validation tests.

## Explicitly Assumed / Out of Scope

- Deprecated Graph V2 IR definitions (`GraphDefinition.kt` V2 types are frozen/deprecated and excluded from new proofs), runtime coroutine scheduling, and visual layout (`plane-views`).

## Dynamic Gap Checks

- `:reaktor-graph-port:jvmTest` and `commonTest` port-graph invariant tests.
