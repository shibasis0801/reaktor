# reaktor-struct ABI Stability Policy & Wire Compatibility Contract

This document defines the normative binary layout, verification contract, schema evolution guarantees, and stability tiers for **`reaktor-struct`** (`spec_version: "0.1.0-rev4.1"`).

All wire constants, byte offsets, slot kinds, feature flags, and verifier status codes are generated from a single source of truth, [`spec/rev4.spec.json`](spec/rev4.spec.json), via [`spec/gen_spec.py`](spec/gen_spec.py) into:

- **C++23 Core A:** `src/commonMain/cpp/include/reaktor_struct/spec.hpp`
- **Kotlin Multiplatform Core B:** `src/commonMain/kotlin/dev/shibasis/reaktor/struct/spec/SpecGenerated.kt`
- **KSP2 Polyglot Generator:** `../reaktor-ksp/src/main/kotlin/dev/shibasis/reaktor/ksp/struct/StructWireSpec.kt`

Run `python3 plane-origin/reaktor-struct/spec/gen_spec.py --check` to verify all three generated artifacts agree bit-for-bit with `spec/rev4.spec.json`.

---

## 1. Fundamental Wire Invariants

| Invariant | Normative Value | Source |
| --- | --- | --- |
| Byte order (endianness) | **Little-endian** for all multi-byte integers, IEEE-754 floats (`F32`/`F64`), references, and lengths | `LittleEndianOps`, `memory.hpp` |
| Wire magic | ASCII `RKSTRUCT` (`[82, 75, 83, 84, 82, 85, 67, 84]`, LE `u64` `0x5443555254534B52`) | `rev4.spec.json` |
| Current wire version | `MAJOR_VERSION = 0`, `MINOR_VERSION = 1` (Rev 4.1) | `rev4.spec.json` |
| Alignment unit | `ALIGN_UNIT = 8` bytes; all heap references are unsigned `u32` counts of 8-byte units (`byteOffset = ref * 8`) | `rev4.spec.json` |
| Max wire alignment | `MAX_ALIGN = 64` bytes (`alignment_pow2` ∈ `0..6`); `@GpuLayout` may pad `rowSize` up to 256 bytes while keeping wire alignment ≤ 64 | `rev4.spec.json`, `StructAnnotations.kt` |
| Format length ceiling | `MAX_IMAGE_BYTES = 34,359,738,360` (`0x7FFFFFFF8`, maximum 8-byte-aligned size addressable by `u32` 8-byte refs) | `rev4.spec.json` |
| Default verifier limits | `maxBytes = 256 MiB` (`268,435,456`), `maxShapes = 65,535`, `maxDepth = 64` (verifier hard-caps depth at `64`) | `RsLimits`, `Limits`, `BlockVerifier.kt`, `Verifier.cpp` |
| Schema cardinality bounds | `MAX_SHAPES = 65,535`, `MAX_FIELDS_PER_SHAPE = 65,535`, `MAX_OPTIONAL_FIELDS = 32,767` | `rev4.spec.json` |
| String / bytes inline bounds | Field `STR`/`BYTES`: `STR_INLINE_MAX = 12` bytes, `STR_PREFIX_BYTES = 8` bytes; `ANY` `STR`/`BYTES`: `ANY_STR_INLINE_MAX = 8` bytes, `ANY_STR_PREFIX_BYTES = 4` bytes | `rev4.spec.json` |
| Concurrency & tiling constants | `SEQLOCK_STRIPE_BYTES = 4,096`, `SEQLOCK_SLOT_STRIDE = 128`, `TILED_ROWS_PER_TILE = 64` | `rev4.spec.json`, `shared_block.hpp` |

---

## 2. Binary Wire Layout (`RKSTRUCT` Rev 4 / 4.1)

### 2.1 Block Header (64 Bytes, Offsets `0..63`)

Every valid block is at least 64 bytes and has an 8-byte-aligned `image_length`.

