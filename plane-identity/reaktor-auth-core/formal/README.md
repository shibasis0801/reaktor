# `reaktor-auth-core` Formal Verification Boundary

- **Tier:** A (Full Sandwich: TLA+ + Lean 4) · **Status:** `planned` · **Bond:** `planned`
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Planned Scope

- **Top slice (TLA+):** Tuple mutation, grant delegation, and revocation propagation (`Store.kt`, `Decision.kt`) — ensuring revoked relations cannot be resurrected by stale caches or reordered updates.
- **Bottom slice (Lean 4):** Fine-Grained Authorization (FGA) evaluation engine (`Engine.kt`, `Validation.kt`) — termination on cyclic relation graphs, soundness/completeness of tuple check derivation, permission monotonicity under union/intersection/exclusion, and information-flow label/declassifier lattice laws.

## Bond Plan (Anti-Shelfware)

- **Bond 1 (TLA+ ↔ Code):** Replay grant/delegate/revoke/check sequences (`formal/trace.schema.json`) from concurrent tuple-store tests against TLC.
- **Bond 2 (Lean 4 ↔ Code):** Compile or `#eval` Lean 4 as a reference FGA oracle over cyclic, nested, and exclusion test graphs and assert 100% decision agreement with `Engine.kt`.

## Explicitly Assumed / Out of Scope

- External OAuth/OIDC identity providers (`reaktor-auth` is Tier C), TLS/JWT cryptographic libraries (`reaktor-crypto`), and storage durability.

## Dynamic Gap Checks

- `:reaktor-auth-core` FGA conformance, cycle-detection, and property-based authorization test suites.
