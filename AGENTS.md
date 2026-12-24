# AGENTS.md — Reaktor framework

Reaktor is the framework substrate. Keep application code in the consuming repositories
and preserve the dependency direction and design boundaries below.

## 1. First moves

- Follow the consumer's design guide when changing its UI. Apply the layer boundaries in §3 and
  the design system in §4 to framework changes.
- `README.md` and `docs/LLM_CONTEXT.md` predate the control-plane and Machine Signal work. Trust code
  over both.
- The public Reaktor agent guide under `/docs/agent-guide` states the shared working rules for people
  and agents.
- Look code up through the Atlas before rg or whole-file reads: the `reaktor` MCP server's
  `atlas_query` and `atlas_read` tools, or `reaktor-agent atlas query '<arguments>'` from the shell,
  answer across this repository in one call.
  Batch up to 16 files with `atlas_read {paths: [...]}`, use `code.investigate` (`tool.workspace`)
  for combined definitions/references/affected files, and prefer `change_plan` + narrow `check_run`
  over raw file-edit loops and full Gradle runs.
  Claude Code sessions here start with the workspace map (`.claude/settings.json`); in Codex, run
  `reaktor-agent atlas query '{preset: "map"}'` with your first command.
- Draw your design before your first change, with the `kernel` tool's `plan.write`: components
  named after the modules, graphs and services the change touches, their tasks, checks and
  decisions, the relations between them and refs found with `atlas_query`. Keep its statuses
  current as you work. The workbench shows the plan as the thread's DAG, Kanban board and graph.
  People edit it there and `plan.read` with `since` lists their changes.
- Keep sessions bounded and quota-aware: split large refactors into scoped DAG leaves, set
  `budget: {maxTokens, timeoutMillis}` on managed seats in `agent.taskgraph.propose` for
  unattended runs, use `agent.entitlements` to pause/route seats when a provider pool is tight,
  pass lighter models (e.g. `flash`) for `research` subagents, and audit burn with
  `session.score` / `agent.evaluations`.

## 2. The graph is the foundation

**User direction, 13 September 2026:** "the graph is the king of reaktor, we don't need to
build graph agnostic stuff." This supersedes the former mandatory dual-surface rule.

- Build Reaktor capabilities around the graph's identities, typed ports, ownership, lifecycle,
  queries and commands. Agents, navigation, data and tools participate in that model.
- A separate graph-agnostic API, pure-library kernel or optional graph projection is **not a
  requirement**. Add a conventional facade only when an actual consumer benefits from it.
- Preserve useful existing APIs and ordinary implementation helpers. This direction does not
  require a breaking rewrite or turning every algorithm or log entry into an active node.
- Keep semantic definitions distinct from runtime activations and UI presentation. Headless graph
  hosts must not acquire Compose or workbench dependencies merely to run agents or inspect data.
- One logical graph does not require one global scheduler, process, database or loaded object heap.
  Preserve declared ownership and the layer boundaries below.

## 3. Layer boundaries (do not cross)

```
compose-flow           generic canvas, viewport, pan/zoom/fit, edges, handles, minimap
  └─ reaktor-blueprint  Reaktor graph adaptation, measurement, layout, scene, GraphEditor,
                       and the host re-exports consumers need
       └─ app          shell chrome, panes, inspector
```

Never put Reaktor graph semantics in `compose-flow`, workbench chrome in `reaktor-blueprint`, or graph
layout in an app module. An app that needs a `compose-flow` type consumes it through a
`reaktor-blueprint` re-export, never directly.

## 4. Design system

`reaktor-ui/machinesignal` is the single definition of the operator visual language: palette,
provenance families, spacing, radii, type scale, authored component metrics, and the kit built on
them. Values are transcribed from the design source.

- consumers never hardcode hex or geometry; they read `MachineSignal`
- `TruthClass`/`Fact` (`reaktor-core/truth`) carry provenance; `MachineSignal.provenance()` is the
  only sanctioned mapping from truth to color
- parity tests in the consuming app fail when a surface drifts from the design file

`reaktor-tactile` provides platform haptic and tactile feedback tokens and drivers; extend it only through typed tactile contracts.

## 5. Build & verify

Start with the workspace's affected checks or declared build nodes. For an explicit selection use
`build.gradle` with `{"project":"reaktor","tasks":[":reaktor-ui:compileKotlinJvm",":reaktor-blueprint:jvmTest",":reaktor-core:jvmTest"]}`.
Select only the tasks that cover your edits. Add `tests` keyed by task for particular test classes.

Composite builds rebuild consumers of changed modules automatically. Run the consuming desktop
engine's JVM tests when you touch `reaktor-ui`, `reaktor-blueprint`, `reaktor-core` or `reaktor-graph`.