| Offset | Size | Type | Field | Normative Rules |
| --- | --- | --- | --- | --- |
| `0` | 8 | `byte[8]` | `magic` | Must equal ASCII `RKSTRUCT` (`ERR_BAD_MAGIC`). |
| `8` | 2 | `u16` | `major` | Must equal `MAJOR_VERSION` (`0`) (`ERR_UNSUPPORTED_VERSION`). |
| `10` | 2 | `u16` | `minor` | Must satisfy `minor ∈ [MINOR_VERSION - 1, MINOR_VERSION]` (`0` or `1`) (`ERR_UNSUPPORTED_VERSION`). |
| `12` | 4 | `u32` | `features` | Bitmask of active features; bits outside `availableFeatures(minor)` are rejected (`ERR_UNKNOWN_FEATURE`). |
| `16` | 8 | `u64` | `image_length` | `64 <= image_length <= min(bufLen, limits.maxBytes, MAX_IMAGE_BYTES)` and `image_length % 8 == 0` (`ERR_BAD_LENGTH`). External/owned admission requires `image_length == bufLen`. |
| `24` | 16 | `AnySlot` | `root_any` | Root value slot: `kind` (`+0`), `elem_kind` (`+1`), `u16 shape_id` (`+2`), `u32 length` (`+4`), payload (`+8..+15`). Unused bytes must be `0x00` (`ERR_BAD_ANY_SLOT`). |
| `40` | 4 | `u32` | `shape_count` | `0..min(limits.maxShapes, 65535)`. When `0`, `shape_table_ref` must be `0` (`ERR_BAD_SHAPE_TABLE`). |
| `44` | 4 | `u32` | `shape_table_ref` | 8-byte unit offset to contiguous `shape_count * 32` byte shape header table (`ERR_BAD_SHAPE_TABLE`). |
| `48` | 16 | `byte[16]` | `digest` | If `FEAT_CANONICAL_DIGEST` is set: first 16 bytes of `SHA-256(image[0..47] \|\| 16x0x00 \|\| image[64..image_length-1])` (`ERR_DIGEST_MISMATCH`). If clear: must be 16 zero bytes (`ERR_NONZERO_RESERVED`). |

### 2.2 Header Feature Bits (`features` at Offset `12`)

| Bit | Mask | Name | Status | Availability |
| --- | --- | --- | --- | --- |
| 0 | `1` (`0x1`) | `CANONICAL_DIGEST` | Implemented (`FEAT_KNOWN_MASK`) | `minor >= 0` (Rev 4.0 and 4.1) |
| 1 | `2` (`0x2`) | `TILED_64` | Reserved (unimplemented) | Rejected with `ERR_UNKNOWN_FEATURE` |
| 2 | `4` (`0x4`) | `STRING_INTERN_POOL` | Implemented (`FEAT_KNOWN_MASK`) | `minor >= 1` (Rev 4.1 only; rejected on `minor == 0`) |
| 3 | `8` (`0x8`) | `RS_DELTA` | Reserved (negotiated at RFH1 transport layer) | Rejected with `ERR_UNKNOWN_FEATURE` in block headers |

`FEAT_KNOWN_MASK` is `5` (`CANONICAL_DIGEST | STRING_INTERN_POOL`) for `minor == 1` and `1` (`CANONICAL_DIGEST`) for `minor == 0`. All bits `4..31` are reserved and must be zero.

### 2.3 Shape Header (32 Bytes), Field Entry (16 Bytes), & Array Header (8 Bytes)

**Shape Header (`SHAPE_SIZE_BYTES = 32`):**

