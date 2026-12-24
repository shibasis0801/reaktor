# reaktor-ffi

**One contract, one verified binary layout, three locality tiers** for polyglot inter-runtime communication across Reaktor Origin.

`reaktor-ffi` unites:
- **`reaktor-struct` (Rev 4)** as the single verified, 8-byte-aligned, zero-copy binary ABI across memory, FFI pointers, POSIX `mmap` shared arenas, and network frames,
- **`reaktor-service`** as the single Kotlin `Service` contract interface (`call`, `stream`, `topic`, `queue`, `Wire.Binary`, `BinaryCodec<T>`, and the three-rung `F0`/`F1`/`F2` execution ladder), and
- **`reaktor-graph-runtime`** (V1 runtime aligned with V3 semantics; never built on deprecated Graph V2) for transparent 1-line locality swapping via `RuntimePlace`.

## Package & Source Hierarchy

- `src/commonMain/cpp/include/reaktor/ffi/RffiAbi.h` — Stable C11 ABI (`rffi_call_sync`, `rffi_call_sync_len`, `rffi_batch_call`, `rffi_shm_*`, `rffi_net_*`, 16-byte `rffi_frame_header_t`, `rffi_status_t`).
- `src/commonMain/cpp/rffi/` — C++23 core:
  - `RffiStructVerify.hpp` — Fast linear `reaktor-struct` Rev 4 header/bounds/alignment verifier.
  - `RffiRegistry.{hpp,cpp}` — Single-word 64-bit generational handle table, atomic drain barrier, coherent handler publication, and batched dispatch.
  - `RffiShmRing.{hpp,cpp}` — **Tier 2** SHM v2 descriptor rings, scoped loans, process ownership and bounded doorbell waits.
  - `RffiNetTransport.{hpp,cpp}` — **Tier 3** multiplexed binary `RFFI/1` TCP with authenticated admission, coalesced replies, and a 64-slot promise cache for 1-RTT pipelining.
- `src/commonMain/kotlin/dev/shibasis/reaktor/ffi/`
  - `protocol/RffiProtocol.kt` — 16-byte `RFFI/1` frame codec and bijective `rffi_status_t` ↔ `reaktor-service` 4-way `CallFailure` (`Rejected`, `Unavailable`, `OutcomeUnknown`, `ContractDrift`) mapping.
  - `tier1/InProcessFfiLink.kt` — Tier-1 `Link` supporting Rung `F0` (`callSync`/`directHandle`), `F1` (`transmitFast`), and `F2` (`transmit`), plus `LocalBinaryRuntime`.
  - `graph/FfiGraphBridge.kt` — `RuntimePlace` (`InProcess`, `LocalProcess`, `RemoteHost`), `Graph.serveFast(...)`, and `Graph.remoteRuntime(...)`.
- `src/jvmMain/kotlin/dev/shibasis/reaktor/ffi/`
  - `tier1/PanamaFfiRuntime.jvm.kt` — JDK 25 Panama FFM bridge to C++23, with optional critical downcalls for declared leaves.
  - `tier2/ShmIpcLink.jvm.kt` — Zero-copy `FileChannel.map` → `MemorySegment` Tier-2 IPC client & `ShmIpcServiceDaemon` (bit-compatible with C++23 `RffiShmRing`).
  - `tier3/NetRpcLink.jvm.kt` — Multiplexed binary `RFFI/1` TCP client & `NetRpcServer` with 1-RTT `callPipelineRaw` and `CreditWindow` flow control.
- `bindings/` — Polyglot Tier-1 bindings & benchmarks for Static Hermes (`static_h` `-typed c_ptr`), Python C-API (`Py_buffer` + `METH_FASTCALL`), C# / .NET (`[LibraryImport]` + `[UnmanagedCallersOnly]`), Go (`cgo` single + `rffi_batch_call`), WebAssembly (Emscripten linear `WebAssembly.Memory`), and cross-surface iOS/Android/Chrome harnesses (`bindings/surfaces/`).
- `formal/` — **Tier A** full-sandwich verification suite (Lean 4 `bv_decide` wire/ABI proofs + 3 TLA+ concurrency/IPC/pipelining specs; see [`formal/README.md`](formal/README.md) and run `python3 formal/check.py --lint --module reaktor-ffi`).

## Transparent Locality Swapping in `reaktor-graph`

Consumer nodes declare `by consumes(AgentMemoryService())` once and never change when the graph root swaps physical locality:

```kotlin
// Mode A: In-process Kotlin F0/F1
graph.serveFast(InMemoryAgentMemory())
// Mode B: In-process C++23 via Panama
graph.remoteRuntime(RuntimePlace.InProcess(NativeRuntimeKind.Cpp23), AgentMemoryService(), factory)
// Mode C: Same-machine zero-copy mmap SHM daemon (e.g. external Redis/SQLite worker)
graph.remoteRuntime(RuntimePlace.LocalProcess(shmName = "agent_memory"), AgentMemoryService(), factory)
// Mode D: Remote host multiplexed binary RFFI/1 TCP with 1-RTT Promise Pipelining
graph.remoteRuntime(RuntimePlace.RemoteHost("10.0.4.12", 9440), AgentMemoryService(), factory)
```

