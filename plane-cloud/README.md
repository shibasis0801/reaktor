# Cloud plane

Cloud connects Reaktor to cloud resources and provides a shared way to inventory them. It also supplies the Kotlin runtime bindings for Cloudflare Workers.

## Modules

| Module | What it does | Visibility | Stage |
| --- | --- | --- | --- |
| `reaktor-cloud` | Provides infrastructure inventory and clients for cloud services. | public | experimental |
| `reaktor-cloudflare` | Provides Kotlin bindings and runtime adapters for Cloudflare Workers. | public | experimental |

## Allowed dependencies

- May use Origin, Data, Identity, Work, Build, and Machines.
- May be used by Platform and Agentic.

## Start reading

- [Cloud inventory overview](reaktor-cloud/README.md)
- [Cloudflare Workers runtime](reaktor-cloudflare/README.md)

## Formal verification

Cloud is **Tier C (excluded)** under the [Formal Verification Sandwich Guide](../formal/README.md). Do not create `formal/` directories in `reaktor-cloud` or `reaktor-cloudflare`: provider adapters wrap external cloud APIs, while shared reconcile-loop, durability, and effect-gating invariants belong in `plane-work` (`reaktor-work`, `reaktor-gate`). Verify this plane with contract fixtures, dry-run plans, and platform tests.