| Offset | Size | Type | Field | Notes |
| --- | --- | --- | --- | --- |
| `0` | 8 | `u64` | `fingerprint` | Little-endian first 8 bytes of `SHA-256(RSD1 canonical description)`. |
| `8` | 4 | `u32` | `row_size` | `1 <= row_size <= image_length`, exact multiple of `1 << alignment_pow2`. Unions fix `row_size = 8`. |
| `12` | 2 | `u16` | `field_count` | Number of `FieldEntry` rows (`0..65535`). Unions require `field_count >= 1`. |
| `14` | 2 | `u16` | `optional_count` | Number of optional presence bits (`0..32767`). Unions fix `optional_count = 0`. |
| `16` | 4 | `u32` | `presence_offset` | Byte offset inside the row where the `ceil(optional_count / 8)`-byte presence bitmap starts (`0` when `optional_count == 0`). |
| `20` | 4 | `u32` | `fields_ref` | 8-byte unit offset to `field_count * 16` byte table (`0` if `field_count == 0`). |
| `24` | 4 | `u32` | `name_ref` | 8-byte unit offset to UTF-8 shape name (`0` if `name_length == 0`), zero-padded to an 8-byte boundary. |
| `28` | 2 | `u16` | `name_length` | Byte length of shape name (`0..65535`). |
| `30` | 1 | `u8` | `alignment_pow2` | Power-of-two alignment exponent `0..6` (`1..64` bytes). Unions fix `2` (4 bytes). |
| `31` | 1 | `u8` | `flags` | Bitmask (`SFLAG_KNOWN_MASK = 7`): `1 = NO_HEAP_REFS`, `2 = TILED_LAYOUT`, `4 = UNION`. Unknown bits rejected. |

**Field Entry (`FIELD_SIZE_BYTES = 16`):**

| Offset | Size | Type | Field | Notes |
| --- | --- | --- | --- | --- |
| `0` | 4 | `u32` | `name_ref` | 8-byte unit offset to non-empty UTF-8 field name, zero-padded to 8-byte boundary. |
| `4` | 2 | `u16` | `name_length` | Byte length (`1..65535`). Entries in each shape MUST be strictly increasing by unsigned UTF-8 byte comparison. |
| `6` | 1 | `u8` | `kind` | `SlotKind` code (`1..20`; `0 = NONE` invalid in field entries). |
| `7` | 1 | `u8` | `element_kind` | Element `SlotKind` for `ARRAY`, `MAP`, `FIXED_ARRAY`; must be `NONE (0)` otherwise. |
| `8` | 4 | `u32` | `offset` | Byte offset within the row; aligned to slot alignment and within `[0, row_size - slot_size]`. Unions fix `0`. |
| `12` | 2 | `u16` | `aux` | 1-based `shape_id` for `STRUCT`, `REF`, `UNION`, or `ARRAY`/`MAP` of those; element count for `FIXED_ARRAY`. |
| `14` | 2 | `u16` | `presence` | Bits `0..14`: `0` = required, `1..optional_count` = 1-based presence bit index (contiguous, unique). Bit `15` (`0x8000`) reserved for optional-presence metadata. |

**Array / Map Header (`ARR_SIZE_BYTES = 8`, immediately before element 0):**

| Relative Offset | Size | Type | Field | Notes |
| --- | --- | --- | --- | --- |
| `elem0 - 8` (`+0`) | 4 | `u32` | `length` | Active element count (`length <= capacity`). |
| `elem0 - 4` (`+4`) | 4 | `u32` | `capacity` | Allocated element slots; spare slots `[length, capacity)` and trailing alignment bytes to an 8-byte boundary MUST be zero. |

### 2.4 Slot Kinds (`0..20`)