Standalone builds can select module tasks with `-Preaktor.modules=core` or `-Preaktor.modules=platform`.
`core` includes the framework, work engine, code tools, editor, observability, and identity contracts.
`platform` adds the control plane, devices, cloud integrations, media, notifications, and native security.
Use `all` (the default) for the complete catalog, workspace aggregate tasks and composite consumers.

Performance work uses the harnesses in `reaktor-performance` — budgets and profiles, never guesses.

## 6. Coding rules

**Canonical guidelines & living exemplar:** Read [`plane-agentic/reaktor-exemplar/README.md`](plane-agentic/reaktor-exemplar/README.md) before writing Kotlin code. Every rule below is proven by `reaktor-exemplar` and enforced by Dependeasy's `dev.shibasis.dependeasy.style` plugin (`verifyStyle` / `formatStyle`):

- **Explicit state machines:** use `reaktor-state` (`StateMachine<Enum>`) for control lifecycles and sealed ADTs (`Loadable<T>`, overlays, intents) for UI/payload state — never boolean flag bags
- **Fractal progressive disclosure** Use functions of 35 lines or fewer where possible, with a ceiling of 50 lines,
  cyclomatic complexity at most 12, nesting at most 3, and at most 6 parameters. Packages hold at most 20 files.
- **`commonMain` stays platform-safe;** platform APIs go in platform source sets; use `runCatchingCancellable` in suspending code; explicit `StateFlow` backing fields; never force-unwrap a port with `.impl!!`
- **Formatting & KDoc:** max 120 chars/line, zero `;`-packed lines, zero wildcard imports, concise KDoc explaining *why* and invariants on public contracts (no narrating comments)
- generated/vendored trees (`build/`, `ts/import/`, `ts/export/`, `kotlin-js-store/`) are not hand-edited

## 7. Stop and report before editing if

- a layer boundary in §3 would have to be crossed to make something work
- design tokens would need a second source of truth

## 8. Formal verification sandwich (TLA+ & Lean 4)

High-exposure framework kernels are sandwiched between **TLA+ (TLC)** at the top (concurrency,
leases, retries, distributed state machines) and **Lean 4** at the bottom (wire layouts, bit-level
ABIs, algebraic lattices, compiler/KSP lowering rules). The full policy, module catalog, and
checker live in [`formal/README.md`](./formal/README.md) and [`formal/registry.json`](./formal/registry.json).

- **Two languages only:** TLA+ and Lean 4 (core stdlib + `omega` / `bv_decide`; **no Mathlib**,
  **no `sorry`**, **no custom `axiom`**). Bend 2 is retired for verification.
- **Exposure-gated tiers:** Every plane and module is classified as **Tier A** (full TLA+ + Lean 4
  sandwich), **Tier B** (single-sided TLA+ *or* Lean 4), or **Tier C / deprecated** (excluded — do
  not create a `formal/` directory without a `rule:consumer` reclassification).
- **Anti-shelfware bonds:** Live specs belong in `<module>/formal/` with a concise proof-boundary
  `README.md` and target **Bond 1** (JSONL action-trace validation against TLC) and/or **Bond 2**
  (Lean golden-vector / differential oracle checked by Gradle/CTest). `design-only` specs must carry
  a `reviewBy` date in `formal/registry.json`.
- **Fast check:** Run `python3 formal/check.py --lint` after adding a module or touching any
  `formal/` directory, and `--verify --emit-verdicts build/formal-verdicts` when changing `.tla` or
  `.lean` files (CI budget `< 15 s` total, `< 5 s` per spec). Load the `reaktor-formal` skill when
  working on Tier A/B kernels.

## Report work

When the workspace has a mission tracker, find the mission in the Reaktor space before editing.

- Read the mission and check its scope. If it is absent from the Reaktor space, search the spaces
  the workspace can access.
- At session end, attach the commit hashes, checks, artifacts, decisions and next action to the
  mission. Include pull request and deployment references when available. Reuse the same request
  ID if you retry a submission.
- Propose completion with a summary and evidence for the mission owners to review. Leave the
  completion decision to them.

- 14 Oct 2026 — WP5 final freshness review: compiled root buildSrc Kotlin participates in declaration ownership, alongside dependeasy implementation sources. Extend the shared input policy and its behavioral content-change fixture before commit; acceptance is stale-model rejection on a root buildSrc edit and unchanged configuration-cache reuse. Investigate plan-cache context with temporary per-key hashes and use only those hashes as public evidence.

- 14 Oct 2026 — WP5 repeated planning selected identical task/dependency sets but macOS changed APP_ICON_<pid> between launcher processes. Temporary per-key hashes identified only those two launcher keys. Exclude that exact macOS UI metadata pattern from the context digest; preserve all execution environment inputs. Extend the existing bridge fixture with a changed launcher id and qualify byte-identical repeated planning, execution and receipt correlation. Temporary diagnostics removed from source.

