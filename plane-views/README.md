# Views plane

Views builds interactive tools for inspecting graphs, arranging boards, and editing code. It includes both the shared canvas controls and the views that work with Reaktor data.

## Modules

| Module | What it does | Visibility | Stage |
| --- | --- | --- | --- |
| `compose-flow` | Provides canvas controls for panning, zooming, and pointer gestures. | public | experimental |
| `reaktor-blueprint` | Lays out and renders Reaktor graphs for inspection and editing. | public | experimental |
| `reaktor-code-editor` | Provides a Compose source editor with syntax highlighting and completion. | public | experimental |

## Allowed dependencies

- May use Origin, Surface, Work, and Build.
- No other plane may use Views.

## Start reading

- [Canvas controls](compose-flow/README.md)
- [Blueprint graph model](reaktor-blueprint/src/commonMain/kotlin/dev/shibasis/reaktor/blueprint/BlueprintModel.kt)

## Formal verification

Views is **Tier C (excluded)** under the [Formal Verification Sandwich Guide](../formal/README.md). Do not create `formal/` directories in `compose-flow`, `reaktor-blueprint`, or `reaktor-code-editor`. Pure graph-mutation or patch-independence laws belong in `plane-origin` or `plane-work`; verify Views with layout, gesture, and UI snapshot/interaction tests.
