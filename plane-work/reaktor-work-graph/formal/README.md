# `reaktor-work-graph` formal verification boundary

Tier A supports TLA+ and Lean 4. Status and bond are planned. [Formal verification guide](../../../formal/README.md)

## Scope

- TLA+ covers workspace plan and lease rules and the order of persistent journal frames in `DatabaseJournal.kt`.
- Lean 4 covers acyclicity and critical-path laws in `PlanAnalysis.kt`.

## Bond

Validate workspace histories and replay against the existing journal tests. Check critical-path golden vectors in the JVM suite.

## Assumed

Admission and patch algebra belong to [the engine proof boundary](../../../plane-origin/reaktor-v3/formal/README.md). The database owns storage durability.

## Dynamic gap checks

Run workspace persistence and journal restart tests on supported targets.
