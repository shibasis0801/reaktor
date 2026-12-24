# Surface plane

Surface defines reusable UI components and their behavior, including how they handle input and expose accessibility information. It also contains the Compose implementation, the UI kit, and platform haptic feedback.

## Modules

| Module | What it does | Visibility | Stage |
| --- | --- | --- | --- |
| `reaktor-surface` | Defines UI component, state, command, and accessibility contracts. | public | experimental |
| `reaktor-surface-compose` | Implements Surface components and interactions in Compose. | public | experimental |
| `reaktor-ui` | Provides shared UI components, design tokens, and themes. | public | experimental |
| `reaktor-tactile` | Plays haptic feedback through platform APIs. | public | experimental |

## Allowed dependencies

- May use Origin.
- May be used by Identity, Views, and Platform.

## Start reading

- [Component contracts](reaktor-surface/src/commonMain/kotlin/dev/shibasis/reaktor/surface/Contract.kt)
- [UI kit overview](reaktor-ui/README.md)

## Formal verification

Surface is **Tier C (excluded)** under the [Formal Verification Sandwich Guide](../formal/README.md). Do not create `formal/` directories in `reaktor-surface`, `reaktor-surface-compose`, `reaktor-ui`, or `reaktor-tactile`. Verify visual tokens, slots, and accessibility with design-file parity tests and Compose/DOM interaction tests.
