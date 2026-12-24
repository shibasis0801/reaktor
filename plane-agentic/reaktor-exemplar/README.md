# Reaktor Coding Guidelines & Living Exemplar (`reaktor-exemplar`)

> **Canonical Reference:** Every human contributor and coding agent writing Kotlin in Reaktor and its products follows the rules documented here and proven by this module.
>
> This module is not pseudocode or a stale style doc. It is a **fully functional, multi-target, tested Gradle module** wired into Dependeasy's `dev.shibasis.dependeasy.style` gate with **zero baseline and zero `@Suppress` allowed**. Every linter rule derives from the structure of this module.

---

## Quick Map: Where Each Pattern Lives

Start at **`AppGraphs.kt`** and Cmd+Click straight down through the fractal layers:

| Layer / Package | Files | What It Proves |
| --- | --- | --- |
| `runtime/AppGraphs.kt` *(Single-File Application Graph Atlas)* | `AppGraphs.kt` | **All graphs and subgraphs of the app declared as typed classes in one file**: `AppGraphs` → `TasksGraph` → `TaskStoreGraph`, `TaskServiceGraph`, `TaskClientGraph`, and `TaskRoutesGraph`, plus `ChangesGraph` → `ChecksGraph` and `ReviewGraph`, across `Placement.FullStack` / `Placement.Client` / `Placement.Server` with `Subgraph`, `dependsOn`, `bind`, `machine(TaskLifecycle)`, and `start()` |
| `model/` *(pure domain — zero I/O, zero Coroutines, zero Compose)* | `Task.kt`, `TaskLifecycle.kt`, `TaskBoardState.kt` | Pure domain types & projections; **`reaktor-state`** `StateMachine<TaskPhase>`; sealed ADTs (`Loadable<T>`, `BoardOverlay`, `BoardIntent`) with zero boolean bags and zero raw string phases |
| `api/` *(typed wire contract — zero transport/DB)* | `TaskService.kt` | Typed `Service` (`get`/`post`), explicit `Effect`, `@Serializable` DTOs, typed `TaskProblem` rejections |
| `store/` *(persistence & V3 admission — zero UI/transport)* | `TaskStore.kt`, `TaskLedger.kt` | `TaskStoreNode` (`ObjectDatabase`) + `TaskLedgerNode` (`reaktor-state` **Owns mode** installing `TaskLifecycle.law(...)` in a V3 `Store` gate) exposed as graph nodes |
| `service/` *(shared server — JVM, Workers, or `LocalLink`)* | `TaskServer.kt` | `super.<op>.handle { ... }` overriding `TaskService`, enforcing `TaskLifecycle` with typed 409 rejections and V3 `TaskLedger` admission |
| `agentic/` *(Agentic Verification & Gate slice)* | `ChangeRun.kt`, `CheckPack.kt`, `ChangeDesk.kt` | Independent `CheckPack`s offered with `Offer(partition, priority)` and gathered by one `consumesAll` fan-in, best-ranked first; `ChangeRun` `StateMachine` with a timed `lapse`; `ChangeDesk` `MachineActor` (graceful `StopMode.Drain`); UX-first `FullAccess` seat for ordinary changes vs the mandatory production red-list, which waits for hardware presence bound to the change |
| `runtime/` *(Actors & Interactors — zero Compose)* | `TaskSyncActor.kt`, `TaskBoardInteractor.kt` | `ActorNode<M>` serialized mailbox + keyed timers (zero raw `Mutex`); `StartableInteractor<S>` + `runCatchingCancellable` |
| `ui/` *(3-layer fractal Compose over `reaktor-surface-compose`)* | `TaskBoardScreen.kt` → `TaskBoardSections.kt` → `TaskRow.kt` | Layer 0 orchestrator (≤35 lines) → Layer 1 molecules (≤35 lines each) → Layer 2 leaf atom; zero business logic, zero hardcoded hex colors |
| `commonTest/` *(deterministic virtual-clock tests)* | `TaskLifecycleTest.kt`, `ExemplarEndToEndTest.kt`, `ChangeRunTest.kt`, `ChangeDeskTest.kt` | `TaskLifecycle.assertValid()`, `shortestPath()`, `tla()`, V3 `fragment()` ↔ `Table.read()`, `wiringReport().isFullyWired`, `routeFor(...)`, `findActorPortCycles().isEmpty()`, `Placement.FullStack` & `Placement.Client` verification; `ChangeRun.assertValid()` + `tlaSpec()`, `MachineInstance` + `TimedMoves` on virtual time, fan-in ranking and partitions, gate decisions, timed lapse and drain |

