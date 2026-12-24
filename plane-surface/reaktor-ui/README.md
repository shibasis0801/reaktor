# reaktor-ui

> **Stability: Early** - Functional for current scope; standardized onto MachineSignal tokens and `reaktor-surface` contracts.

`reaktor-ui` is the shared UI layer for Reaktor apps, providing MachineSignal tokens, `reaktor-surface` Compose appearances, and shared cross-platform UI helpers.

## Platforms

Android (Compose), iOS (Compose), JVM (Compose Desktop), JavaScript/Web (Compose + TypeScript package)

## What it contains

### MachineSignal & `reaktor-surface` appearances

- `MachineSignalTokens` / `MachineSignalSurface` - MachineSignal design tokens (Dark, Light, Matrix modes), `SurfaceSchema` lowering, and WCAG contrast audit
- `MachineSignalAppearances` / `KitContracts` - `reaktor-surface` contract appearances covering all Surface contracts plus MachineSignal kit contracts

### Application shell & platform helpers

- `GraphApplication` / `Theme` - Application root shell and theme slot (`Wrap`, `ButtonPrimary`, `TextView`)
- `PlatformControls` / `ReduceMotion` / `Snapshot` / `Contrast` - Platform switches/choices, reduced-motion hooks, PNG snapshots, and WCAG contrast helpers
- `Form` / `FormTextField` / `MoneyFields` - Structured form state and validation
- `ElementIdentity` - Compose inspection element identity bridge
- `materialRipple` - Plain Compose `IndicationNodeFactory` backed by Material 3 ripple alphas

## Design goals

- Keep visual language consistent across products via MachineSignal tokens and `reaktor-surface` contracts
- Avoid product code hardcoding sizes, spacing, and semantic colors
- Keep Material3 surface area minimal (theme interop, ripple, and platform controls; icons live in `reaktor-surface` `Glyphs`)

## Dependencies

- `reaktor-core`, `reaktor-io`, `reaktor-surface-compose`, `reaktor-graph`
- Compose runtime, foundation, material3, backhandler