## Runtime v2.1

The JVM loader verifies a detached Ed25519 signature over the exact library file before loading a private copy. Supply the trusted public key and signature to `PanamaFfiRuntime.loadSigned`, or configure the base64 X.509 public key in the JVM property `reaktor.ffi.ed25519` and place the 64-byte signature at `<library>.sig` for `load`. The application must supply the trust anchor independently of the library. Rebuild the native library and Swift header together whenever the ABI changes. The runtime checks the SHA-256 of `RffiAbi.h`, ABI version and layout sizes before creating a handle.

Panama uses ordinary downcalls for callbacks, nested calls and general handlers. Only native built-ins 10 through 14 can use a critical transition, with both slices bounded to 4096 bytes. Native registration rejects caller-supplied leaf flags. Close fences calls and drains servers and channels before retiring the runtime, callbacks and library. If a drain times out, retain the runtime and retry close once the pending work completes.

Mobile and Swift entry points check the same ABI before opening a runtime or channel. Swift callers use `try RffiRuntime(borrowing:)` and `withMappedRegion` for scoped access. Swift `close()` on the runtime returns false while draining. Ring creation accepts 16 to 65,536 power-of-two entries and 64 KiB to 64 MiB of arena space. The creator owns the returned descriptor. Attaching duplicates the supplied descriptor, so the sender and receiver can close independently.

Both implementations of the SHM ring verify each descriptor against its request or response half before accessing the mapped payload. The TCP delta receiver verifies a private candidate before replacing its retained image. Existing TCP peers use RFFI/1. The [RFFI/1.1 common codec](../reaktor-rffi/README.md) is available to transports through the `reaktor-rffi` dependency.

Native loopback TCP peers complete an `RFT1` HELLO within two seconds. They prove possession of a shared 32-byte random key with role-specific HMAC-SHA256 over fresh nonces from both sides. Use the `_authenticated` C entry points across processes and `NetRpcLink.overAuthenticatedTcp` from the JVM. The original C start and connect helpers use a process-local key. The handshake authenticates the peers and the subsequent RFFI/1 frames travel in cleartext.

The native server admits up to 16 TCP connections, including handshakes, and up to 16 streams per connection. It accepts unary payloads up to 32 MiB and stream input up to 2 MiB per frame and queue, with at most 64 queued items per stream. A cancelled stream holds its slot until the callback exits. Runtime close and server stop return `RFFI_ERR_TIMEOUT` if callbacks are still running after 250 ms. Retain the handle and callback resources and retry close after the callbacks finish.

## Legacy Mobile JSON Interop & Deprecated FlexPayload

`InteropRuntime` (`interop/`) continues to serve the existing synchronous mobile JSON JSI/JNI bridge (`Runtime.h`, `RuntimeKernel.cpp`), while `payload/FlexPayload.kt`, `transport/Transport.kt`, and `switch/Switch.kt` are **deprecated** in favor of `reaktor-struct` blocks over `reaktor-service` + `reaktor-ffi`.

## SHM v2 and output growth

Rebuild all native and language bindings together. The C ABI remains version 2 with a new header digest.
SHM peers must both use v2. The 256-byte `ShmHeaderV2` contains a random 16-byte mapping identity, geometry,
a call counter and separate client and server owner words. Each directional control area separates producer,
consumer, data and space notifications on 64-byte lines. After a short spin, a waiter arms the doorbell,
rechecks the condition and parks with a bounded timeout. Linux uses shared futexes.

Prefer `withAnonymousShm` and `withAttachedShm` on the JVM or `rffi_shm_create_fd` and
`rffi_shm_attach_fd_verified` in C. Transfer the descriptor on a trusted local socket. Convey the expected
identity from `rffi_shm_identity` through an authenticated control channel. Reading it from an untrusted
mapping cannot authenticate that mapping. The descriptor stays with its channel and attach duplicates it.
Descriptor-only and named compatibility entry points require a trusted rendezvous. Keep both endpoints
trusted while mapped. Close a native channel only after all operations on that handle have stopped.

Each direction has one publisher. Concurrent callers share a single request budget that includes lock and
space waits. A timeout before publication means unsent. After publication the outcome can be unknown.
The server copies the request and retires it before invoking a handler. A replacement can reclaim a dead
process's role without replaying a dispatched request. Old answers cannot satisfy a later call. Restart the
channel when its generation counter is exhausted.

A request loan returns an opaque generation token. Submission consumes the writable loan and a successful
borrow pins the response until `rffi_shm_release` with the same token. Release unused loans as well.
The Swift closure releases automatically. JVM release invalidates the borrowed segment. Never retain native
pointers beyond these scopes. The Panama grow path dispatches once, caps every reserve at the per-call
limit, copies the final result and frees the native buffer on success or failure.