| Code | Name | Fixed Size | Align | Scalar | Wire Representation |
| --- | --- | --- | --- | --- | --- |
| `0` | `NONE` | `0` | `1` | No | Empty `ANY` slot only (all 16 bytes zero). |
| `1` | `BOOL` | `1` | `1` | Yes | `0x00` (false) or `0x01` (true); any byte `> 1` rejected (`ERR_INVALID_BOOL`). |
| `2`–`5` | `I8`, `I16`, `I32`, `I64` | `1`, `2`, `4`, `8` | `1`, `2`, `4`, `8` | Yes | Two's-complement little-endian signed integers. |
| `6`–`9` | `U8`, `U16`, `U32`, `U64` | `1`, `2`, `4`, `8` | `1`, `2`, `4`, `8` | Yes | Little-endian unsigned integers. |
| `10`–`11` | `F32`, `F64` | `4`, `8` | `4`, `8` | Yes | IEEE-754 little-endian binary32 / binary64. |
| `12`–`13` | `STR`, `BYTES` | `16` | `8` | No | `u32 len` at `+0`. If `len <= 12`: inline payload at `+4..+(4+len-1)`, remaining bytes to `+15` zeroed. If `len > 12`: 8-byte inline prefix at `+4..+11`, `u32` 8B-unit heap ref at `+12..+15`; heap slice zero-padded to 8B boundary. `STR` validated as strict UTF-8. |
| `14` | `STRUCT` | `shape.row_size` | `shape.alignment` | No | Inline nested row (`aux` = 1-based struct shape ID). Acyclic by-value graph required (`ERR_SHAPE_CYCLE`). |
| `15` | `REF` | `4` | `4` | No | Non-zero `u32` 8-byte unit offset to a heap row of shape `aux`. Supports bounded recursion up to `maxDepth`. |
| `16` | `ARRAY` | `4` | `4` | No | Non-zero `u32` 8-byte unit offset to `elem0` (8B array header precedes `elem0`). Valid `element_kind`: `1..15`, `19`, `20`. |
| `17` | `FIXED_ARRAY` | `elem.size * aux` | `elem.align` | No | Inline fixed-count (`aux > 0`) array of scalar elements (`1..11`). |
| `18` | `MAP` | `4` | `4` | No | Array of `(STR key @ +0, value @ alignUp(16, valAlign))` entries (`entryAlign = max(8, valAlign)`). Keys MUST be strictly sorted by unsigned UTF-8 bytes with no duplicates (`ERR_DUPLICATE_MAP_KEY`); inter-field & tail padding zeroed. |
| `19` | `ANY` | `16` | `8` | No | Self-tagged slot (`kind`, `elem_kind`, `u16 shape_id`, `u32 len`, 8B payload). `ANY` `STR`/`BYTES` inline up to 8B with 4B prefix when heap-allocated (`+8..+11` prefix, `+12..+15` ref). |
| `20` | `UNION` | `8` | `4` | No | `u32 tag` (`1..armCount`) at `+0` + `u32` 8B-unit row ref at `+4` pointing to the selected variant's struct row (`aux` = union shape ID). |

---

## 3. Deterministic Row Packing & Canonical Shape Fingerprints (`RSD1`)

Every compiler, code generator, and runtime computes the exact same row layout and 64-bit shape fingerprint:

1. **Row packing (`ShapeDef.finalizeLayout` / `Layout.cpp`):**
   - Sort fields by **descending alignment**; break ties by **declaration order** for untagged structs, or by **ascending numeric `@Tag`** for tagged structs (`taggedShape` / `tagged_shape`).
   - Assign each field the lowest offset aligned to its slot alignment, advancing the cursor by slot size.
   - If `optional_count > 0`, place the `ceil(optional_count / 8)`-byte presence bitmap immediately at `presence_offset = cursor`, advancing the cursor by its byte width.
   - Set `alignment = max(1, initialAlignment, maxFieldAlignment)` and `row_size = alignUp(max(1, cursor), alignment)`.
   - Set `SFLAG_NO_HEAP_REFS` iff no field transitively holds `STR`, `BYTES`, `REF`, `ARRAY`, `MAP`, `ANY`, or `UNION`.
   - Sort the serialized field directory by **unsigned UTF-8 byte order** (`compareUnsignedUtf8`) for `O(log F)` binary lookup.
   - For unions (`SFLAG_UNION`): `row_size = 8`, `alignment = 4`, `optional_count = 0`, `presence_offset = 0`, all arm offsets `0`, arms sorted by unsigned UTF-8 name, 1-based tag = sorted index + 1.

2. **Canonical Shape Description (`RSD1`) & 64-bit Fingerprint (`CanonicalShapes` / `CanonicalDescription.cpp`):**
   - Perform BFS from `root_shape_id` following referenced shapes in field-directory order, assigning deterministic 1-based canonical IDs `1..N`.
   - Serialize: ASCII `"RSD1"` + `u16(N)`, followed for each shape in BFS order by `u16(nameLen) || nameUtf8 || u32(rowSize) || u8(alignPow2) || u8(flags) || u16(optionalCount) || u32(presenceOffset) || u16(fieldCount)`, and for each field entry `u16(fnameLen) || fnameUtf8 || u8(kind) || u8(elemKind) || u32(offset) || u16(mappedAux) || u16(presence)`.
   - Compute `fingerprint = le_u64(SHA-256(RSD1_bytes)[0..7])`.

