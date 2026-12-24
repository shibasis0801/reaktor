# Struct proof boundary

Tier A is active and bonded. See the [coverage ledger](../../../formal/COVERAGE.md).

## Scope

[SeqlockStripe](SeqlockStripe.tla) checks that a committed reader never observes unequal words
under the finite reader and writer bounds in the TLC configuration. [ReaktorStruct](ReaktorStruct.lean)
proves alignment, abstract region and field bounds, evolution rules and fixed-size patch laws.

## Implementation bonds

- SeqlockStripeBondTest builds [the native recorder](stripe.cpp) with C++23. It samples both words
  during a write and through the following read. TLC checks the observations against the writer path.
- Lean exports the RKSTRUCT signature, major and minor version, header length and eleven alignment results.
  The JVM test checks generated constants and the Kotlin alignment routine against the same vector.
- Running `python3 spec/gen_spec.py --check` from the module checks C++, Kotlin and KSP output without writing.

## Assumed behavior and dynamic gaps

The abstract header predicate omits full decoder checks for features, shapes and digests.
The trace does not establish memory ordering across platforms. Native stress tests, sanitizers and
cross-core parity checks cover compiler and hardware behavior. BlockStreamTest covers variable-length
patches, recovery, domain validation and chunk sidecars beyond the fixed-size model.
