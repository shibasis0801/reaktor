# Data plane

Data gives graph nodes a way to store and query information. It provides persistence adapters and shared contracts for database providers.

## Modules

| Module | What it does | Visibility | Stage |
| --- | --- | --- | --- |
| `reaktor-db` | Provides local persistence, SQL and graph adapters, and query policies. | public | experimental |
| `reaktor-databases` | Defines database providers and query contracts, with migration tracking. | public | experimental |

## Allowed dependencies

- May use Origin.
- May be used by Identity, Work, Cloud, Observability, Platform, and Agentic.

## Start reading

- [Persistence overview](reaktor-db/README.md)
- [Database providers](reaktor-databases/src/commonMain/kotlin/dev/shibasis/reaktor/tooling/operation/DatabaseProvider.kt)

## Formal verification

Data applies a **Tier B** slice to `reaktor-db` (crash-consistent journal, conditional writes, cache invalidation, and tenant query policy) and excludes thin driver contracts in `reaktor-databases`. Follow the [Formal Verification Sandwich Guide](../formal/README.md).

| Module | Tier | Languages | Status | Proof boundary |
| --- | --- | --- | --- | --- |
| `reaktor-db` | **B** | TLA+ (+ narrow Lean 4) | planned | [formal/README.md](reaktor-db/formal/README.md) |
| `reaktor-databases` | **C** | none | excluded | Provider interfaces only; do not add `formal/` |