---

## The Eight Reaktor Coding Laws

### 1. Fractal Full-Stack Graphs & Single-File Application Graph Atlas
Exploit Reaktor's graph model to the fullest — never scatter wiring across disconnected files, globals, or manual transport switches.

- **Every self-contained or complex feature is a proper typed `Graph` or `Subgraph` class.**
- **Never use anonymous string-labelled `subgraph("a.b") { ... }` blocks or duplicate string topology tables.** Every subgraph must be a concrete Kotlin `Subgraph` class (`class TaskStoreGraph`, `class ChatDeliveryGraph`, `class PlansGraph`) instantiated via `subgraph(::TaskStoreGraph)` / `subgraph { ... }` and wired with `dependsOn(...)` and `export(...)` / `reexport(...)` so every layer is Cmd+Click navigable by type.
- **Full-stack cohesion on one graph:** a feature's routes, screens, client actors/interactors, shared `Service`/`Channel` contracts, stores, state machines (`machine(...)`), and backend handlers/workers live together on **one feature graph** projected by `Placement` (`FullStack`, `Client`, `Server`) via `client {}`, `server {}`, and `bind(...)`.
- **Single-file Application Graph Atlas (`AppGraphs.kt`):** all top-level and feature/subgraph class declarations of an application live in **one concise, declarative file** so humans and agents can read the entire application architecture in one pass and Cmd+Click straight into any subgraph, node, route, actor, or service.

### 2. Zero Implicit State Machines (Dual State Discipline)
Never represent lifecycle phases, async loading, wizards, or modal dialogs with loose booleans (`isLoading`, `isEditing`, `hasError`, `showDialog`), raw `String` phases (`status: String`), or correlated nullables.

- **Control-flow lifecycles** (actors, release rungs, graph lifecycles, durable steps, onboarding/composer wizards, sockets, sync engines, multi-step UI interactions) use **`reaktor-state`** (`StateMachine<Enum>`):
  - Declared as pure data (`by move(...)` / `by choice(...)` — zero guard lambdas, zero string state sets).
  - Compiled once into flat `Int`/`IntArray` tables (zero allocations per move).
  - Used in **Checks** mode (`TaskSyncActor`, `TaskServer`, `PersistentActorNode`), **Owns** mode (`TaskLedger` via V3 `Law` / `drift`), and **Simulates** mode (`assertValid()`, `shortestPath()`, `tla()`, `fragment()` ↔ `Table.read()`).
  - Every `StateMachine` has a unit test calling `assertValid()`.
- **UI & payload extended state** uses **Kotlin `sealed interface` ADTs** (`Loadable<T>`, `BoardOverlay`, `BoardIntent`) so illegal combinations cannot compile.
- **Linter:** `TooManyStateFlags` (>4 booleans or >4 local `mutableStateOf`) and `RawStringStateField` (`phase`/`status`/`stage`/`step`/`lifecycle`: `String`).

### 3. Fractal Progressive Disclosure & Tight Cyclomatic Complexity
Code must read like a fractal table of contents: every function sits at **one uniform level of abstraction**, and pressing Cmd+Click descends cleanly one layer deeper.

