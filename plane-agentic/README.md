# Agentic plane

Agentic connects coding assistants to Reaktor conversations and tools. Conductor runs assistant sessions and manages their context, while the tool adapters expose graph-backed operations.

## Modules

| Module | What it does | Visibility | Stage |
| --- | --- | --- | --- |
| `reaktor-mcp` | Adapts graph-backed tools to MCP and browser tool APIs. | public | experimental |
| `reaktor-conductor` | Runs coding assistant sessions and manages their conversations and context. | public | experimental |
| `reaktor-exemplar` | Living, fully functional reference module and canonical Reaktor Coding Guidelines. | public | experimental |

## Allowed dependencies

- May use Origin, Data, Surface, Identity, Work, Build, Machines, Cloud, and Observability.
- No other plane may use Agentic.

## Start reading

- [Coding Guidelines & Living Exemplar](reaktor-exemplar/README.md)
- [Conductor overview](reaktor-conductor/README.md)
- [Tool adapter overview](reaktor-mcp/README.md)

## Formal verification

Agentic applies a **Tier B (TLA+ only)** slice strictly to the deterministic coordination core of `reaktor-conductor` (turn/checkpoint FSM, `requestId` idempotency, execution slots, and budget/entitlement bounds). Model outputs and LLM reasoning are **never** formally modeled — per Reaktor V3, performed operators are verified via logged-run checks and independent evaluation, never proofs. Follow the [Formal Verification Sandwich Guide](../formal/README.md).

| Module | Tier | Languages | Status | Proof boundary |
| --- | --- | --- | --- | --- |
| `reaktor-conductor` | **B** | TLA+ (coordination core only) | planned | [formal/README.md](reaktor-conductor/formal/README.md) |
| `reaktor-mcp` | **C** | none | excluded | Transport adapter delegating gating to `reaktor-gate`; do not add `formal/` |
