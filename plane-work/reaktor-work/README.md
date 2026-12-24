# reaktor-work

reaktor-work runs durable workflows on Android, iOS, browsers, Cloudflare Workers, JVM servers and the desktop. A workflow is a graph node, and its steps are graph nodes wired by their inputs. The engine records each step's result once, so a run outlives the process that started it. After a crash, a force-stop, a reload or a lost server, the run continues from its last recorded step.

Control flow lives in the graph. Resuming a run means reading its recorded results and working out which steps are ready. No workflow code runs twice, so there are no determinism rules to follow.

**Status, 6 November 2026.** The [workflow execution plan](src/commonMain/kotlin/dev/shibasis/reaktor/work/definition/WorkflowPlan.kt) is implemented. The conformance suite passes on the JVM, in Kotlin/JS, on an Android phone and on an iPhone. Each host has passed its platform proof, a reboot of the Android phone included.

## A workflow

```kotlin
class Chores(graph: Graph) : Workflow(graph, "chores", "Chores"), Durable<String, String> {
    override val input by input<String>()
    val fetch by step(input, effect = Effect.ReadOnly) { name -> "list for $name" }
    val rest by timer(2.seconds)
    val approval by signal<String>()
    val finish by step(fetch, rest, approval, effect = Effect.ReadOnly) { list, _, by -> "$list, approved by $by" }
    override val output = finish
}
```

- Each property names a step, and that name keys the step's recorded result.
- A step's inputs are earlier steps. The step registers one consumer port per input, so the graph itself holds the dependencies.
- A step takes zero to four inputs, and its body receives their recorded values.
- `effect` is the step's reaktor-service `Effect`, and it sets what happens when an attempt dies (see below).

Running it:

```kotlin
val chores = graph.Node { Chores(it) }
val work = graph.Node { Work(it, scope, ObjectWorkStore(database), scheduler, authority, owner = "app") }

val run = work.start(chores, "ada", key = "chores-1")
run.signal(chores.approval, "bea")
val list: String? = run.result()
```

- `Work` is the graph node that owns one scope's runs. It finds the workflows in its graph, so a workflow is installed by being a node there.
- The key names the run. Starting the same key with the same input returns the same run, and a different input fails with `RunConflict`.
- `start` stores the run and arms the host's next wake.
- `execute` runs the run inside the caller, which suits a request handler. While the run only reads, it stays in memory and is stored once, when it ends or starts to wait. Before it runs a step with any other effect, or a child run, it is stored, and from then on each change is written as usual. Until it is stored, `get`, inspection and signals do not see it.
- `Run` offers `updates` (a flow of records), `record()`, `result()`, `signal()` and `cancel()`.
- `drain()` runs whatever is due and returns how many runs and steps moved. A host calls it when it wakes.
- Drains, requests and replay share four execution permits per process. When capacity runs out, unclaimed steps
  remain due for the next drain.

## Steps and effects

When an attempt dies without an answer (a crash, a timeout or an exception), the step's effect decides what happens next:

- `ReadOnly` and `LiveRead` steps run again after 1 s, then 2 s, for at most three attempts.
- A step with `reconcile` runs that function first on its next attempt, to find out whether the lost attempt took effect.
- Any other step stops in `Unknown`, and its run is `Blocked` until an operator retries or reconciles it.

The rest of a step's contract:

- `fail(reason)` fails the step for good. A condition such as `charge.failed` can route the run around it.
- `effectKey` stays the same across automatic attempts of one step. An operator retry starts a new effect epoch, and undo has a separate key in that epoch. Use the key as the idempotency key of an external write.
- `checkpoint(value)` saves progress inside a long step, and the next attempt reads it as `checkpoint`.
- A store-backed attempt holds a lease for at most 60 seconds at a time. Long steps and undos must call
  `heartbeat()` before expiry. A checkpoint also renews the lease. Neither can extend it beyond the attempt's
  timeout plus 30 seconds of grace. Every renewal checks the owner, fence, effect epoch and expiry.
- `undo` reverses a finished step. When a run is cancelled, or fails with no step handling the failure, finished steps are undone in reverse order.
- A step times out after `timeout`, which is 2 minutes unless set. Inputs, results and signals are limited to 64 KB each.