- **Layer 0 (Screen / Graph / Orchestrator):** ≤35 lines. Reads in seconds as declarative composition.
- **Layer 1 (Sections / Use-Cases / Handlers):** ≤35 lines each. Exhaustive dispatch over sealed states or typed moves.
- **Layer 2 (Leaf Atoms / Pure Primitives):** ≤35 lines each. Single focused responsibility.
- **Hard mechanical bounds (enforced by Dependeasy style):**
  - **Cyclomatic complexity: max 12** (`CyclomaticComplexMethod`).
  - **Function body: target ≤35 lines, lint ceiling 50 lines** (`LongMethod`).
  - **Brace nesting depth: max 3** (`NestedBlockDepth`).
  - **File / class size: target ≤250 lines, lint ceiling 400 lines** (`LargeClass`).
  - **Parameter count: max 6** (`LongParameterList`).

### 4. Deep Fractal Package Hierarchy & One Layer Per File
Never dump dozens of files into a flat package or mix UI, state, concurrency, SQL, and transport in the same file.

- Organize every module and complex feature into focused subpackages (`api/`, `model/`, `store/`, `service/`, `runtime/`, `ui/`, and sub-feature folders when a domain grows).
- **Package ceiling:** soft target ≤15 files, hard lint ceiling **20 files per package** (`StyleStructureKernel`).
- **Zero structural debt:** zero literal dotted directories (`dev.shibasis.*`), zero empty zombie directories, zero split packages across Gradle modules, and zero pass-through alias facade files (`PassThroughAliasFile`, max 5 top-level `typealias`es).
- **Linter:** `MixedLayerConcerns` forbids `@Composable` UI in the same file as `Mutex`, `ProcessBuilder`, `java.sql`, or raw HTTP clients.

### 5. Sharp Domain Naming (Zero Enterprise Noise, Zero Package Stutter)
Names must make sense in isolation, without consulting surrounding lines.

- **No cryptic golfing:** prefer `remainingTasks`, `activeOverlay`, `pendingEscalation` over `rest`, `subject`, `wanted`, `flag`.
- **No Enterprise noise:** ban `*Manager`, `*Helper`, `*Utils`, `*Support`, `*Impl`, `*Coordinator`, `*Gateway`, `Default*`, `Simple*`, `Base*`, `Kotlin*` (`EnterpriseNoiseName`).
- **No package stutter:** never repeat an ancestor/layer package name as a prefix (`CloudflarePlansService` inside `cloudflare.plans`, `BillingBindings` inside `acme.billing.*`, `KernelAtlas` inside `kernel.*`, `StudioPane` inside `studio.*`). Enforced by `RedundantPackagePrefix`.

### 6. Reaktor-First & Zero Extra Code
Use Reaktor's primitives instead of reinventing plumbing or wrapping code in pass-through ceremonies:

- **Control lifecycles:** `reaktor-state` (`StateMachine<Enum>`).
- **Wiring & full-stack topology:** `Graph` + `subgraph` / `dependsOn` / `export` / `bind` / `start` (`AppGraphs.kt`).
- **Serialized mutable state & timers:** `ActorNode<M>` (`TaskSyncActor.kt`) — zero raw `Mutex` or ad-hoc `CoroutineScope` loops.
- **UI state:** `StateInteractor<S>` / `StartableInteractor<S>` (`TaskBoardInteractor.kt`) — never expose public `MutableStateFlow`.
- **Safe error catching in coroutines:** `runCatchingCancellable` (`reaktor-core`) — never call bare `runCatching` in `suspend` functions.
- **Zero extra code:** delete dead stubs, collapse single-line wrapper files, never maintain parallel DTO layers or pass-through alias files.
- **Linter:** `SuspendRunCatching`, `ForbiddenCoroutineApi`, `PublicMutableStateFlow`, `ThreadSleepInTests`, `HardcodedHexColor`, `StringWhenDispatch`, `PassThroughAliasFile`.

