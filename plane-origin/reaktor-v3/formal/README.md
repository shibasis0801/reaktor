# `reaktor-v3` formal verification boundary

Tier A supports TLA+ and Lean 4. Status and bond are planned. [Formal verification guide](../../../formal/README.md)

## Scope

- TLA+ covers the five admission clauses, commit ordering, cancellation liveness and predicate wakes in `Store.kt` and `Transaction.kt`.
- Lean 4 covers independent patches, escrow and lease algebra, and critical paths in `Progress.kt`.

## Bond

- Validate concurrent admission histories from the `JournalEntry` stream against TLC.
- Check patch-pair conflict tables and critical-path golden vectors in the JVM suite.

## Assumed

Persistent I/O belongs to the database adapter. UI and transport are outside this scope.

## Dynamic gap checks

Run concurrent patch-order and snapshot replay tests, including late appends and checkpoint restoration.
