# Reaktor actors

[The actor model](https://reaktor.build/docs/reaktor-actor-model) explains what an actor is in Reaktor and how it compares with Erlang/OTP, Akka and Orleans.

Kotlin Multiplatform actors for every Reaktor host. An actor is a graph node with a namespaced key, a bounded mailbox, a high-priority signal queue, private state, loop-owned keyed timers, death watch, live metrics, and hierarchical graph supervision. It handles one message at a time: the next message waits until `receive` returns, even when `receive` suspends.

## Package & Source Layout (`dev.shibasis.reaktor.actor`)

- `ActorIdentity.kt` — `ActorAddress`, namespaced `ActorKey` (`actorKey`, `stableActorUuid` built on the core `stableUuid` and unchanged since first persisted, percent-encoded `stableActorStoreName` so `chat/outbox` and `chat_outbox` never share a store).
- `ActorProtocol.kt` — `ActorRef`, `Reply`, non-cancellation `AskTimeoutException` (`Enqueue` / `Reply` stages), `ActorStoppedException` and `ActorRestartedException` (never a `CancellationException`, so a failed ask never cancels its caller), `StopMode` (`Immediate`, `Drain(within)`), `MailboxPolicy`, `ActorStatus`, `ActorTerminationReason`, `ActorMetricsSnapshot`.
- `ActorSupervision.kt` — `ActorDirective`, `ActorPhase`, `ActorRestartPolicy` (sliding restart window, exponential backoff capped and jittered), `ActorSupervisionScope` (`OneForOne` / `OneForAll`), `ActorSupervisorStrategy` defaulting to `Restart`, hierarchical `Graph.actorSupervisorStrategy` escalation, and `Graph.actorErrorObserver` — every failure reaches the observers up the graph chain, or the log when there are none.
- `ActorTimers.kt` — `ActorTimerHandle` and loop-owned `ActorTimerRegistry` (`startTimer`, `startPeriodicTimer`, `cancelTimer`, legacy `schedule`/`every`), automatically paused on `Saving` and cleared on `Restart`/`Stop`.
- `ActorNode.kt` — Zero-allocation `send`/`trySend` hot path over `Channel<Any>`, drain-burst loop avoiding `select` allocation when non-empty, priority signal queue (`Pause`, `Stop`, `Restart`, `Terminated`), supervised `preStart`, deadline-aware `ask` that drops expired and caller-cancelled work and fails every reply still owed on stop or restart, `stop(StopMode)`, graceful save/restore without splitting turns or overlapping `postStop`/`preStart`, `watch`/`unwatch`, `sideJob`/`pipeTo` (replies stamped with the incarnation that asked, so a restart discards them), and `ShapeAttributes` observability.
- `MachineActor.kt` and `MachineJournal.kt` — A typed state machine with optional fenced storage. Timed moves
  run on the loop and check the exact visit they were armed for.
- `SignalInbox.kt` — A bounded queue of 64 death-watch notifications with separate slots for stop, pause
  and restart. Metrics distinguish dropped signals from dropped messages.
- `ActorGraphExtensions.kt` — `Graph.actors`, `findActorNode`, `findActor`, `provides`, `consumes`, and `Graph.findActorPortCycles()` static ask-cycle detection.
- `PersistentActorNode.kt` — Durable state machines with explicit `ActorExclusionMode` (`Exclusive`, `Local`, `Recorded`), `O(1)` transition lookup, and `ActorTransition.unrestricted(...)` visibility in `shapeAttributes`.

Actors that keep state in the device's database extend `StoredActorNode` from `reaktor-db`, because the Origin plane may not depend on the Data plane.

## Durable hosting

Override `MachineActor.journal` with a stable `MachineJournal<D>` to resume the recorded visit on startup.
Its `ActorStateStore<String, MachineSlot<D>>` must serialize transactions across hosts for the same
`ActorKey.storeName`. Supply an isolated slot, atomically persist its record on success, and discard
changes on cancellation or failure. Persist the fence even when the state is terminal. Use immutable
data and a clock in the same epoch across restarts.

Each successful start advances the fence. A previous owner stops on its next transaction. Pass the
committed `fence` to external workers and return their messages with `sendFenced`. The actor drops a
callback from an earlier incarnation before invoking its handler. Fence external effects at the
destination too. The store transaction covers the checkpoint and data, and cannot undo external I/O.

Read `turnSnapshot` in handlers and `onMoved` to see staged changes. Observers see `snapshot` and callers
receive ask results after commit. Timed machine moves resume from their recorded entry times, including
deadlines reached during downtime. Other timers and side jobs belong to the running incarnation.

Call `graph.drainActors()` from the host before closing the graph. It starts
`StopMode.Drain(within = 5.seconds)` concurrently for the graph and its descendants. An overdue drain
cancels suspended turns and fails outstanding asks. Use `ActorNode` or `MachineActor` for new work.
The deprecated standalone `Mailbox` defaults to 64 entries and releases held asks on retirement.

## Remote references

Use one authenticated RFFI session per export. The host authorizes a scope and an existing actor before
constructing `ExportedActor`. Its `identity` binds the graph, namespace, key, scope, session epoch and contract.
Pass that identity and the matching `MessageContract` to `RemoteActorRef`. Supply serializers for the DTO and
answer, plus mappings between the DTO and the mailbox message. Reply tokens stay on their originating host.

Pump each endpoint's `outgoing` channel into its ordered transport, route incoming fragments to `feed`, and call
`close` on EOF or transport failure. Negotiate deadlines, cancellation, byte credit and at least two stream
slots. One stream carries status and termination. The remaining slots and the negotiated byte window bound
in-flight calls. The answer returns credit and its ordered receipt retires the call after any crossing cancel.
`trySend` reports local link admission. `send` awaits remote enqueue. Use synchronized clocks for absolute
deadlines. A disconnect fails pending calls without replaying them.

The module depends on `reaktor-graph-runtime`, `reaktor-state` and `reaktor-rffi`.
`verifyActorBoundary` rejects Compose, Skiko and application dependencies.

## Formal verification

`reaktor-actor` is a **Tier A** full-sandwich module (TLA+ + Lean 4). See [`formal/README.md`](formal/README.md) for the proof boundary, Bond 1/2 hooks, and `python3 formal/check.py --lint --module reaktor-actor`.
