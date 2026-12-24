import CReaktorFfi
import Dispatch
import Foundation

/// Four-way Reaktor Service outcome category mapped bijectively from `rffi_status_t`.
public enum RffiOutcomeKind: Sendable, Equatable {
    case rejected
    case unavailable
    case outcomeUnknown
    case contractDrift
}

/// Typed Swift error corresponding to any non-OK `rffi_status_t` code.
public struct RffiError: Error, Equatable, Sendable {
    public let statusCode: UInt32
    public let kind: RffiOutcomeKind
    public let message: String

    public init(statusCode: UInt32, message: String = "") {
        self.statusCode = statusCode
        switch statusCode {
        case 100...199: self.kind = .rejected
        case 200...299: self.kind = .unavailable
        case 300...399: self.kind = .outcomeUnknown
        default: self.kind = .contractDrift
        }
        self.message = message.isEmpty ? "RFFI error status=\(statusCode)" : message
    }
}

private enum NativeABI {
    static let maxBytes = 64 * 1024 * 1024
    static let identity: [UInt32] = [
        0xdb2599cc, 0xdafe2fb8, 0xd5395038, 0x9801c3fb,
        0xe17878f4, 0x334155ea, 0x237be4e2, 0x35f67659,
        2, 0x18201008
    ]

    static func verify() throws {
        guard identity.indices.allSatisfy({ rffi_abi_identity(UInt32($0)) == identity[$0] }) else {
            throw RffiError(statusCode: RFFI_ERR_CONTRACT_DRIFT.rawValue, message: "Native ABI mismatch")
        }
    }

    static func check(_ length: Int, _ capacity: Int) throws {
        guard (0...maxBytes).contains(length), (0...maxBytes).contains(capacity) else {
            throw RffiError(statusCode: RFFI_ERR_INVALID_ARG.rawValue)
        }
    }

    static func result(_ value: Int32, capacity: Int) throws -> Int {
        guard value != Int32.min, Int(value) <= capacity else {
            throw RffiError(statusCode: RFFI_ERR_CONTRACT_DRIFT.rawValue)
        }
        if value < 0 { throw RffiError(statusCode: UInt32(-value)) }
        return Int(value)
    }
}

/// A synchronous ring or socket has one consumer. A concurrent close fences new operations
/// immediately and leaves the in-flight owner responsible for releasing the pointer.
private final class NativeResource: @unchecked Sendable {
    private let lock = NSLock()
    private let pointer: OpaquePointer
    private let release: (OpaquePointer) -> Void
    private var busy = false
    private var closing = false

    init(_ pointer: OpaquePointer, release: @escaping (OpaquePointer) -> Void) {
        self.pointer = pointer
        self.release = release
    }

    func acquire() throws -> OpaquePointer {
        try lock.withLock {
            guard !closing else { throw RffiError(statusCode: RFFI_ERR_CLOSED.rawValue) }
            guard !busy else { throw RffiError(statusCode: RFFI_ERR_BACKPRESSURED.rawValue) }
            busy = true
            return pointer
        }
    }

    func end() {
        let drain = lock.withLock {
            busy = false
            return closing
        }
        if drain { release(pointer) }
    }

    func close() {
        let drain = lock.withLock {
            guard !closing else { return false }
            closing = true
            return !busy
        }
        if drain { release(pointer) }
    }
}

/// Swift 6 noncopyable zero-copy view over a shared-memory response slice borrowed from
/// `rffi_shm_submit_borrow`. Cannot escape its closure or be retained across ring wraparound.
public struct BorrowedShmSlice: ~Copyable {
    public let bytes: UnsafeRawBufferPointer

    public init(pointer: UnsafePointer<UInt8>?, count: Int) {
        if let pointer, count > 0 {
            self.bytes = UnsafeRawBufferPointer(start: pointer, count: count)
        } else {
            self.bytes = UnsafeRawBufferPointer(start: nil, count: 0)
        }
    }

    public var count: Int { bytes.count }

    public func readStructView() -> StructBlockView {
        StructBlockView(buffer: bytes)
    }

    public func copyToData() -> Data {
        guard let base = bytes.baseAddress, bytes.count > 0 else { return Data() }
        return Data(bytes: base, count: bytes.count)
    }
}

