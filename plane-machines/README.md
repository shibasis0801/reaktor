# Machines plane

Machines manages the computers and devices that run Reaktor workloads. It measures capacity, decides when builds can run, and provides device controls for inspection and testing.

## Modules

| Module | What it does | Visibility | Stage |
| --- | --- | --- | --- |
| `reaktor-cluster` | Tracks machine capacity, build admission, workloads, storage, and processes. | public | experimental |
| `reaktor-idb` | Starts and connects to idb companions for Apple device and simulator tools. | public | experimental |
| `reaktor-devices` | Provides common inspection and test controls for Android, Apple, and browser targets. | public | experimental |

## Allowed dependencies

- May use Origin.
- May be used by Build, Cloud, Observability, and Agentic.

## Start reading

- [Cluster overview](reaktor-cluster/README.md)
- [Device tools](reaktor-devices/src/jvmMain/kotlin/dev/shibasis/reaktor/tooling/DeviceTools.kt)

## Formal verification

Machines applies a **Tier B (TLA+ only)** slice to `reaktor-cluster` for distributed build admission, capacity leases, and worktree locks, and excludes device/companion wrappers. Follow the [Formal Verification Sandwich Guide](../formal/README.md).

| Module | Tier | Languages | Status | Proof boundary |
| --- | --- | --- | --- | --- |
| `reaktor-cluster` | **B** | TLA+ | planned | [formal/README.md](reaktor-cluster/formal/README.md) |
| `reaktor-devices`, `reaktor-idb` | **C** | none | excluded | External CLI/daemon wrappers; do not add `formal/` |
