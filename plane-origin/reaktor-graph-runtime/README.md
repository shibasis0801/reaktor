# Reaktor graph runtime

[Workbench layer architecture](https://reaktor.build/docs/reaktor-workbench-layers) explains how this module relates to tooling, the kernel and its hosts.

Headless Kotlin Multiplatform graph execution: nodes, typed wiring, capabilities, navigation, visitors and dependency adapters. Actors live in [`reaktor-actor`](../reaktor-actor/README.md), which builds on this module. JVM consumers require Java 25, matching the framework toolchain.

This module owns the existing `dev.shibasis.reaktor.graph` runtime classes. `reaktor-graph` re-exports them and adds Compose bindings and UI rendering, preserving existing source imports. `collectPayloadAsState` and `ComposeContainerNode` remain in the UI module. Headless hosts depend directly on `reaktor-graph-runtime` and `koin-core`; the runtime has no Compose, Skiko or product dependency.

`verifyRuntimeBoundary` validates the JVM runtime dependency graph and is part of `check`. Runtime and UI share graph identities, serialization and typed ports rather than translating between separate graph implementations.

## Ports: cardinality, partitions and ranked offers

A consumer port declares how many providers it takes: `consumes` (exactly one), `consumesOptional`
(at most one, may stay empty) and `consumesAll` (fan-in over every provider). A provider may be
`offered(Offer(partition, priority, ordinal))`. `wire()` keeps its search order — nearest scope
first, a matching key before any key — and then admits only providers in the consumer's partition,
ranked by priority and then ordinal. A single-provider port keeps the losers as standbys, so
closing the winner falls back to the next one; two providers ranking level are still an ambiguity.

Closing a graph closes its owned child graphs first and then detaches its nodes in reverse
topological order, consumers before the providers they use; a closed graph refuses new nodes.
`GraphSlot` is the headless container that holds one child graph per identity — a session, a
workspace, a device — and swaps it when the identity changes.

