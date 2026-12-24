# `reaktor-code` Formal Verification Boundary

- **Tier:** B (Single-Sided Slice: Lean 4 only) · **Status:** `planned` · **Bond:** `planned`
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Planned Scope

- **Bottom slice (Lean 4):** Pure source-editing and confinement laws (`CodeWorkspace.kt`, `CodeSemanticIndex.kt`, `SourceHandoff.kt`) — path-canonicalization confinement (never escapes workspace root or traverses symlinks/`.env`/`build`), non-overlapping UTF-16 range splice preservation (untouched declarations remain byte-identical across CRLF/Unicode), and commutativity of independent declaration replacements.
- **No TLA+ slice:** Patch planning and range splicing are pure functions; approval and workspace lock orchestration live in `plane-work` (`reaktor-gate`, `reaktor-work-graph`).

## Bond Plan (Anti-Shelfware)

- **Bond 2 (Lean 4 ↔ Code):** Export edge-case UTF-16 / CRLF / overlapping-range / path-traversal test vectors from Lean 4 and assert identical accept/reject and spliced-output bytes in `:reaktor-code:jvmTest`.

## Explicitly Assumed / Out of Scope

- Kotlin Analysis API PSI parser accuracy, `scip-typescript` indexer fidelity, OS atomic file rename semantics, and host approval policy.

## Dynamic Gap Checks

- `:reaktor-code:jvmTest` (`SourceHandoffTest`, literal/rename splice tests) and `reaktor-code/tools` Node test suite.