### 7. Self-Documenting Code >>> Comments
Code should explain itself through sharp names, small functions, sealed ADTs, and `StateMachine` declarations — not prose.

- **Never write narrating comments** (`// 1. Validate input`, `// increment counter`) or **ASCII section-divider banners** (`// ========`). If a function needs numbered step comments, extract named private helper functions. If a file needs ASCII section banners, split it into focused files.
- Reserve concise KDoc strictly for public contracts or non-obvious invariants (locks, wire compatibility, crash-recovery guarantees) that the type signature cannot express.
- **Formatting:** max 120 characters/line, zero semicolon-packed lines (`MultiStatementLine`), zero wildcard imports, sorted imports, trailing commas.
- **Linter:** `CommentCrutch` catches ASCII section banners and numbered step-narration comments.

### 8. Rule of Three, Clean Boundaries & Copybara Hygiene
- **Rule of Three:** On the 3rd repetition of a cross-cutting pattern (e.g., ref-counted session pools, guarded overlays), extract one small named Reaktor primitive instead of copying it again.
- **Dependency visibility:** Default to `implementation(...)`; reserve `api(...)` for types in public signatures.
- **Public export boundary (Copybara):** `reaktor/` and `dependeasy/` are exported publicly — zero private product names, private hostnames, personal machine paths, or tokens.

---

## Automated Enforcement via Dependeasy

Every Kotlin module using Dependeasy receives `dev.shibasis.dependeasy.style`:

- **`./gradlew verifyStyle`** — runs Detekt 2.0 (`CC ≤ 12`, `LongMethod ≤ 50`, `NestedBlockDepth ≤ 3`, `LargeClass ≤ 400`) + KtLint (`.editorconfig`) + 13 custom Reaktor AST rules (`dependeasy:style-rules`) + structural checks (20-file package ceiling, pass-through alias guard, dotted/empty dirs, Copybara guard, strict `@Suppress` policy).
- **`./gradlew formatStyle`** — auto-formats formatting violations via KtLint.
- **`./gradlew generateStyleBaseline`** — ratchets legacy debt on existing modules (refused on strict canary modules).
- **Strict Canary Modules (`reaktor-exemplar`, `reaktor-state`):** run with **zero baseline and zero `@Suppress`**.

### Checking a change

From the Reaktor root, run `./gradlew -Preaktor.modules=core :moduleInventory :reaktor-core:verifyStyle`.
In a Git checkout, `verifyStyle` runs `verifyStyleRatchet` against `HEAD`. In CI, fetch the target branch
and pass its merge base as `-Pdependeasy.styleBase=<commit>` to check the whole change. An unavailable
revision fails the check. New Detekt findings, structural exceptions, file-level suppressions and blanket
suppressions must be fixed in source. Removing one finding cannot offset a different finding.

To retire stale debt, run the module's `formatStyle` twice, check that the second pass leaves the same
files, then run `generateStyleBaseline` and `verifyStyle`. Generation compares the candidate with the
existing baseline before replacing it. The core baseline dropped from 347 to 328 findings. One existing
`ImportOrdering` fingerprint shortened when imports were deleted. The structural baseline stayed at one.

### Choosing a build profile

The default, `-Preaktor.modules=all` and `-Preaktor.modules=full` select all 65 modules.
`-Preaktor.modules=core` selects 36. The `platform` profile adds 27 modules to core. The Apple export
umbrella and Tactile require the full profile. FFI and the Apple umbrella still use FlexBuffer.
FlexBuffer and Security still use the legacy compiler. Migrate those consumers before retiring either module.

`:moduleInventory` checks the selected dependency closure and writes a sorted TSV under
`build/reports/modules/`. It includes test, processor and native dependencies. Run `:verifyPublicModules`
on the full profile before export. It reports dependency paths to private modules. Resolve each path
with the module owner and keep the visibility declaration intact until explicitly reviewed.
