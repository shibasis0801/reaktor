# `reaktor-work` Formal Verification Boundary

- **Tier:** A (Full Sandwich: TLA+ + Lean 4) · **Status:** `planned` · **Bond:** `planned`
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Planned Scope

- **Top slice (TLA+):** Durable workflow execution engine (`Work.kt`, `WorkScheduler.kt`, `WorkflowPlan.kt`) — step state transitions, crash/reboot resume without re-executing completed steps, `Effect`-driven retry vs. `reconcile` vs. `Blocked`/`Unknown`, reverse-order `undo` on cancel/failure, lease fencing across multi-host workers, and run quarantine on workflow digest drift.
- **Bottom slice (Lean 4):** Step dependency DAG acyclicity, condition/guard boolean algebra (`succeeded`/`failed`/`skipped`/`timedOut`), `effectKey` stability, and journal cursor retention monotonicity.

## Bond Plan (Anti-Shelfware)

- **Bond 1 (TLA+ ↔ Code):** Emit JSONL `RunTransition` traces (`formal/trace.schema.json`) from deterministic simulated crashes/reboots and concurrent `WorkStore` drain tests, then replay them against TLC.
- **Bond 2 (Lean 4 ↔ Code):** Cross-check Lean-generated step-readiness and condition-evaluation truth tables against `commonTest` conformance suites.

## Explicitly Assumed / Out of Scope

- Underlying platform wake timers (Android WorkManager, iOS `BGProcessingTask`, Quartz JDBC, Cloudflare Workflows), clock accuracy, and user-provided step bodies.

## Dynamic Gap Checks

- 32-test `commonTest` + `ReplayConformance` suite across JVM, JS, Android, and iOS, plus host kill/reboot and multi-worker crash recovery proofs.
