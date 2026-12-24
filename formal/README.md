# Reaktor Formal Verification Sandwich (TLA+ & Lean 4)

Reaktor framework kernels use a **two-language formal verification sandwich** around Kotlin Multiplatform and C++23 code, following Reaktor V3's tool-attachment model (`rule:risk`, `rule:consumer`, `def:truthful`, and mechanical evidence verdicts):

```text
+-------------------------------------------------------------------------+
| TOP SLICE: TLA+ / TLC   (concurrency, leases, retries, distributed FSM) |
|   ^  BOND 1: Trace Validation (JSONL action traces replayed by TLC)     |
|   |          + Deterministic Simulation                                 |
+-------------------------------------------------------------------------+
| FILLING: Kotlin Multiplatform & C++23 framework kernel implementation   |
+-------------------------------------------------------------------------+
|   |  BOND 2: Executable Oracle / Golden Vectors / Constant Export       |
|   v          (Lean `#eval` / native binary cross-checked by tests)      |
| BOTTOM SLICE: Lean 4    (wire ABI, bit-vectors, lattices, lowering)     |
+-------------------------------------------------------------------------+
```

## Two Languages Only

1. **TLA+ (TLC)** — all concurrency, locking, atomics, leases, retries, timeouts, crash recovery, and distributed protocols.
2. **Lean 4 (stdlib + `omega` / `bv_decide`)** — all binary wire layouts, bit-level ABIs, algebraic lattices (`Effect`, `Outcome`, permissions/labels), schema evolution, and compiler/KSP lowering rules.
3. **Bend 2 is retired for verification.** Existing Bend experiments (for example `plane-origin/reaktor-graph/experiments/bend2/`) are historical prototypes and must not be extended; migrate reusable proofs to Lean 4.

## Exposure-Gated Tiers (`rule:risk` & `rule:consumer`)

Formal methods are spent in proportion to systemic exposure (fan-in / blast radius), never applied as blanket ceremony. Every module across all 12 planes is classified in [`registry.json`](./registry.json):

- **Tier A — Full Sandwich (TLA+ + Lean 4):** High-exposure core hubs whose bugs corrupt state, memory, security, or cross-runtime contracts (`plane-origin` core/graph/service/struct/ffi/actor, `plane-work`, `plane-identity` auth-core & security).
- **Tier B — Single-Sided Slice (TLA+ *or* Lean 4):** Modules with one dominant verification surface (state machines in `reaktor-db`, `reaktor-cluster`, `reaktor-conductor` coordination core; pure codegen/lowering/splicing rules in `reaktor-ksp`, `reaktor-compiler-plugin`, `reaktor-code`).
- **Tier C — Excluded (Do Not Sandwich):** Thin platform SDK wrappers (`plane-platform/*`), visual/UI surfaces (`plane-surface/*`, `plane-views/*`), telemetry/cloud vendor adapters (`plane-observability/*`, `plane-cloud/*`), and thin facades. Adding a `formal/` directory to a Tier C module fails [`check.py`](./check.py) unless an RFC registers a concrete bug class and consumer.
- **Deprecated:** Retired modules (`reaktor-flexbuffer`, `reaktor-compiler`) accept no new specs.

## Seven Hard Rules

1. **Co-located specs:** Every Tier A/B module keeps its specs and proof-boundary guide in `<module>/formal/` (`README.md`, `*.tla`, `*.cfg`, `*.lean`, optional `traces/` or `vectors/`). The inventory also lists each existing standalone proof in the proofRoots array.
2. **No `sorry`, no custom `axiom`, no Mathlib:** Lean 4 proofs must compile standalone against pinned core Lean 4 (`toolchains.json`, `noMathlib: true`) with zero `sorry` and zero custom axioms.
3. **Every `.tla` has a runnable `.cfg`:** Keep PR CI state spaces tight (2–3 actors, 2–4 messages) so each spec checks in `< 5 s` and the full framework suite finishes in `< 15 s`. Larger state spaces belong in `*_Nightly.cfg`.
4. **Anti-shelfware bonding:** Every active spec tracks a `bondStatus` in `registry.json`:
   - `bonded`: bound to running Kotlin/C++ tests via Bond 1 (JSONL trace replay in [`trace.schema.json`](./trace.schema.json)) and/or Bond 2 (Lean golden-vector / differential oracle).
   - `design-only`: allowed during initial rollout only with an explicit `reviewBy` date and concrete bond target.
5. **Structured V3 verdicts:** Verification runs emit deterministic JSON records conforming to [`verdict.schema.json`](./verdict.schema.json) carrying `specDigest`, `implDigest`, `checkerVersion`, `assumptions`, and pass/fail metrics.
6. **Honest 10-line proof boundary:** Every `<module>/formal/README.md` must state: (a) what is proved or planned, (b) Bond 1 & Bond 2 attachment points, (c) what remains assumed/out of scope (compiler codegen, OS kernel syscalls, bounded state counts), and (d) the dynamic checks closing that gap (ASan/UBSan, deterministic simulation, differential fuzzing).
7. **Copybara hygiene:** Never reference private product names, private tokens, or local host paths (`/Users/...`, `/home/...`) anywhere inside `reaktor/**/formal/`.

## Recorded coverage

[Coverage and outstanding obligations](COVERAGE.md) lists every framework Tier A/B entry and standalone root.
Shared spine models live in `formal/spine` and bind to the module's implementation and JVM test anchors.
The registry and coverage ledger supersede older rollout labels in module guides.

Run `python3 formal/check.py --all --replay` for all registered models and comparisons. The workspace CI
verification step runs the same checks with its additional registry. The CI regression suite also invokes
the exact command with verdict output and requires both comparisons for all eight spine targets.

The JVM tests write candidates under each module's `build/formal/<module>` and compare them with
`formal/traces` and `formal/vectors`. Refresh recordings only after reviewing the observed change and
the independent model. Update both recorded implementation digests from the new verdict. Each Lean
oracle emits a single integer list with a VECTOR prefix. Missing output, type drift, extra rows or any
different value fails verification. The native FFI test uses C++23 and local socket pairs. Run
`python3 formal/native/ffi.py` to check it or add `--record` to regenerate its observations.

## Running the Checker

```sh
# 1. Structural, registry, Tier C exclusion, Lean/TLA+ syntax hygiene, and anchor check (always fast, < 1s)
python3 formal/check.py --lint

