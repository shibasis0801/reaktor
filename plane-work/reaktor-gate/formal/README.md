# `reaktor-gate` Formal Verification Boundary

- **Tier:** A (Full Sandwich: TLA+ + Lean 4) · **Status:** `planned` · **Bond:** `planned`
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Planned Scope

- **Top slice (TLA+):** Approval and execution gate lifecycle (`DoorApproval.kt`) — single-use approval consumption, approval binding to exact request/plan fingerprint, refusal on stale or revoked grants, and pre/post execution receipt ordering.
- **Bottom slice (Lean 4):** `SafetyCoverage.kt` defines a partial order and its least upper bounds. A lower seat ceiling never grants more access. Dynamic classification covers the declared and requested effects.

## Bond Plan (Anti-Shelfware)

- **Bond 1 (TLA+ ↔ Code):** Emit JSONL approval/grant/apply/receipt traces (`formal/trace.schema.json`) from gate tests and replay them via TLC.
- **Bond 2 (Lean 4 ↔ Code):** Export the canonical `(EffectClass, SeatCeiling, EvidenceIndependence) -> Admit | RequireApproval | Deny` truth table from Lean 4 and verify exhaustively in `commonTest`.

## Explicitly Assumed / Out of Scope

- Cryptographic signature primitives (owned by `plane-identity`), MCP transport framing (`reaktor-mcp` is Tier C), and human reviewer judgment quality.

## Dynamic Gap Checks

- `:reaktor-gate` tests exercise all classification pairs, approval transitions, and verified hardware presence for the production red list. Hosts classify the bound invocation with `Operation.gateRequest` and admit it through `OperationSeatPolicy.authorize` using the authenticated seat and a trusted presence verifier.
