/// RFFI/1.1 framing for opaque unary payloads. Regenerate with generate.py.
public struct Binding {
    public enum Failure: Error, Equatable {
        case invalid, unsupported, remote(UInt32)
    }
// BEGIN RFD1
    public static let ServiceHash: UInt64 = 0xf28e90691cccd775
    public static let ContractHash: UInt64 = 0xbc83468f523923aa
    public static let Op_echo: UInt32 = 0x05abc90f
    public static let Op_timed: UInt32 = 0x2c49abb9
    public static let Op_Ze7Za9Zba: UInt32 = 0x76c57594
    public static let Op_watch: UInt32 = 0x7bd149ad
    private static let supported: Set<UInt32> = [Op_echo, Op_Ze7Za9Zba]
// END RFD1
    private let limit: Int

    public init(_ service: UInt64, _ contract: UInt64, _ limit: Int) throws {
        guard service == Self.ServiceHash, contract == Self.ContractHash, (64...16777216).contains(limit)
        else { throw Failure.invalid }
        self.limit = limit
    }

    private func encode(_ kind: UInt8, _ call: UInt32, _ word: UInt32, _ payload: [UInt8]) throws -> [UInt8] {
        guard call != 0, payload.count <= limit - 16 else { throw Failure.invalid }
        var bytes: [UInt8] = [0x52, 0x46, kind, 0]
        for field in [call, word, UInt32(payload.count)] {
            for i in 0..<4 { bytes.append(UInt8(truncatingIfNeeded: field >> (8 * i))) }
        }
        bytes.append(contentsOf: payload)
        return bytes
    }

    private func decode(_ kind: UInt8, _ call: UInt32, _ frame: [UInt8]) throws -> UInt32 {
        guard call != 0, (16...limit).contains(frame.count) else { throw Failure.invalid }
        func get(_ offset: Int) -> UInt32 {
            var value: UInt32 = 0
            for i in 0..<4 { value |= UInt32(frame[offset + i]) << (8 * i) }
            return value
        }
        guard frame.starts(with: [0x52, 0x46, kind, 0]), get(4) == call, get(12) == UInt32(frame.count - 16)
        else { throw Failure.invalid }
        return get(8)
    }

    public func request(_ op: UInt32, _ call: UInt32, _ payload: [UInt8]) throws -> [UInt8] {
        guard Self.supported.contains(op) else { throw Failure.unsupported }
        return try encode(0x11, call, op, payload)
    }

    public func readRequest(_ op: UInt32, _ call: UInt32, _ frame: [UInt8]) throws -> [UInt8] {
        guard Self.supported.contains(op) else { throw Failure.unsupported }
        guard try decode(0x11, call, frame) == op else { throw Failure.invalid }
        return Array(frame.dropFirst(16))
    }

    public func answer(_ call: UInt32, _ payload: [UInt8]) throws -> [UInt8] {
        try encode(0x12, call, 0, payload)
    }

    public func readAnswer(_ call: UInt32, _ frame: [UInt8]) throws -> [UInt8] {
        let status = try decode(0x12, call, frame)
        guard status == 0 else { throw Failure.remote(status) }
        return Array(frame.dropFirst(16))
    }
}
