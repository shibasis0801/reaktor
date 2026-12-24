# Formal Verification — `reaktor-state`

- **Tier:** A (core control state-machine substrate used across actors, release gates, graph lifecycles, and workflows)
- **Languages:** TLA+ and Lean 4
- **Status:** planned (`bondStatus: planned`, `reviewBy: 2027-01-15`)

## Proof Boundary

1. **Compiler soundness (Lean 4):**
   - One target per `Move.To` from each source state; deterministic bitmask encoding for `Move.Choice` and `reach`.
   - Final states admit no outgoing edges; in-flight states require at least one timed exit (M6).
   - Round-trip equivalence between declared machines, V3 `Scope`/`TransitionEdge` fragments, and compiled `Table`s.
2. **Generated machine specs & host execution (TLA+):**
   - `StateMachine.tla()` generates `States`, `Init`, `Edges`, `Step(from, to)`, per-move actions, weak fairness on timed moves, and `TypeOK`.
   - Hosts emit trace lines compatible with `reaktor/formal/trace.schema.json`.

## Assumed

Host-side concurrency locks (`ActorExclusionMode.Exclusive` / `Local` or CAS writes), timer scheduling accuracy, and persistent storage I/O belong to each host (`reaktor-actor`, `reaktor-v3` `Store`, release engine) rather than `reaktor-state`.

## Dynamic gap checks

Run JVM and Node tests covering both V3 `fragment()` ↔ `Table.read()` round-trip laws, planted compiler refusals (M1/M6/finals/bounds), BFS exploration fault injection (unreachable states, non-final sinks), and `Store` `Law`/`drift` integration.
