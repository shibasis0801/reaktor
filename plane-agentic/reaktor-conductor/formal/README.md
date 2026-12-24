# `reaktor-conductor` Formal Verification Boundary

- **Tier:** B (Single-Sided Slice: TLA+ on coordination core only) · **Status:** `planned` · **Bond:** `planned`
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Planned Scope

- **Top slice (TLA+ — deterministic coordination core only):** Turn, checkpoint, slot, and entitlement state machines (`Protocol.kt`, `ProtocolCheckpoint.kt`, `Entitlement.kt`) — `requestId` idempotency (same ID + same input returns saved run; changed input fails), crash recovery marking unfinished turns `Interrupted` without re-running side effects, bounded execution slots, and token/timeout entitlement enforcement.
- **No Lean 4 slice; never model LLM reasoning:** Per Reaktor V3, performed model operators are outside formal proofs and are verified strictly through logged-run checks and independent evaluation.

## Bond Plan (Anti-Shelfware)

- **Bond 1 (TLA+ ↔ Code):** Emit JSONL turn/checkpoint/slot/entitlement transition traces (`formal/trace.schema.json`) from `--dry` (Echo provider) deterministic conductor tests and validate against TLC.

## Explicitly Assumed / Out of Scope

- LLM provider model outputs, prompt quality, OS subprocess isolation, and MCP wire framing (`reaktor-mcp` is Tier C).

## Dynamic Gap Checks

- `:reaktor-conductor:jvmTest` deterministic Echo-harness protocol, checkpoint recovery, idempotency, and usage-accounting suites.
