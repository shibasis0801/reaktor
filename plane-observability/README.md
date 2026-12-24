# Observability plane

Observability records what an application is doing and how it performs. It provides shared tools for tracing, analytics, performance measurement, and live inspection.

## Modules

| Module | What it does | Visibility | Stage |
| --- | --- | --- | --- |
| `reaktor-telemetry` | Connects app and service activity to tracing, analytics sinks, and crash reporting. | public | experimental |
| `reaktor-performance` | Collects performance measurements and defines shared reports and budgets. | public | experimental |
| `reaktor-devtools` | Connects running apps to a workbench for live graph and behavior inspection. | public | experimental |
| `reaktor-analytics` | Queues, receives, and delivers application analytics events. | public | experimental |

## Allowed dependencies

- May use Origin, Data, Work, and Machines.
- May be used by Agentic and Platform.

## Start reading

- [Performance measurement overview](reaktor-performance/README.md)
- [Live inspection overview](reaktor-devtools/README.md)

## Formal verification

Observability is **Tier C (excluded)** under the [Formal Verification Sandwich Guide](../formal/README.md). Do not create `formal/` directories in `reaktor-telemetry`, `reaktor-performance`, `reaktor-devtools`, or `reaktor-analytics`. Verify this plane with coverage tests, span-join integration tests, and benchmark budgets.