- 14 Oct 2026 — WP6 budget and acceptance before edits: two public contracts (web component and worker fleet), one web contract writer and final Wrangler config writer, extend the existing fleet and package writer, and move the existing import-closure generator into the JS kernel. Kotlin owns environments and config precedence (standalone dev; recursive workspace defaults then local prod, arrays replaced). Preserve source configs and runtime JS behavior. Generate all deployable declarations, remove duplicate deployment scripts/catalogs, and have Vite/tsconfig consumers use generated facts. Acceptance includes behavioral contract/config/script-generation fixtures with cache reuse, all fleet entries and declaration sites, semantic comparison of every final dev/prod config, Wrangler dry runs for both environments, consumer builds, import-closure fixtures, and script counts. Keep Kotlin output paths out of authored Vite/tsconfig. External worker deploy is a final owner approval step after these reviewable artifacts exist. No new JS file except the moved generator, no version bump, no new deployment scheduler.

- 14 Oct 2026 — WP7 follows the handoff's bounded Apple task/contract budget. Keep provider, profile and keychain authority intact; use the existing app's iOS 16.0 / Swift 6.0 facts without changing SwiftPM pins. Qualify host drift, one composite physical-iPhoneOS framework path, shared versions and archive privacy/dSYM checks before any owner-present upload.

- 14 Oct 2026 — WP8 budget and acceptance before edits: one native catalog and one generated contract type; extend the existing NativeLibrary declaration and CMake task rather than add a scheduler or CMake functions. Declare native module dependencies, platforms and ABIs explicitly. Kotlin owns source handles, pinned AAR checksums, exact Prefab imports and platform/compiler/SDK/deployment facts; CMake consumes the generated preload/target contract. Keep the current AGP public variant JNI producer because this repository already builds native libraries through its owned CMake tasks rather than AGP externalNativeBuild. Acceptance: existing real native composition/ownership fixtures, changed-contract reconfiguration and cache reuse, actual Android and physical-iPhoneOS native libraries with before/after artifact evidence, and removal of authored CMake source-path/version/probing policy. No C++ edits or dependency upgrades.

- 14 Oct 2026 — WP9 budget and acceptance before edits: three verification kernels (DeviceFlow, KarateSuite, K6Suite) and one device-flow contract. Reuse InstallTool for checksummed native runner, Karate jar and k6; move the existing MaestroRunner engine behind a compatible tooling facade. Kotlin owns physical-device selection, app/output references, suite membership/environments, generated aliases and host facts; preserve product fixture/age-gate and signing/provider hooks. Keep uninstall opt-in and prohibit emulator/simulator startup. Preserve manual CI dispatch/billing and deploy secrets. Remove obsolete harnesses and task-name routing heuristics. Acceptance: behavioral runner/tool/transport fixtures, real Samsung and iPhone flow receipts through the shared CLI, real pinned Karate/k6 qualification and three-root contract/cache qualification. No upgrade, new MCP server or second scheduler.

- 14 Oct 2026 — WP10 budget and acceptance before source edits: four existing-gateway read tools, five build CLI commands and one workbench Build inspector family. Extend the shared model reader for relations and bounded retained plan/receipt pages; carry the exact sealed Gradle plan in the existing pending operation and use full model IDs in the catalog. Kotlin model declarations replace settings/script family inference. Reuse Desktop IDE navigation for external kernel classes, existing Surface/MachineSignal/blueprint and operation approval. Acceptance: shared CLI/MCP relation and receipt fixtures, canonical catalog identity, exact sealed plan and pagination tests, discovery authority fixtures, composite build walk from pr to appChecks to app JVM tests to kernel/plan/receipt, and existing module/UI checks. Plans configure Gradle only on explicit request and display cost; receipts remain recorded observations. No polling, new module/server, dependency upgrade or approval bypass.

- WP10 real-host qualification follow-up before editing: macOS bundled rsync rejects the numeric --chmod=F600,D700 used for private Gradle requests. Replace only that spelling with equivalent symbolic owner-only modes; preserve request ownership and routing. Acceptance: bundled rsync private-file copy modes, existing router fixtures, and a real routed CLI plan. No new option or permission relaxation.

- WP10 transport qualification: bundled openrsync accepts symbolic --chmod but does not apply it. Preserve source modes with -a and set the copied request to 0600 after verifying its owned path and content digest; the enclosing request directory is already 0700 before transfer. Qualify actual 0600 copying and existing router containment fixtures.


- WP10 real-workspace qualification before editing: retainedPlan eagerly validates all JSON files in the shared plans directory, so an unrelated stale Gradle plan with a dangling dependency and legacy web-plan JSON prevent reading a valid current plan. Budget: existing reader selection and its behavioral fixture only. Select the current node/model artifact by its JSON identity before decoding/validating its task graph; retain rejection for an invalid selected plan. Acceptance: mixed-artifact/stale-plan regression, model tests, CLI/MCP consumer checks and the real authenticated gateway retained-plan walk. No swallowed selected-plan errors, source artifact deletion or new recovery policy.
