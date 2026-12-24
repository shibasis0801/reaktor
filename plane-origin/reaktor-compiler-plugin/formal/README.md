# `reaktor-compiler-plugin` Formal Verification Boundary

- **Tier:** B (Single-Sided Slice: Lean 4 only) · **Status:** `planned` · **Bond:** `planned`
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Planned Scope

- **Bottom slice (Lean 4):** Per-rule K2 FIR/IR lowering soundness (Reaktor V3 `thm:refinement` rule-level evidence):
  - `StructStr16LoweringPass.kt` — bit-vector equivalence (`bv_decide`) between `Str16.eqConst(buf, off, lit)` and lowered little-endian 64-bit word comparisons across all lengths `0..12` and UTF-8 edge bytes.
  - `StructJvmRecordPass.kt` — eligibility predicate ensuring `@JvmRecord` is synthesized if and only if the `@Struct data class` has immutable `val`-only primary constructor properties and legal JVM record constraints.
- **No TLA+ slice:** Compiler FIR/IR passes are pure deterministic AST/IR rewrites.

## Bond Plan (Anti-Shelfware)

- **Bond 2 (Lean 4 ↔ Code):** Export golden `Str16` byte/word test vectors (lengths 0–13, NUL bytes, non-ASCII UTF-8) and `@JvmRecord` eligibility fixtures from Lean 4 and assert match in compiler-plugin integration tests.

## Explicitly Assumed / Out of Scope

- Kotlin K2 FIR/IR host infrastructure, JVM bytecode emitter, and HotSpot JIT optimizations.

## Dynamic Gap Checks

- `:reaktor-struct:jvmTest` (`CompilerAndKspEndToEndTest`) and JVM bytecode / runtime reflection verification of synthesized `@JvmRecord` classes.