## Waits, branches and child runs

- `signal<T>()` accepts the authenticated scope authority by default. A declared `sender` gate requires an
  explicit authenticated caller in the same app and tenant who meets the gate. Delivery closes at the timeout.
- `timer(after)` waits for a duration, counted from when its condition holds.
- `on = condition` decides whether a step runs. Conditions read recorded outcomes: `x.succeeded`, `x.failed`, `x.skipped`, `x.timedOut` and `x.matches("why") { value -> ... }`, combined with `and`, `or` and `!`. A step whose condition can no longer hold is skipped.
- `either(a, b)` takes the option that ran.
- `call(child, input)` runs a child workflow, and `each(child, items)` runs one child per item.
- `loop(child, seed, limit) { result -> next }` reruns a child until `next` returns null or the limit is reached.
- Parents reference child outputs by run, path and effect epoch. Use `run.result()` to read the assembled value.
  Each individual output must fit in 64 KB. An ordered fan-out can exceed that size in aggregate.
- Cancellation and unhandled failure propagate to active children and compensate successful children.
  Retrying a compensated child creates a new child ID after the parent retry passes authorization.

## Definition versions and adoption

A `PlanDescriptor` identifies a definition by workflow ID, shape digest and policy digest. Two policies for the
same shape can run side by side. Override `policyVersion` when a policy change is absent from definition metadata.

Use increasing positive `Durable.version` values. The default is 1. `work.currentPlan(id)` selects the highest
installed version, breaking ties by shape then policy digest. Passing a specific workflow to `start` or `execute`
selects that installed definition. Existing runs stay pinned when their descriptor remains installed.

`work.adoption(record)` reports how a persisted run resolves:

| Adoption | Resolution |
| --- | --- |
| `Same` | The current definition matches both digests. |
| `Pinned` | An older matching definition is still installed and continues the run. |
| `Compatible` | The current definition explicitly lists the previous descriptor in `compatiblePlans`. |
| `Migrate` | A declared `StepMigration` maps the previous descriptor's step and signal paths. |
| `Quarantine` | No installed or declared compatible definition can safely read the run. |

Declare path changes in `stepMigrations`, for example
`StepMigration(previousDescriptor, mapOf("prepare" to "stage", "ready" to "approval"))`.
A direct declaration takes precedence. For longer chains, install the intermediate definitions with increasing
versions. Each hop must decode the input, results and signals without path collisions. The engine commits the
composed paths together, preserving checkpoints and effect identities. In-flight work needs its original definition.
After installing a safe definition, call `work.recover(id, expectedRevision)` to resume a quarantined run.

### Journal and wake recovery

After `ConsumerExpired`, call `store.recoverConsumer(scope, expired, lease)` with a snapshot callback.
Rebuild the local view from the snapshot pages, then apply retained events idempotently by revision. Inspect
`page.unreadableIds` before accepting a partial snapshot. An interrupted rebuild stays fenced until its lease expires.

The wake index rebuilds from stored rows on first use or after index loss. Call `store.recoverIndex(scope)` to
repair individual missing entries or retry previously unreadable rows after a decoder upgrade, then call
`work.rearm()`. The result lists unreadable run IDs. Recovery preserves their stored bytes.

## Hosts

| Target | Host | Wakes the engine with | Store |
| --- | --- | --- | --- |
| Android | `AndroidWorkScheduler`, `ReaktorDrainWorker` | WorkManager unique one-time work at the next wake | SQLite |
| iOS | `DarwinWorkScheduler` | `LiveScheduler` while the app is active, and a `BGProcessingTask` in the background | SQLite |
| Browser | `BrowserWorkScheduler`, `reaktor-work-service-worker.js` | a page timer, with a Web Lock so one tab drains a scope; the service worker relays `sync`, `periodicsync` and `push` to an open page | SQLite on OPFS in a dedicated worker |
| Workers | `CloudflareWorkflowHost` | one Cloudflare Workflows instance per run; each attempt is a `step.do` and each wait a `step.waitForEvent` with a deadline | the instance's step results, mirrored to D1 |
| Server | `QuartzWorkScheduler`, `ReaktorQuartzDrainJob` | one Quartz trigger per scope; Quartz's clustered JDBC store hands it to a live server | Postgres |
| Desktop | `LiveScheduler` | a coroutine timer in the Hangar host | SQLite |