/// Zero-copy little-endian view over a `reaktor-struct` Rev 4.1 (`RKSTRUCT`) binary block.
/// Intentionally non-Sendable in Swift 6 so borrowed buffer views cannot escape across isolation domains.
public struct StructBlockView {
    public let buffer: UnsafeRawBufferPointer

    public init(buffer: UnsafeRawBufferPointer) {
        self.buffer = buffer
    }

    public var byteCount: Int { buffer.count }

    @inlinable
    public func loadBool(at offset: Int) -> Bool {
        buffer.loadUnaligned(fromByteOffset: offset, as: UInt8.self) != 0
    }

    @inlinable
    public func loadInt32(at offset: Int) -> Int32 {
        Int32(littleEndian: buffer.loadUnaligned(fromByteOffset: offset, as: Int32.self))
    }

    @inlinable
    public func loadUInt32(at offset: Int) -> UInt32 {
        UInt32(littleEndian: buffer.loadUnaligned(fromByteOffset: offset, as: UInt32.self))
    }

    @inlinable
    public func loadInt64(at offset: Int) -> Int64 {
        Int64(littleEndian: buffer.loadUnaligned(fromByteOffset: offset, as: Int64.self))
    }

    @inlinable
    public func loadFloat64(at offset: Int) -> Double {
        Double(bitPattern: UInt64(littleEndian: buffer.loadUnaligned(fromByteOffset: offset, as: UInt64.self)))
    }

    public func loadStr16(at slotOffset: Int) -> String {
        let len = Int(loadUInt32(at: slotOffset))
        guard len > 0 else { return "" }
        let dataOffset = len <= 12 ? (slotOffset + 4) : Int(loadUInt32(at: slotOffset + 12)) * 8
        let slice = UnsafeRawBufferPointer(rebasing: buffer[dataOffset..<(dataOffset + len)])
        return String(decoding: slice, as: UTF8.self)
    }

    public func verifyHeader() -> Bool {
        guard let base = buffer.baseAddress, (64...NativeABI.maxBytes).contains(buffer.count) else { return false }
        let ptr = base.assumingMemoryBound(to: UInt8.self)
        return rffi_verify_struct_block(ptr, UInt32(buffer.count)) == RFFI_OK.rawValue
    }
}

/// Tier-1 Same-Process Swift 6 <-> C++23 generational runtime backed by `CReaktorFfi` (zero `@_silgen_name`).
public final class RffiRuntime: @unchecked Sendable {
    public let handle: UInt64
    private let ownsHandle: Bool
    private let lock = NSLock()
    private var retiring = false
    private var closed = false

    public init(registerBuiltins: Bool = true) throws {
        try NativeABI.verify()
        let h = rffi_runtime_create()
        guard h != 0 else { throw RffiError(statusCode: RFFI_ERR_UNAVAILABLE.rawValue, message: "rffi_runtime_create failed") }
        if registerBuiltins {
            let rc = rffi_register_builtin_ops(h)
            if rc != RFFI_OK.rawValue {
                _ = rffi_runtime_close(h)
                throw RffiError(statusCode: rc)
            }
        }
        self.handle = h
        self.ownsHandle = true
    }

    public init(borrowing handle: UInt64) throws {
        try NativeABI.verify()
        guard handle != 0 else { throw RffiError(statusCode: RFFI_ERR_INVALID_ARG.rawValue) }
        self.handle = handle
        self.ownsHandle = false
    }

    deinit {
        close()
    }

    /// Returns false if a native call is still draining. The owner can retry on the same handle.
    @discardableResult
    public func close() -> Bool {
        let finished = lock.withLock {
            retiring = true
            return closed
        }
        if finished { return true }
        let status = ownsHandle ? rffi_runtime_close(handle) : RFFI_OK.rawValue
        guard status == RFFI_OK.rawValue || status == RFFI_ERR_CLOSED.rawValue else { return false }
        lock.withLock { closed = true }
        return true
    }

    fileprivate var isActive: Bool { lock.withLock { !retiring } }