---

## 4. Verification, Admission, Digest, & Delta Contracts

### 4.1 Verifier Rules (`V1`–`V15`) & Status Codes (`0..23`)

Untrusted buffers MUST pass full verification before any zero-copy read. Both C++23 (`verify_block` / `verify_external_block`) and KMM (`BlockVerifier.verify` / `verifyExternal` / `BlockTemplate.admit`) enforce identical rules and return identical `(status_code, byte_offset)` pairs:

| Code | Status | Rule | Enforced Invariant |
| --- | --- | --- | --- |
| `0` | `OK` | — | Block verified; zero-copy reads are memory- and type-safe. |
| `1` | `ERR_BAD_MAGIC` | `V1` | Header bytes `0..7` are not `RKSTRUCT`. |
| `2` | `ERR_UNSUPPORTED_VERSION` | `V1` | `major != 0` or `minor ∉ {0, 1}`. |
| `3` | `ERR_UNKNOWN_FEATURE` | `V1` | Header `features` has bits outside `availableFeatures(minor)`. |
| `4` | `ERR_BAD_LENGTH` | `V1` | Buffer `< 64`, unaligned `image_length`, out of caller/format limits, or trailing bytes under exact-length admission. |
| `5` | `ERR_NONZERO_RESERVED` | `V1` | Digest bytes `48..63` are non-zero when `FEAT_CANONICAL_DIGEST` is unset. |
| `6` | `ERR_BAD_SHAPE_TABLE` | `V2` | `shape_count` exceeds limit, non-zero `shape_table_ref` with `shape_count == 0`, or table out of bounds. |
| `7` | `ERR_INVALID_SHAPE` | `V3`, `V15` | Invalid alignment/flags/kind/presence/overlap, unsorted field names, or **V15**: stored shape `fingerprint` does not match recomputed `RSD1` fingerprint. |
| `8` | `ERR_SHAPE_CYCLE` | `V4` | Cyclic or excessively deep (`> maxDepth`) by-value `STRUCT` nesting. |
| `9` | `ERR_BAD_REF` | `V5` | Zero, out-of-bounds, or misaligned heap reference (`REF`, `ARRAY`, `MAP`, heap `STR`/`BYTES`). |
| `10` | `ERR_BAD_ARRAY` | `V6` | Invalid element kind, `length > capacity`, size overflow, or array exceeds image bounds. |
| `11` | `ERR_BAD_STRING_BOUNDS` | `V7` | Heap string/bytes payload (including 8-byte alignment tail) exceeds image bounds. |
| `12` | `ERR_BAD_ANY_SLOT` | `V8` | Invalid `ANY` slot kind, non-zero unused bytes, invalid union tag (`tag ∉ 1..armCount`), or shape-kind mismatch. |
| `13` | `ERR_OVERLAP_OWNERSHIP` | `V9` | Two live regions claim the same 8-byte heap unit (except identical `(offset, length)` `STR` slices under `FEAT_STRING_INTERN_POOL`), or recursive traversal depth `> maxDepth`. |
| `14` | `ERR_INVALID_BOOL` | `V10` | Boolean byte is neither `0` nor `1`. |
| `15` | `ERR_NONZERO_PADDING` | `V11` | Non-zero row padding, unused presence bits, unused inline string tail, heap string/name padding, spare array capacity, map padding, or absent optional field bytes. |
| `16` | `ERR_PREFIX_MISMATCH` | `V12` | Inline 8-byte (`FIELD`) or 4-byte (`ANY`) prefix disagrees with referenced heap bytes. |
| `17` | `ERR_INVALID_UTF8` | `V13` | Invalid UTF-8 sequence in any `STR`, shape name, or field name. |
| `18` | `ERR_DUPLICATE_MAP_KEY` | `V14` | Map keys are not strictly increasing in unsigned UTF-8 byte order. |
| `19` | `ERR_SCHEMA_MISMATCH` | `Bind` | Producer and consumer schemas fail `SchemaBinder` compatibility rules. |
| `20` | `ERR_DIGEST_MISMATCH` | `Rev4` | Missing required canonical digest, or computed 128-bit digest mismatches header `48..63` (or delta base/result digest). |
| `21` | `ERR_BORROW_ACTIVE` | `Mem` | Attempt to mutate, grow, or destroy a block while active borrows remain. |
| `22` | `ERR_NOT_COMPACT` | `Exp` | Block contains unowned slack bytes or spare array capacity when compactness is required. |
| `23` | `ERR_INVALID_DELTA` | `Rev4` | Malformed, truncated, out-of-bounds, or trailing-byte `RSDLTA01`/`RSDLTA02` patch. |