# 2. Run Lean 4 + TLC model checker on all active specs and emit V3 verdicts
TLA2TOOLS_JAR=/path/to/tla2tools.jar python3 formal/check.py --verify --emit-verdicts build/formal-verdicts

# 3. Check a single module
python3 formal/check.py --lint --module reaktor-ffi

# 4. Verify one module including its registered comparisons
python3 formal/check.py --verify --require-tools --module reaktor-hitl

# 5. Replay a Bond 1 trace against its registered spec
python3 formal/check.py --replay path/to/trace.jsonl
```

Lint checks the source inventory without running proof tools. Verification and replay always lint first.
Verification requires the exact Lean version and the registered SHA-256 of the TLC jar for the selected
languages. Set LEAN_BIN and TLA2TOOLS_JAR as needed. The compatibility flag --require-tools is optional.
A missing tool, empty selection, failed comparison or elapsed deadline fails the run. Each model and its
comparisons share the registered per-spec budget. The suite's wall-clock budget includes tool probes.

Each active entry enumerates its proof files. A workspace can supply --workspace-registry FILE with
additional proofRoots relative to the framework's parent directory. The inventory then covers the full
checkout. Archived experiments require an explicit file list and reason and receive no passing verdict.

Read modelPassed and implementationVerdict separately. A design-only proof reports not-checked.
A recorded trace checks the supplied projections against the model. Regenerate the three JSONL files
with ChallengeTraceTest after an implementation change, copy them into traces/ and update the hook's
recordedImplDigest from the new verdict's implDigest. The runner rejects stale implementation digests.
A declared edge comparison checks the finite transition relation only, excluding guards and deadlines.

The output manifest lists each verdict's stable SHA-256 over canonical sorted JSON, excluding
elapsedSeconds, generatedAtUtc, failureSummary and the digest field itself. This binds the checker,
model, config, implementation, registry, toolchain policy, recordings and results. SOURCE_DATE_EPOCH
controls the UTC timestamp. Use a fresh output directory for each run and verify the manifest's passed
field and the command exit status before consuming evidence.

A replay trace begins with sequence `0` and action `Init`. Each line targets the same module and
spec and supplies the complete post-action projection named by its `traceReplay` registry entry.
The hook maps action arguments, including `actor` when declared, to the spec's TLA+ parameters.
Replay requires TLC and succeeds after all recorded projections are reached under the model's safety checks.

## Files in This Directory

| File | Purpose |
| --- | --- |
| [`registry.json`](./registry.json) | Canonical Tier A/B/C catalog of all 12 planes and every Reaktor module, with verified implementation anchors. |
| [`toolchains.json`](./toolchains.json) | Pinned Lean 4 and TLA+ TLC versions, CI latency budgets, and `noMathlib` policy. |
| [`verdict.schema.json`](./verdict.schema.json) | JSON Schema for V3 Evidence Spine mechanical verification verdicts. |
| [`trace.schema.json`](./trace.schema.json) | JSON Schema for Bond 1 JSONL action traces emitted by Kotlin/C++ tests for TLC trace replay. |
| [`check.py`](./check.py) | Zero-dependency Python 3 linter, runner, and verdict emitter. |
| [`replay.py`](./replay.py) | Generates a bounded TLC replay from a registered JSONL action trace. |