    public func callSync(opId: UInt32, request: UnsafeRawBufferPointer, responseCapacity: Int = 65_536) throws -> Data {
        guard isActive else { throw RffiError(statusCode: RFFI_ERR_CLOSED.rawValue) }
        try NativeABI.check(request.count, responseCapacity)
        var out = Data(count: responseCapacity)
        let written: Int32 = out.withUnsafeMutableBytes { outBuf in
            let reqPtr = request.baseAddress?.assumingMemoryBound(to: UInt8.self)
            let respPtr = outBuf.baseAddress?.assumingMemoryBound(to: UInt8.self)
            return rffi_call_sync_len(handle, opId, reqPtr, UInt32(request.count), respPtr, UInt32(responseCapacity))
        }
        out.count = try NativeABI.result(written, capacity: responseCapacity)
        return out
    }

    public static func fnv1a32(_ key: String) -> UInt32 {
        key.utf8CString.withUnsafeBufferPointer { buf in
            let len = max(0, buf.count - 1)
            return rffi_fnv1a32(buf.baseAddress, UInt32(len))
        }
    }
}

/// A private file or anonymous descriptor backed ring. Attaching duplicates the descriptor.
public final class RffiShmChannel: @unchecked Sendable {
    private let resource: NativeResource

    private init(channel: OpaquePointer, unlinkOnClose: Bool) {
        resource = NativeResource(channel) { rffi_shm_close($0, unlinkOnClose ? 1 : 0) }
    }

    deinit {
        close()
    }

