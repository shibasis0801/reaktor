# `reaktor-db` Formal Verification Boundary

- **Tier:** B (TLA+ primary + narrow Lean 4) · **Status:** `planned` · **Bond:** `planned`
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Planned Scope

- **Top slice (TLA+):** Persistence consistency (`ObjectDatabase.kt`, `ObjectJournalSchema.kt`, `Migrations.kt`) — atomic object + journal commit ordering, crash/reload recovery, conditional write / CAS fencing, multi-tab Web Locks serialization on browser OPFS, and `ObjectCache` invalidation so eviction never deletes persisted state and reads never observe torn updates.
- **Bottom slice (narrow Lean 4):** Closed-catalog tenant query safety (`GraphDbPolicy.kt` — mandatory `$tenant_id` parameterization and bounded pagination limits) and binary journal delta merge associativity.

## Bond Plan (Anti-Shelfware)

- **Bond 1 (TLA+ ↔ Code):** Emit JSONL write/journal/cache/crash-recovery traces (`formal/trace.schema.json`) from `MemoryObjectDatabase` and SQLite tests and validate against TLC.
- **Bond 2 (Lean 4 ↔ Code):** Export allowed/rejected Cypher inspection query fixtures from Lean 4 and verify identical admission decisions in `GraphDbPolicy` tests.

## Explicitly Assumed / Out of Scope

- SQLite, D1, Postgres, and browser OPFS/IndexedDB storage engine internals; Apollo GraphQL network transport; SQL driver C/JNI bindings.

## Dynamic Gap Checks

- Cross-platform `commonTest` storage, migration, journal retention, and multi-tab browser/SQLite qualification suites.
