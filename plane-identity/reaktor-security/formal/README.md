# `reaktor-security` Formal Verification Boundary

- **Tier:** A (Full Sandwich: TLA+ + Lean 4) · **Status:** `planned` · **Bond:** `planned`
- **Guide:** [`../../../formal/README.md`](../../../formal/README.md)

## Planned Scope

- **Top slice (TLA+):** MLS group lifecycle and concurrency (`MlsEngine.cpp`) — epoch advancement monotonicity, concurrent `Commit` / `Welcome` / `Remove` races, crash-safe durable snapshot export/import without epoch rollback or nonce reuse, and key-package single-use consumption.
- **Bottom slice (Lean 4):** C ABI buffer/envelope bounds (`rsec.h`), canonical AAD framing (`AttachmentCipher.kt`), and state-transition precondition invariants across C++23 and KMM boundaries.

## Bond Plan (Anti-Shelfware)

- **Bond 1 (TLA+ ↔ Code):** Emit JSONL group-epoch / commit / welcome / snapshot-restore traces (`formal/trace.schema.json`) from multi-member `MlsEngine` tests and replay against TLC.
- **Bond 2 (Lean 4 ↔ Code):** Cross-check Lean-generated C ABI header/envelope boundary test vectors against both `MlsEngine.cpp` GoogleTests and KMM `AttachmentCipher` tests.

## Explicitly Assumed / Out of Scope

- Cryptographic soundness of RFC 9420 MLS primitives inside Cisco MLS++ (`mlspp`), HPKE/AEAD cipher implementations, and OS keystore hardware security (`reaktor-secrets` / `reaktor-unlock` are Tier C).

## Dynamic Gap Checks

- Host CMake GoogleTest suite (`src/commonTest/cpp`) under Release + ASan/UBSan and cross-platform KMM encryption integration tests.