    public static func appGroupChannelPath(appGroupId: String, name: String) throws -> String {
        guard let url = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroupId) else {
            throw RffiError(statusCode: RFFI_ERR_UNAVAILABLE.rawValue, message: "App Group unavailable: \(appGroupId)")
        }
        let clean = name.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        return url.appendingPathComponent("rffi_shm_\(clean).bin").path
    }

    public static func create(
        path: String,
        ringEntries: UInt32 = 256,
        arenaBytes: UInt32 = 4 * 1024 * 1024,
        unlinkOnClose: Bool = true
    ) throws -> RffiShmChannel {
        try NativeABI.verify()
        guard let ptr = path.withCString({ rffi_shm_create($0, ringEntries, arenaBytes) }) else {
            throw RffiError(statusCode: RFFI_ERR_UNAVAILABLE.rawValue, message: "rffi_shm_create failed for \(path)")
        }
        return RffiShmChannel(channel: ptr, unlinkOnClose: unlinkOnClose)
    }

    public static func attach(path: String) throws -> RffiShmChannel {
        try NativeABI.verify()
        guard let ptr = path.withCString({ rffi_shm_attach($0) }) else {
            throw RffiError(statusCode: RFFI_ERR_UNAVAILABLE.rawValue, message: "rffi_shm_attach failed for \(path)")
        }
        return RffiShmChannel(channel: ptr, unlinkOnClose: false)
    }

    public static func createAnonymous(
        label: String = "rffi_swift",
        ringEntries: UInt32 = 256,
        arenaBytes: UInt32 = 4 * 1024 * 1024
    ) throws -> RffiShmChannel {
        try NativeABI.verify()
        guard let ptr = label.withCString({ rffi_shm_create_fd($0, ringEntries, arenaBytes, nil) }) else {
            throw RffiError(statusCode: RFFI_ERR_UNAVAILABLE.rawValue, message: "rffi_shm_create_fd failed")
        }
        return RffiShmChannel(channel: ptr, unlinkOnClose: false)
    }

    public static func attach(fd: Int32) throws -> RffiShmChannel {
        try NativeABI.verify()
        guard let ptr = rffi_shm_attach_fd(fd) else {
            throw RffiError(statusCode: RFFI_ERR_UNAVAILABLE.rawValue, message: "rffi_shm_attach_fd failed")
        }
        return RffiShmChannel(channel: ptr, unlinkOnClose: false)
    }

    public func identity() throws -> [UInt8] {
        let channel = try resource.acquire()
        defer { resource.end() }
        var value = [UInt8](repeating: 0, count: 16)
        guard rffi_shm_identity(channel, &value) == 0 else {
            throw RffiError(statusCode: RFFI_ERR_CLOSED.rawValue)
        }
        return value
    }

    public static func attach(fd: Int32, expectedIdentity: [UInt8]) throws -> RffiShmChannel {
        try NativeABI.verify()
        guard expectedIdentity.count == 16, let ptr = rffi_shm_attach_fd_verified(fd, expectedIdentity) else {
            throw RffiError(statusCode: RFFI_ERR_UNAUTHORIZED.rawValue)
        }
        return RffiShmChannel(channel: ptr, unlinkOnClose: false)
    }

    /// Borrowed descriptor, valid only while the channel remains open.
    public var fileDescriptor: Int32 {
        guard let channel = try? resource.acquire() else { return -1 }
        defer { resource.end() }
        return rffi_shm_get_fd(channel)
    }

    /// The mapping stays pinned until the closure returns.
    public func withMappedRegion<R>(_ body: (UnsafeMutableRawBufferPointer) throws -> R) throws -> R {
        let channel = try resource.acquire()
        defer { resource.end() }
        var size = 0
        guard let ptr = rffi_shm_base_ptr(channel, &size), size > 0 else {
            throw RffiError(statusCode: RFFI_ERR_CLOSED.rawValue)
        }
        return try body(UnsafeMutableRawBufferPointer(start: ptr, count: size))
    }

    public func withZeroCopyCall<R>(
        opId: UInt32,
        requestSize: Int,
        spinIters: UInt32 = 4096,
        writeRequest: (UnsafeMutableRawBufferPointer) throws -> Void,
        readResponse: (borrowing BorrowedShmSlice) throws -> R
    ) throws -> R {
        try NativeABI.check(requestSize, 0)
        let channel = try resource.acquire()
        defer { resource.end() }
        var reqOff: UInt64 = 0
        guard let loanPtr = rffi_shm_loan_req(channel, UInt32(requestSize), &reqOff) else {
            throw RffiError(statusCode: RFFI_ERR_BUFFER_TOO_SMALL.rawValue)
        }
        defer { _ = rffi_shm_release(channel, reqOff) }
        try writeRequest(UnsafeMutableRawBufferPointer(start: loanPtr, count: requestSize))
        var respPtr: UnsafePointer<UInt8>?
        var respLen: UInt32 = 0
        let rc = rffi_shm_submit_borrow(channel, opId, reqOff, UInt32(requestSize), &respPtr, &respLen, spinIters)
        let written = try NativeABI.result(rc, capacity: NativeABI.maxBytes)
        guard written == Int(respLen), written == 0 || respPtr != nil else {
            throw RffiError(statusCode: RFFI_ERR_CONTRACT_DRIFT.rawValue)
        }
        let slice = BorrowedShmSlice(pointer: respPtr, count: Int(respLen))
        return try readResponse(slice)
    }

    public func serveOnce(runtime: RffiRuntime, spinIters: UInt32 = 2048, sleepTimeoutUs: UInt32 = 5000) -> Int32 {
        guard runtime.isActive, let channel = try? resource.acquire() else { return -1 }
        defer { resource.end() }
        return rffi_shm_serve_once(channel, runtime.handle, spinIters, sleepTimeoutUs)
    }

    public func close() {
        resource.close()
    }
}

/// Tier-3 dual-stack IPv6/IPv4 TCP RFFI/1 client (NAT64/DNS64 compliant).
public final class RffiNetClient: @unchecked Sendable {
    private let resource: NativeResource

    public init(host: String, port: UInt16) throws {
        try NativeABI.verify()
        guard let cli = host.withCString({ rffi_net_client_connect($0, port) }) else {
            throw RffiError(statusCode: RFFI_ERR_UNAVAILABLE.rawValue, message: "connect failed to \(host):\(port)")
        }
        resource = NativeResource(cli) { rffi_net_client_close($0) }
    }

    deinit {
        close()
    }

    public func call(opId: UInt32, request: UnsafeRawBufferPointer, responseCapacity: Int = 65_536) throws -> Data {
        try NativeABI.check(request.count, responseCapacity)
        let client = try resource.acquire()
        defer { resource.end() }
        var out = Data(count: responseCapacity)
        let n: Int32 = out.withUnsafeMutableBytes { outBuf in
            let reqPtr = request.baseAddress?.assumingMemoryBound(to: UInt8.self)
            let respPtr = outBuf.baseAddress?.assumingMemoryBound(to: UInt8.self)
            return rffi_net_call(client, opId, reqPtr, UInt32(request.count), respPtr, UInt32(responseCapacity))
        }
        out.count = try NativeABI.result(n, capacity: responseCapacity)
        return out
    }

