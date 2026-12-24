# `reaktor-actor` Formal Verification Boundary

- **Tier:** A (Full Sandwich: TLA+ + Lean 4) · **Status:** `planned` · **Bond:** `planned`
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Planned Scope

- **Top slice (TLA+):**
  - Core actor loop (`ActorNode.kt`): serial turns across suspension, signal-priority queue (`Pause`, `Stop`, `Restart`, `Terminated`), graceful save/restore without splitting a turn or overlapping `postStop()`/`preStart()`, bounded restart window + backoff + hierarchical graph escalation without stranding open mailboxes, and death-watch delivery.
  - Persistent actor concurrency (`PersistentActorNode.kt`): exclusion-mode linearizability (`Exclusive` vs. `Local` vs. `Recorded`) and rollback atomicity.
  - Durable hosting (`MachineJournal.kt`, `MachineActor.kt`). Every successful start increases the fence.
    An older host cannot execute a turn or reclaim a newer fence through an automatic restart. Commit
    precedes publication of the checkpoint, data, fence and reply. Restoring a visit preserves its deadline.
  - Signal saturation (`SignalInbox.kt`). Notification overflow cannot displace a stop, pause or restart.
    Dequeuing a cancelled or superseded timer must leave the machine unchanged.
- **Bottom slice (Lean 4):**
  - Transition-graph soundness (`PersistentActorNode.kt`), `ActorExclusionMode` / `ActorDirective` algebra, `ActorRestartPolicy` exponential backoff bounds, and `Graph.findActorPortCycles()` cycle-detection completeness (`ActorGraphExtensions.kt`).
  - Bitwise equivalence proof (`bv_decide`) for zero-alloc `stableActorUuid` (`ActorIdentity.kt`) and namespace isolation (`namespace == ""` preserves legacy UUIDs).

## Bond Plan (Anti-Shelfware)

- **Bond 1 (TLA+ ↔ Code):** Emit JSONL lifecycle, save/restore, restart, escalation, and watcher traces (`formal/trace.schema.json`) from `ActorNodeTest` and replay against TLC.
- **Bond 2 (Lean 4 ↔ Code):** Export canonical key/UUID vectors, backoff curves, port-cycle topologies, and state-machine transition matrices from Lean 4 and assert exact match in `commonTest`.

## Explicitly Assumed / Out of Scope

- Kotlin coroutine dispatcher scheduling fairness, `Channel` internal lock-free implementation, OS clock monotonicity, and remote Durable Object runtime hibernation internals (hosted in `plane-cloud/reaktor-cloudflare`).

## Dynamic Gap Checks

- `HostingTest` exercises rollback, storage failure, takeover, stale delivery and deadline recovery.
  `DeliveryTest` exercises overflow, supervisor failures, timer ownership, queued asks and graph drain.
  These tests assume the backing store honors its exclusive transaction contract.
- `:reaktor-actor:jvmTest` (`ActorNodeTest`, `PersistentActorNodeTest`, `ActorBenchmarkTest`), `:reaktor-actor:verifyActorBoundary`, `:reaktor-db:jvmTest` (`ActorNodeIntegrationTest`), and cross-target KMP compilation (`compileKotlinJs`, Apple/Android targets).