### 4.2 Admission Profiles

- **Remote / Untrusted Ingress (`Admission.REMOTE`, `BlockVerifier.verifyExternal`, `verify_external_block`):** copies input into a private owned snapshot (eliminating TOCTOU races), requires `FEAT_CANONICAL_DIGEST`, enforces exact length (`image_length == buffer.size`), recomputes every shape fingerprint (**V15**), and verifies the expected `rootShapeId`.
- **Local Trusted Storage (`Admission.LOCAL_FILE`):** permits legacy images with `FEAT_CANONICAL_DIGEST == 0` (verifying header bytes `48..63` are all zero) while still verifying all structural, ownership, padding, UTF-8, and map-key invariants.

### 4.3 Delta & Chunk Sidecar Formats

| Format | Magic | Header Size | Digest Basis | Scope & Semantics |
| --- | --- | --- | --- | --- |
| Fixed-size sparse delta | `RSDLTA01` | 44 bytes | Canonical 128-bit digest (`bytes 48..63` zeroed) | `[0..7]` magic, `[8..23]` `base_digest`, `[24..39]` `new_digest`, `[40..43]` `u32 count`, followed by `(u32 offset_8b, u16 byte_len, byte[byte_len])` entries targeting payload bytes (`offset >= 64`). Preserves header `0..47` and total length. |
| Variable-size relocation delta | `RSDLTA02` | 80 bytes | Exact full-image SHA-256/128 | `[0..7]` magic, `[8..23]` `base_digest`, `[24..39]` `result_digest`, `[40..47]` `u64 base_len`, `[48..55]` `u64 result_len`, `[56..59]` `u32 op_count`, `[60..61]` `u16 op_width (24)`, `[62..63]` `u16 0`, `[64..71]` `u64 literal_len`, `[72..79]` `u64 0`. Opcodes: `COPY (1)`, `LIT (2)`, `ZERO (3)`, `RELOC (4)` (rebases `u32` 8B-unit refs `>= threshold` by signed `i32 delta` over disjoint ordered spans). Negotiated via RFH1 `Capability.RS_DELTA`. |
| Parallel chunk digest sidecar | `RSCHNK01` | 32 bytes | Independent 64 KiB SHA-256/128 leaves | `[0..7]` magic, `[8..11]` `u32 CHUNK_BYTES (65536)`, `[12..15]` `u32 chunk_count`, `[16..23]` `u64 image_length`, `[24..31]` `u64 0`, followed by `chunk_count * 16` leaf hashes. Separate from the block's canonical digest; untouched leaves are reused across delta updates via `rehashTouched`. |

---

## 5. Schema Evolution, Tagged Records, & Minor Negotiation

### 5.1 Minor Version & Feature Negotiation (`WireOffer` / `WireProfile`)

Peers exchange `WireOffer(major, minor, supported, required)` (defaults: `major = 0`, `minor = 1`, `supported = FEAT_KNOWN_MASK (5)`, `required = FEAT_CANONICAL_DIGEST (1)`):

1. `major` must match both peers and `MAJOR_VERSION (0)`.
2. Negotiated minor is `min(local.minor, peer.minor, MINOR_VERSION)` and must lie within the **N-1 compatibility window** `[MINOR_VERSION - 1, MINOR_VERSION]` (`0..1`).
3. Selected features = `local.supported & peer.supported & availableFeatures(negotiatedMinor)`.
4. Negotiation succeeds iff `(local.required | peer.required)` is a subset of the selected features — required security/integrity bits cannot be downgraded.
5. `WireProfile.accepts(image, limits)` strictly binds admitted images to the agreed `(minor, features)` pair and runs full owned verification.

