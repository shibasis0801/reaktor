# Work plane

Work defines durable workflows, plans, and task graphs. It also describes what operations can do and how callers request approval to run them.

## Modules

| Module | What it does | Visibility | Stage |
| --- | --- | --- | --- |
| `reaktor-work` | Executes durable workflows from graph steps and recorded results. | public | experimental |
| `reaktor-work-graph` | Models and stores plans, task graphs, and work history. | public | experimental |
| `reaktor-gate` | Defines operation effects and the approval contracts for running them. | public | experimental |

## Allowed dependencies

- May use Origin, Data, and Identity.
- May be used by Cloud, Views, Observability, Platform, and Agentic.

## Start reading

- [Workflow engine overview](reaktor-work/README.md)
- [Plan graph](reaktor-work-graph/src/commonMain/kotlin/dev/shibasis/reaktor/conductor/workspace/PlanGraph.kt)

## Formal verification

Every module in the Work plane is a **Tier A** full-sandwich target (TLA+ + Lean 4): durable workflow execution, V3 admission-gate serializability, and operation effect gating sit at the top of Reaktor's systemic risk spine. Follow the [Formal Verification Sandwich Guide](../formal/README.md).

| Module | Tier | Languages | Status | Proof boundary |
| --- | --- | --- | --- | --- |
| `reaktor-work` | **A** | TLA+ + Lean 4 | planned | [formal/README.md](reaktor-work/formal/README.md) |
| `reaktor-work-graph` | **A** | TLA+ + Lean 4 | planned | [formal/README.md](reaktor-work-graph/formal/README.md) |
| `reaktor-gate` | **A** | TLA+ + Lean 4 | planned | [formal/README.md](reaktor-gate/formal/README.md) |
