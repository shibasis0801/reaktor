# Origin plane

Origin provides the runtime types and graph model that Reaktor shares across platforms. It covers graph execution, service and I/O contracts, binary data, and calls between languages.

## Modules

| Module | What it does | Visibility | Stage |
| --- | --- | --- | --- |
| `reaktor-core` | Provides shared runtime types, capabilities, and platform adapter interfaces. | public | experimental |
| `reaktor-crypto` | Provides shared key agreement, encryption, and hashing primitives. | public | experimental |
| `reaktor-graph-port` | Defines graph identities, typed ports, and reusable subgraphs. | public | experimental |
| `reaktor-graph-runtime` | Runs graphs and capabilities in headless hosts. | public | experimental |
| `reaktor-actor` | Runs actors: keys, bounded mailboxes, one turn at a time, supervision directives, timers, and durable state machines. | public | experimental |
| `reaktor-graph` | Connects the graph runtime to Compose rendering and navigation. | public | experimental |
| `reaktor-service` | Defines typed service operations, requests, responses, and trace records. | public | experimental |
| `reaktor-io` | Provides routing, HTTP, WebSocket, file, and compression helpers. | public | experimental |
| `reaktor-ffi` | Handles calls and data exchange between Kotlin, C++, and TypeScript. | public | experimental |
| `reaktor-struct` | Dual-core (C++23 + KMM) zero-copy struct layout, verifier, evolution, and delta runtime. | public | experimental |
| `reaktor-ksp` | KSP2 symbol processors for Reaktor (`@Struct` polyglot codegen and future Origin generators). | public | experimental |
| `reaktor-compiler-plugin` | Kotlin K2 FIR/IR compiler plugin for Reaktor (`@Struct` `@JvmRecord` synthesis, `Str16` lowering, and future passes). | public | experimental |

## Allowed dependencies

- May use no other plane.
- May be used by Data, Surface, Machines, Identity, Build, Work, Cloud, Views, Observability, Platform, and Agentic.

## Start reading

- [Graph runtime overview](reaktor-graph-runtime/README.md)
- [Actors](reaktor-actor/README.md)
- [Graph definition](reaktor-graph-port/src/commonMain/kotlin/dev/shibasis/reaktor/portgraph/definition/GraphDefinition.kt)
- [Struct ABI stability](reaktor-struct/ABI_STABILITY.md)

## Formal verification

Origin holds Reaktor's highest-exposure runtime, wire, and compiler kernels. Follow the [Formal Verification Sandwich Guide](../formal/README.md) and run `python3 formal/check.py --lint` before committing changes to `formal/` or module layout.

| Module | Tier | Languages | Status | Proof boundary |
| --- | --- | --- | --- | --- |
| `reaktor-struct` | **A** | TLA+ + Lean 4 | active (`design-only`) | [formal/README.md](reaktor-struct/formal/README.md) |
| `reaktor-ffi` | **A** | TLA+ + Lean 4 | active (`design-only`) | [formal/README.md](reaktor-ffi/formal/README.md) |
| `reaktor-service` | **A** | TLA+ + Lean 4 | planned | [formal/README.md](reaktor-service/formal/README.md) |
| `reaktor-graph-runtime` | **A** | TLA+ + Lean 4 | planned | [formal/README.md](reaktor-graph-runtime/formal/README.md) |
| `reaktor-graph-port` | **A** | TLA+ + Lean 4 | planned | [formal/README.md](reaktor-graph-port/formal/README.md) |
| `reaktor-actor` | **A** | TLA+ + Lean 4 | planned | [formal/README.md](reaktor-actor/formal/README.md) |
| `reaktor-ksp` | **B** | Lean 4 | planned | [formal/README.md](reaktor-ksp/formal/README.md) |
| `reaktor-compiler-plugin` | **B** | Lean 4 | planned | [formal/README.md](reaktor-compiler-plugin/formal/README.md) |
| `reaktor-core`, `reaktor-crypto`, `reaktor-io`, `reaktor-graph` | **C** | none | excluded | Do not add `formal/`; `SessionSlot` specs migrate into `reaktor-graph-runtime/formal/` |
