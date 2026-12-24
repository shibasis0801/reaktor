# Build plane

Build contains Reaktor’s source tools and code analysis for JVM hosts. Dependeasy supplies the build and repository tooling from a separate build.

## Modules

| Module | What it does | Visibility | Stage |
| --- | --- | --- | --- |
| `reaktor-code` | Provides scoped source editing and code analysis for JVM hosts. | public | experimental |

## Allowed dependencies

- May use Origin and Machines.
- May be used by Cloud, Views, and Agentic.

## Start reading

- [Source workspace overview](reaktor-code/README.md)

## Formal verification

Build applies a **Tier B (Lean 4 only)** slice to `reaktor-code` for declaration-scoped source splicing and path-confinement laws. General KSP/K2 compiler plugin proofs live in `plane-origin/reaktor-ksp` and `plane-origin/reaktor-compiler-plugin`. Follow the [Formal Verification Sandwich Guide](../formal/README.md).

| Module | Tier | Languages | Status | Proof boundary |
| --- | --- | --- | --- | --- |
| `reaktor-code` | **B** | Lean 4 | planned | [formal/README.md](reaktor-code/formal/README.md) |
