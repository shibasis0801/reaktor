# `reaktor-ksp` Formal Verification Boundary

- **Tier:** B (Single-Sided Slice: Lean 4 only) · **Status:** `planned` · **Bond:** `planned`
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Planned Scope

- **Bottom slice (Lean 4):** Pure schema-to-layout compilation invariants for `StructLayoutCalculator.kt` and `StructWireSpec.kt` — decreasing-alignment packing guarantees zero inter-field padding, deterministic field offsets across all emitted targets (Kotlin, C++23, TypeScript, Static Hermes, C#, Python), `@FieldId` uniqueness, and Rev 4 header constant consistency.
- **No TLA+ slice:** KSP2 processors are deterministic pure build-time transforms with no concurrent runtime protocol.

## Bond Plan (Anti-Shelfware)

- **Bond 2 (Lean 4 ↔ Code):** Export canonical `@Struct` test schemas and exact expected byte offsets/strides from Lean 4 and assert equality against `StructLayoutCalculator` outputs in `:reaktor-ksp` / `:reaktor-struct:jvmTest`.

## Explicitly Assumed / Out of Scope

- Google KSP2 symbol resolver correctness, Kotlin compiler front-end AST fidelity, and target compiler codegen for emitted C++/TS/C#/Python files.

## Dynamic Gap Checks

- End-to-end KSP codegen & cross-language parity tests (`CompilerAndKspEndToEndTest.kt` and `reaktor-struct/parity/run_parity.py`).