    public func callPipeline(opIds: [UInt32], firstRequest: UnsafeRawBufferPointer, responseCapacity: Int = 65_536) throws -> Data {
        try NativeABI.check(firstRequest.count, responseCapacity)
        guard (1...65_536).contains(opIds.count) else { throw RffiError(statusCode: RFFI_ERR_INVALID_ARG.rawValue) }
        let client = try resource.acquire()
        defer { resource.end() }
        var out = Data(count: responseCapacity)
        let n: Int32 = opIds.withUnsafeBufferPointer { opsBuf in
            out.withUnsafeMutableBytes { outBuf in
                let reqPtr = firstRequest.baseAddress?.assumingMemoryBound(to: UInt8.self)
                let respPtr = outBuf.baseAddress?.assumingMemoryBound(to: UInt8.self)
                return rffi_net_call_pipeline(
                    client,
                    opsBuf.baseAddress,
                    UInt32(opsBuf.count),
                    reqPtr,
                    UInt32(firstRequest.count),
                    respPtr,
                    UInt32(responseCapacity)
                )
            }
        }
        out.count = try NativeABI.result(n, capacity: responseCapacity)
        return out
    }

    public func close() {
        resource.close()
    }
}

/// Swift 6 Hermes V1 runtime wrapper with zero-copy `mmap` `.hbc` evaluation and automatic
/// `DispatchSourceMemoryPressure` wiring to prevent iOS Jetsam terminations.
public final class HermesInteropRuntime {
    private var runtime: OpaquePointer?
    private var pressureSource: DispatchSourceMemoryPressure?

    public init() throws {
        guard let rt = ReaktorInterop_create(nil, nil) else {
            throw RffiError(statusCode: RFFI_ERR_UNAVAILABLE.rawValue, message: "ReaktorInterop_create failed")
        }
        self.runtime = rt
    }

    deinit {
        close()
    }

    public func evaluateFile(_ filePath: String, sourceName: String? = nil) throws {
        guard let runtime else { throw RffiError(statusCode: RFFI_ERR_CLOSED.rawValue) }
        let name = sourceName ?? filePath
        let res = filePath.withCString { p in
            name.withCString { n in
                ReaktorInterop_evaluateFile(runtime, p, n)
            }
        }
        try consumeResult(res)
    }

    public func attachRffi(_ rffi: RffiRuntime) throws {
        guard let runtime else { throw RffiError(statusCode: RFFI_ERR_CLOSED.rawValue) }
        try consumeResult(ReaktorInterop_attachRffi(runtime, rffi.handle))
    }

    public func trimMemory(cause: String = "memory_pressure") throws {
        guard let runtime else { throw RffiError(statusCode: RFFI_ERR_CLOSED.rawValue) }
        let res = cause.withCString { ReaktorInterop_trimMemory(runtime, $0) }
        try consumeResult(res)
    }

    /// Installs an Apple GCD memory-pressure monitor that trims the Hermes heap on warning/critical Jetsam signals.
    public func installMemoryPressureMonitor(on queue: DispatchQueue) {
        pressureSource?.cancel()
        let source = DispatchSource.makeMemoryPressureSource(eventMask: [.warning, .critical], queue: queue)
        source.setEventHandler { [weak self] in
            guard let self else { return }
            let cause = source.data.contains(.critical) ? "ios_jetsam_critical" : "ios_jetsam_warning"
            try? self.trimMemory(cause: cause)
        }
        source.resume()
        pressureSource = source
    }

    public func close() {
        pressureSource?.cancel()
        pressureSource = nil
        guard let runtime else { return }
        self.runtime = nil
        if let res = ReaktorInterop_close(runtime) {
            ReaktorInterop_release(res)
        }
    }

    private func consumeResult(_ res: OpaquePointer?) throws {
        guard let res else { return }
        defer { ReaktorInterop_release(res) }
        if let errPtr = ReaktorInterop_error(res) {
            throw RffiError(statusCode: RFFI_ERR_REJECTED.rawValue, message: String(cString: errPtr))
        }
    }
}