Everywhere except Workers, the store owns the run, and a host only wakes the engine. On Workers the instance owns the run. `Replay` drives it from the instance's recorded steps, and D1 keeps a copy for queries. A Workers run cannot have child runs or durable checkpoints yet.

An app supplies a `WorkHost`, which opens the `Work` node for a scope when a platform wake arrives. On Android the `Application` implements `AndroidWorkApplication`. On iOS the app calls `register()` while it launches and lists the task identifier in `BGTaskSchedulerPermittedIdentifiers`.

## Inspection and control

`WorkInspector` pages a host's runs, definitions and journal for tools such as devtools, Hangar's Cloud pane and the kernel's `work.inspect`. It returns metadata only, never inputs, results or checkpoints. Each definition carries its own `GraphShape`, and `RunMetadata.over(shape)` turns a run into a `RunShape` that the Graph map draws on that shape: each step's state, attempt and timing on its card or its row. `WorkController` applies an operator's cancel, retry or reconcile to one run at an exact revision, so a command meant for an older state of the run is refused.

## Packages

```text
dev.shibasis.reaktor.work          Work, Run, Feature.Work
├── run                            RunRecord, RunTransition, StepRecord, RunState, WorkScope
├── definition                     Durable, signal, timer, call, each, loop, WorkflowPlan
├── store                          WorkStore, ObjectWorkStore
├── execution                      the planner, the executor, attempts, outcomes, request mode, Replay, WorkScheduler
├── host                           WorkHost, LiveScheduler
├── inspection                     WorkInspector, WorkController, WorkInspectionSession
└── host.android, host.ios, host.browser, host.cloudflare, host.quartz
```

`input`, `step`, `either`, conditions, `StepState` and `StepScope` live in reaktor-graph's `dev.shibasis.reaktor.graph.step`, because a step is part of the graph: the Graph pane draws it, the `Ready` relation orders it, and `Workflow.problems()` checks it when the graph is built. reaktor-work adds the waits, the child runs and everything that runs them.

`run` uses no other package. `definition` and `store` use `run`, `execution` uses those three, and `Work` in the root package uses all four. `host` and `inspection` build on `Work`. The main code is 2,570 non-blank lines: 2,159 shared and 411 in the five platform hosts. The tests are 1,076 lines.

`WorkStore` has eleven operations, and every store implements all of them: `admit`, `get`, `replace`, `due`, `nextWake`, `page`, `observe`, `changes`, `history`, `events` and `acknowledge`. `ObjectWorkStore` implements them over any text `ObjectDatabase` with conditional writes, which covers SQLite on every platform, D1 and Postgres. Pass `journalStorePrefix = ObjectWorkStore.JOURNAL_PREFIX` to the database, so each change to a run and its journal entry commit together. Due work comes from a projection of the journal that keeps one wake per open run, so a drain does not read finished runs.

Each journal event names what changed. `RunTransition.State(previous, current)` records a move of the run's state, and `RunTransition.Step(path, previous, current, attempt)` a move of a step's state or attempt. They map onto the kernel's `state` and `progress` run events. A consumer reads with `events(scope, consumer)` and moves its cursor with `acknowledge`. A change leaves the journal once every live durable consumer's cursor has passed it and it is older than the store's `retention`, which is 7 days unless set; `Duration.INFINITE` keeps every change.

`events(scope, consumer, ConsumerLease(leaseMillis = ..., durable = ...))` renews that consumer's lease when it reads. Acknowledging a batch renews the lease again. `JournalCursor` stores `seenAtMillis`, `leaseMillis` and `durable` alongside the sequence. The default lease lasts 7 days; a best-effort consumer (`durable = false`) does not pin retention. Expired consumers stop pinning the journal and receive `ConsumerExpired` when they read or acknowledge; restart with a fresh consumer identity and rebuild its projection. The engine's reserved due-work cursor remains durable until its projection advances.

## Tests and proofs

The conformance suite in `commonTest` is 23 tests. It covers admission, joins, conditions and `either`, handled and unhandled failure, cancellation with undo, signals, retries with checkpoints, ambiguous and interrupted effects, gates, timers, child runs, stale attempts, due work, journal transitions and retention, request mode, quarantine, denied authority, inspection, plan digests and a hundred concurrent runs. `ReplayConformance` adds 9 tests of the Workers interpreter.