### 5.2 Tagged Records (`@Tag`) & Enum Identity

- **Tagged records:** Annotate every property with a distinct positive 31-bit `@Tag(n)` (`n > 0`). Kotlin `taggedShape` and C++ `tagged_shape` encode wire field keys as `#` followed by 8 lowercase hexadecimal digits (e.g., `@Tag(2)` → `#00000002`, `@Tag(17)` → `#00000011`), preserving numeric tag order under unsigned UTF-8 directory sorting.
  - **Rules:** Retain a field's `@Tag` when renaming it; **never recycle a retired tag**; declare newly added fields read by newer consumers as optional/nullable or defaulted. `ReaktorStructFormat` reserves a presence bit for every nullable or defaulted tagged property even when null/absent, keeping a null value distinct from a field omitted by an older schema.
- **Tagged enums:** Annotate every enum entry with a unique non-negative `@Tag(n)` (`n >= 0`) (or use `EnumTags<E>`) to pin wire values independently of Kotlin/C++ declaration order. Untagged enums retain ordinal encoding.

### 5.3 Forward & Backward Schema Evolution (`SchemaBinder` / `SchemaBinder.cpp`)

Because every `RKSTRUCT` block embeds its producer shape table, readers resolve fields against the producer layout at bind time (fast-pathing to `ConvertOp.DIRECT` when canonical `RSD1` descriptions match byte-for-byte):

- **Guaranteed Compatible (Forward & Backward):**
  - Reordering fields in source declarations.
  - Renaming fields in `@Tag`-annotated records (wire key `#xxxxxxxx` is unchanged).
  - **Forward compatibility (newer reader ← older writer):** adding optional/nullable fields to the consumer (`ConvertOp.ABSENT` yields default/null).
  - **Backward compatibility (older reader ← newer writer):** writer adding extra fields (unknown fields in the embedded shape table are safely skipped during binding).
  - **Lossless numeric widening (producer → consumer):** `I8 → I16 → I32 → I64`, `U8 → U16 → U32 → U64`, `F32 → F64`.
  - **Union evolution:** consumer adding new union arms (all producer arms must exist in consumer).
- **Explicitly Rejected (`ERR_SCHEMA_MISMATCH`):**
  - Producer omits a field required by consumer, or provides an optional field where consumer demands a required field.
  - Narrowing (`I64 → I32`, `F64 → F32`), signedness changes (`I32 ↔ U32`), or unrelated kind changes (`I32 → STR`).
  - Changing `ARRAY` or `MAP` `element_kind`, or changing `FIXED_ARRAY` `element_kind` or element count (`aux`).
  - Changing a shape between `STRUCT` and `UNION`, or producer emitting a union variant unknown to consumer.

---

## 6. Cross-Language Layout Oracle & Formal Verification Gates

Every change touching wire layout, verifier rules, evolution binding, or code generation must preserve agreement across all verification gates:

1. **Spec Generation Parity:** `python3 plane-origin/reaktor-struct/spec/gen_spec.py --check` enforces bit-exact agreement between `rev4.spec.json`, `spec.hpp`, `SpecGenerated.kt`, and `StructWireSpec.kt`.
2. **Dual-Core C++23 ↔ KMM Parity & Fuzzing (`parity/run_parity.py`):**
   - Bit-for-bit `SHA-256` equality between Core A (C++23) and Core B (KMM) across `Person` (`n = 0, 1, 256, 20000`, feature masks `0`, `CANONICAL_DIGEST`, `CANONICAL_DIGEST | STRING_INTERN_POOL`) and complex nested/optional/map fixtures.
   - Ping-pong compaction parity: `cpp_compact(kmm_block) == kmm_compact(cpp_block)`.
   - Zero-divergence differential verification (`(status_code, byte_offset)`) across targeted `V1`–`V14` adversarial mutations + 1,000 randomized fuzz inputs.
   - Live C++23 compilation & execution of KSP2-generated headers reading KMM-encoded blocks with identical `constexpr` fingerprints.
