# reaktor-rffi

The RFFI/1.1 wire codec, session state machine, and RSDLTA02 delta codec are available from common Kotlin. The module depends on `reaktor-state`. Socket I/O and peer authentication belong to the transport.

## RFFI/1.1 wire

Integers are little-endian. The 16-byte envelope starts with `RF`, then the version nibble `1` and frame-kind nibble, one byte of flags, a u32 call ID, a u32 operation ID or status, and a u32 payload length. The frame limit includes the envelope.

Each peer sends a `KIND_HANDSHAKE` before application traffic. The frame is capped at 4 KiB, including the envelope, and its flags, call ID, and operation ID are zero. Its `RFH1` payload has a 64-byte fixed prefix.

| Offset | Type | Field |
| --- | --- | --- |
| 0 | byte[4] | `RFH1` |
| 4 | u16 | HELLO version, 1 |
| 6 | u16 | Fixed prefix size, 64 |
| 8 | u16 × 2 | Minimum and maximum protocol versions, normally `0x0101` |
| 12 | u32 | Auth scheme, 1 peer credentials, 2 bearer over TLS, 3 device key, 4 mTLS |
| 16 | u64 | Capabilities, bits 0–7 in order `DEADLINE`, `CANCEL_ANY`, `CREDIT_BYTES`, `PIPELINE2`, `RS_DELTA`, `GOAWAY`, `ERR_DETAIL`, `EXT` |
| 24 | u32 × 4 | Maximum frame bytes, stream window bytes, stream window items, maximum streams. Defaults are 16 MiB, 256 KiB, 64, and 64 |
| 40 | u64 | Fencing epoch |
| 48 | u32 | Service contract count |
| 52 | byte[12] | Reserved, all zero |
| 64 | (u64, u64)[] | Service hash and contract hash pairs in strictly increasing unsigned service-hash order |

`RffiSession` emits `Authenticate` with the peer HELLO. The transport verifies the peer under the negotiated scheme and reports its verdict and epoch. The authenticated epoch must match both HELLOs. Transports with successive sessions for one authenticated peer share a `SessionEpochFence`, which admits strictly increasing unsigned epochs and advances only after successful authentication. Both HELLOs and successful authentication are required before frame delivery. The session intersects capability masks and takes the smaller value for each limit. Each local service contract must match its peer entry.

`KIND_CREDIT` carries a positive u32 byte grant and a zero u32 reserved word. The envelope identifies the stream. A sender reserves an item slot and at least one byte before sending an item. A receiver acknowledges processed items in order. Each byte grant replenishes the byte budget and frees the slots of items it fully credits.

`KIND_GOAWAY` carries a u32 last accepted call ID, a u32 reason, and a u64 epoch. The receiver stops opening calls and drains accepted work. An epoch mismatch fences the session. `FLAG_HAS_DEADLINE` prefixes the payload with an i64 deadline in milliseconds. `FLAG_EXT` marks an extension payload and requires the negotiated extension capability.

## RSDLTA02

The 80-byte header carries the magic, base and result SHA-256/128 digests, u64 base and result lengths, u32 operation count, u16 operation width (24), a zero u16, u64 literal length, and a zero u64. The literal pool follows the operation table and is padded with zero bytes to an eight-byte boundary.

Each operation begins with a u32 opcode and u32 byte length. `COPY` (1) and `LIT` (2) specify a u64 offset into the base image or literal pool. `ZERO` (3) emits zero bytes. These three operations append at the result cursor and reserve their unused operands as zero. `RELOC` (4) specifies a u64 output offset, u32 threshold, and signed i32 delta. It scans an already emitted span of little-endian u32 references and rebases values at or above the threshold. Reference values are in eight-byte image units. Relocation spans are ordered and disjoint.

The codec checks lengths, extents, and rebase arithmetic before allocating the result. It verifies the digest before returning the candidate. RSDLTA02 hashes the complete bytes of each image.

## Compatibility inventory

| Profile | Shared encoding | Profile-specific interpretation |
| --- | --- | --- |
| RFH1 / 1.1 | Hello, envelope, status, negotiated capabilities | Bit 7 is EXT. Deadlines occupy eight bytes. RS_DELTA enables RSDLTA02. |
| Legacy JVM and native / 1 | Envelope and numbered statuses | Bit 7 is credit flow. PIPELINED references a whole answer via u32 parent, u16 65535, u16 zero. The stream contract selects fixed RSDLTA01. |
| DevTools / 1 | Envelope, UTF-8 FNV-1a operation IDs, statuses and LegacyDelta | Versioned empty HANDSHAKE intersects flags. Named calls use two u32-length fields. Deltas require both offers. |
| Sidecar / 2 | Envelope and legacy credit flag | Relative u32 deadlines, HTTP-style 200, 401 and 504 statuses. Struct payloads remain service-specific. |
| Device and local peers / 1.1 | Canonical Hello, limits, contracts and envelope | Device keys and local peer credentials use different authentication policies. |

The legacy service named-call payload starts with a u16 byte length and consumes the remaining bytes as the body.
The legacy ABI also allows bounded u16 byte offset and length pairs. Structured field selection requires a negotiated pipeline contract. A legacy receiver must reject a selector it cannot interpret.

## Portable unary contracts

Export `Service.rffiDescriptor().canonical` from the FFI module as UTF-8. Every operation needs concrete
binary request and response formats and nonzero schema identities. A declared deadline requires the
deadline capability. The optional export callback adds required bits. Channels have no binary descriptor
and cause export to fail. The descriptor includes unsupported operations so peers agree
on the whole service definition before choosing which calls to admit.

RFD1 uses tab-separated fields and LF-terminated lines. The header holds `RFD1`, the service name and a
positive decimal version. Rows hold the operation ID, name, family, request and response identities,
effect, idempotency and required capabilities. Sort by unsigned operation ID. Encode integers in fixed-width
lowercase hex, with `format/digest` using 8 and 16 digits respectively. The ID is FNV-1a32 over UTF-8
`service@version/operation`. The HELLO pair uses FNV-1a64 over `service@version` and all descriptor bytes,
including the final LF. The parser rejects collisions, aliases and noncanonical ordering. These identifiers
check interoperability. The transport authenticates peers independently.

From this directory, generate all seven targets with `python3 -B sdk/generate.py --descriptor service.rfd --out generated`.
The checked-in fixture is `sdk/probe.rfd`. Run `python3 -B sdk/generate.py` to refresh its binding sections
and Kotlin vectors, or add `--check` to detect drift. `python3 -B sdk/conformance.py` runs the C++, TypeScript,
Python, Swift, Go and .NET drivers against `sdk/vectors.tsv`. The Kotlin common test `ServiceDescriptorTest`
consumes the same vectors and the generated `GeneratedBinding.kt`.

Bind only after HELLO and authentication, using the peer's contract pair and negotiated frame limit.
Kotlin `ContractSession` checks this sequence and reserves the call ID. Share its epoch fence across
successive sessions for one authenticated peer. Other hosts provide their own transport, authentication
and call tracking. The portable bindings handle pre-encoded unary payloads in a single unflagged frame.
The limit includes the 16-byte header. Nonzero answer status is a remote error. Unknown IDs, streaming,
required extensions, mismatched contracts, extra bytes and invalid flags fail explicitly.