| Target | Store under test | Result |
| --- | --- | --- |
| JVM | SQLite over JDBC | 32 of 32 |
| Kotlin/JS | the browser's SQLite worker protocol, answered by `node:sqlite` | 32 of 32 |
| Android, Samsung SM-S918B, Android 16 | `AndroidSqliteDriver` | 32 of 32 |
| iOS, iPhone 14 Pro | `NativeSqliteDriver` | 32 of 32, in 1.5 s |

Journal pruning also runs against D1 under workerd in reaktor-cloudflare's `D1WorkStoreTest`, and against Postgres in `QuartzPostgresClusterTest`.

Each host also has a platform proof:

| Target | Proof | Result |
| --- | --- | --- |
| Android | a run with a timer survives a force-stop and a reboot | both pass: after a force-stop the run finishes about 2.5 s after the app relaunches; after a reboot, once the phone is unlocked, the app finishes it in a background launch about 20 s later |
| iOS | a run resumes after the app is killed, and in a background launch | after a kill, the run finishes about 1 s after relaunch; in a second proof the app was killed while its run waited on a timer, iOS launched the app in the background, as the app recorded at launch, and the run finished in that launch 5 min after the timer fell due |
| Browser | under headless Chromium, two tabs share a run without running a step twice, a reload resumes a run, and a service-worker `sync` event drains due work | passes |
| Workers | under workerd, a step fails twice and succeeds on its third attempt, then the run sleeps, waits for a signal and survives a restart of workerd, and no attempt runs twice | passes, in reaktor-cloudflare's `CloudflareWorkflowsTest` |
| Server | two Quartz servers share a Postgres job store, and when one dies mid-step the other finishes the run | passes, in `QuartzPostgresClusterTest` |
| Desktop | a restart of the Hangar host mid-run resumes the run, and the kernel's work commands reach the host | the restart passes in BestBuds' `KernelWorkTest` and on the live Hangar host, where run `live-1` started in one host process and finished in the next; `work.start` and `work.inspect` reach the host, and in `KernelWorkTest` a cancel reaches it only through a kernel plan that an operator approved |

`QuartzPostgresClusterTest` runs when `REAKTOR_WORK_TEST_JDBC_URL` (or the Gradle property `reaktorWorkTestJdbcUrl`) names a disposable Postgres database, and is skipped otherwise.

## Measurements

These are first measurements on debug builds, not benchmarks. Throughput is the hundred-run conformance test: 100 runs of a three-step diamond, 300 steps, drained until idle on an in-memory store.

| Host | 300 steps took | Steps per second |
| --- | --- | --- |
| JVM, an M4 Pro Mac | 291 ms | about 1,030 |
| Kotlin/JS, `node:sqlite` | 476 ms | about 630 |
| Android, SM-S918B | 2,725 ms | about 110 |
| iOS, iPhone 14 Pro | 963 ms | about 310 |

Wake latency is the time from a timer falling due to its next step starting.

| Host | Latency |
| --- | --- |
| Desktop, `LiveScheduler` | 3 to 12 ms over three runs |
| Server, Quartz with an in-memory job store | 5 to 6 ms over two runs |
| iOS, app active | 11 ms |
| Browser, two tabs sharing a run | 16 ms |
| Browser, after a reload | 17 ms |
| Workers, under workerd | 69 ms |
| iOS, relaunch after a kill | about 1 s from launch |
| Android, relaunch after a force-stop | about 2.5 s from launch |
| iOS, killed, then launched by iOS in the background | 5 min |

## Open

- **Unmeasured.** Throughput on Workers, on the Postgres store and in a real browser on OPFS, and wake latency with Quartz's JDBC store.
- **The service worker** cannot drain on its own. It wakes an open page, and nothing drains while no page is open.

## Formal verification

`reaktor-work` is a **Tier A** full-sandwich module (TLA+ + Lean 4). See [`formal/README.md`](formal/README.md) for planned durable-execution specs, Bond 1/2 hooks, and `python3 formal/check.py --lint --module reaktor-work`.