3. **Polyglot Layout Agreement:** KSP2 (`reaktor-ksp`), K2 FIR/IR (`reaktor-compiler-plugin`), C++23 (`reaktor-struct`), TypeScript/Static Hermes (`reaktor-ts`), Python (`reaktor-python`), Swift, C#, and GLSL/WGSL (`@GpuLayout`) share identical row sizes, field offsets, and `RSD1` fingerprints (`TaggedLayoutTest`, `CompilerAndKspEndToEndTest`, `PolyglotVerticalSliceTest`).
4. **Tier A Formal Verification Sandwich (`formal/README.md`):**
   - **Lean 4 (`formal/ReaktorStruct.lean`, zero `sorry`, zero custom axioms):** machine-checks 8-byte alignment laws, header/region verification soundness (`verifyBlock_iff_safe`, `verified_field_in_bounds`, `minimalBlock_always_valid`), `bind_shape` memory safety and optional forward-compatibility (`bindField_sound`, `bindField_optional_forward_compat`), sparse `RS_DELTA` precision/commutativity/associativity/header preservation, union tag/row bounds (`verifyUnionSlot_sound`), and bounded recursive `REF` termination. Exports a deterministic wire vector checked by JVM tests.
   - **TLA+ (`formal/SeqlockStripe.tla`):** verifies that a committed reader never observes torn words; bonded to native C++23 (`formal/stripe.cpp`) via `SeqlockStripeBondTest`.

---

## 7. Stability Tiers & Breaking-Change Policy

| Tier | Surface | Compatibility Commitment | Change Policy |
| --- | --- | --- | --- |
| **Tier 1: Stable Wire ABI** | `spec/rev4.spec.json`, 64B `RKSTRUCT` header, 32B shape header, 16B field entry, 8B array header, `SlotKind` `0..20`, `RSD1` canonical fingerprint, `SHA-256/128` canonical digest, `#xxxxxxxx` `@Tag` encoding, `RSDLTA01` / `RSDLTA02` / `RSCHNK01`, verifier rules `V1`–`V15` | **Backward- and N-1 minor-compatible** across all Rev 4.x (`major = 0`) releases. Existing verified wire bytes remain readable across all supported languages. | **Minor bump (`minor += 1`):** additive optional feature bits only, gated via `WireOffer`, preserving N-1 minor admission (`MINOR_VERSION - 1..MINOR_VERSION`). **Major bump (`major += 1`):** mandatory for any change to header offsets, alignment unit, existing `Kind` codes/sizes, `RSD1` encoding, digest algorithm, or tightening verification in a way that rejects previously valid Rev 4.x blocks. |
| **Tier 2: C ABI & Core Runtime** | `reaktor_struct.h` (`rs_block`, `rs_view`, `rs_limits`, `rs_error`, `rs_status`, lifecycle/borrow/verify/SIMD entrypoints), `BlockTemplate.admit`, `VerifiedImage`, `BorrowedImage`, `WireOffer`, `WireProfile`, `SchemaBinder`, `RsDelta`, `ChunkDigest`, `@Tag`, `EnumTags` | **Pre-1.0 / Experimental (`Stage.Experimental` in `ReaktorPlanes`).** Numeric `rs_status` values `0..23` are append-only and never reassigned. Source/ABI signatures stabilize on promotion to `Stage.Beta` / `Stage.Stable` (tracked via Kotlin binary compatibility API dumps). | Breaking C or Kotlin signature changes before `Stage.Stable` must be called out in release notes and keep Tier 1 wire compatibility intact. |
| **Tier 3: Experimental Tooling & Extensions** | `LayerRoot`, `StackManifest`, `BlockStream`, `DynamicStruct`, `SharedBlock`, `reaktor-compiler-plugin` K2 IR lowering, `reaktor-ksp` emitters, reserved feature bits (`TILED_64`, header `RS_DELTA`) | **Evolving.** APIs and internal representations may change between releases while respecting Tier 1 wire invariants. | Must pass `spec/gen_spec.py --check`, `formal/check.py --lint --module reaktor-struct`, dual-core parity (`parity/run_parity.py`), and `:reaktor-struct` multi-platform tests before merge. |
