import Foundation

@_silgen_name("rffi_runtime_create")
func rffi_runtime_create() -> UInt64

@_silgen_name("rffi_runtime_close")
func rffi_runtime_close(_ rt: UInt64) -> UInt32

@_silgen_name("rffi_register_builtin_ops")
func rffi_register_builtin_ops(_ rt: UInt64) -> UInt32

@_silgen_name("rffi_call_sync_len")
func rffi_call_sync_len(
    _ rt: UInt64,
    _ opId: UInt32,
    _ req: UnsafePointer<UInt8>?,
    _ reqLen: UInt32,
    _ resp: UnsafeMutablePointer<UInt8>?,
    _ respCap: UInt32
) -> Int32

struct RffiBatchItem {
    var opId: UInt32
    var reqOff: UInt32
    var reqLen: UInt32
    var respOff: UInt32
    var respLen: UInt32
    var status: UInt32
}

@_silgen_name("rffi_batch_call")
func rffi_batch_call(
    _ rt: UInt64,
    _ items: UnsafeMutablePointer<RffiBatchItem>,
    _ count: UInt32,
    _ reqSlab: UnsafePointer<UInt8>?,
    _ reqSlabLen: UInt32,
    _ respSlab: UnsafeMutablePointer<UInt8>?,
    _ respSlabCap: UInt32
) -> UInt32

@inline(__always)
func putU32LE(_ buf: UnsafeMutablePointer<UInt8>, _ off: Int, _ v: UInt32) {
    buf[off]     = UInt8(truncatingIfNeeded: v)
    buf[off + 1] = UInt8(truncatingIfNeeded: v >> 8)
    buf[off + 2] = UInt8(truncatingIfNeeded: v >> 16)
    buf[off + 3] = UInt8(truncatingIfNeeded: v >> 24)
}

@inline(__always)
func putU64LE(_ buf: UnsafeMutablePointer<UInt8>, _ off: Int, _ v: UInt64) {
    putU32LE(buf, off, UInt32(truncatingIfNeeded: v))
    putU32LE(buf, off + 4, UInt32(truncatingIfNeeded: v >> 32))
}

@inline(__always)
func getU64LE(_ buf: UnsafePointer<UInt8>, _ off: Int) -> UInt64 {
    var v: UInt64 = 0
    memcpy(&v, buf.advanced(by: off), 8)
    return UInt64(littleEndian: v)
}

let rt = rffi_runtime_create()
precondition(rt != 0 && rffi_register_builtin_ops(rt) == 0, "RFFI init failed")

// Build 96B verified reaktor-struct Rev 4 block ([11, 22, 33, 44] -> sum 110)
let reqPtr = UnsafeMutablePointer<UInt8>.allocate(capacity: 96)
reqPtr.initialize(repeating: 0, count: 96)
putU32LE(reqPtr, 0, 0x52535452)
reqPtr[4] = 4
reqPtr[6] = 64
putU32LE(reqPtr, 12, 96)
putU32LE(reqPtr, 16, 64)
putU32LE(reqPtr, 24, 64)
putU32LE(reqPtr, 32, 32)
putU64LE(reqPtr, 64, 11)
putU64LE(reqPtr, 72, 22)
putU64LE(reqPtr, 80, 33)
putU64LE(reqPtr, 88, 44)

let respPtr = UnsafeMutablePointer<UInt8>.allocate(capacity: 128)
respPtr.initialize(repeating: 0, count: 128)

// Warmup
for _ in 0..<10_000 {
    _ = rffi_call_sync_len(rt, 2, reqPtr, 96, respPtr, 128)
}

// 1. Swift 6 -> C++23 direct zero-copy rffi_call_sync_len
let singleIters = 1_000_000
var acc: UInt64 = 0
var t0 = DispatchTime.now().uptimeNanoseconds
for _ in 0..<singleIters {
    let n = rffi_call_sync_len(rt, 2, reqPtr, 96, respPtr, 128)
    precondition(n == 72)
    acc &+= getU64LE(respPtr, 64)
}
var t1 = DispatchTime.now().uptimeNanoseconds
precondition(acc == UInt64(singleIters) * 110)
let swiftSingleNs = Double(t1 - t0) / Double(singleIters)

// 2. Swift 6 -> C++23 rffi_batch_call(64)
let batchSz = 64
let batches = 50_000
let reqSlab = UnsafeMutablePointer<UInt8>.allocate(capacity: batchSz * 96)
let respSlab = UnsafeMutablePointer<UInt8>.allocate(capacity: batchSz * 72)
let items = UnsafeMutablePointer<RffiBatchItem>.allocate(capacity: batchSz)
for b in 0..<batchSz {
    memcpy(reqSlab.advanced(by: b * 96), reqPtr, 96)
    items[b] = RffiBatchItem(opId: 2, reqOff: UInt32(b * 96), reqLen: 96, respOff: 0, respLen: 0, status: 0)
}
acc = 0
t0 = DispatchTime.now().uptimeNanoseconds
for _ in 0..<batches {
    _ = rffi_batch_call(rt, items, UInt32(batchSz), reqSlab, UInt32(batchSz * 96), respSlab, UInt32(batchSz * 72))
    acc &+= getU64LE(respSlab, (batchSz - 1) * 72 + 64)
}
t1 = DispatchTime.now().uptimeNanoseconds
precondition(acc == UInt64(batches) * 110)
let swiftBatchNs = Double(t1 - t0) / Double(batches * batchSz)

// 3. Swift 6 Foundation JSONSerialization / Codable round-trip baseline (same 4 x Int64 payload)
struct WordsReq: Codable { let words: [UInt64] }
struct SumResp: Codable { let sum: UInt64 }
let encoder = JSONEncoder()
let decoder = JSONDecoder()
let payloadObj = WordsReq(words: [11, 22, 33, 44])
let jsonIters = 50_000
acc = 0
t0 = DispatchTime.now().uptimeNanoseconds
for _ in 0..<jsonIters {
    let encoded = try! encoder.encode(payloadObj)
    // Simulate C++ boundary decode + encode
    let decoded = try! decoder.decode(WordsReq.self, from: encoded)
    var s: UInt64 = 0
    for w in decoded.words { s &+= w }
    let reply = try! encoder.encode(SumResp(sum: s))
    let back = try! decoder.decode(SumResp.self, from: reply)
    acc &+= back.sum
}
t1 = DispatchTime.now().uptimeNanoseconds
precondition(acc == UInt64(jsonIters) * 110)
let swiftJsonNs = Double(t1 - t0) / Double(jsonIters)

print(String(format: "IOS_SWIFT6 swift_rffi_single_ns=%.2f swift_rffi_batch64_ns=%.2f swift_json_codable_ns=%.2f speedup_single=%.1fx speedup_batch=%.1fx",
             swiftSingleNs, swiftBatchNs, swiftJsonNs, swiftJsonNs / swiftSingleNs, swiftJsonNs / swiftBatchNs))

reqPtr.deallocate()
respPtr.deallocate()
reqSlab.deallocate()
respSlab.deallocate()
items.deallocate()
_ = rffi_runtime_close(rt)
