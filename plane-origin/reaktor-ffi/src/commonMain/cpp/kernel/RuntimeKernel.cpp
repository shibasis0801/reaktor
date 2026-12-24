#include "RuntimeKernel.hpp"
#include <reaktor/ffi/RffiAbi.h>
#include <jsi/instrumentation.h>
#include <algorithm>
#include <cerrno>
#include <cstring>
#include <fcntl.h>
#include <random>
#include <stdexcept>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>
#if defined(__APPLE__) || defined(__ANDROID__) || defined(__FreeBSD__)
#include <stdlib.h>
#endif

namespace jsi = facebook::jsi;
namespace reaktor::interop::kernel {
namespace {
class OwnedByteBuffer final : public jsi::Buffer {
    std::vector<uint8_t> bytes_;
public:
    OwnedByteBuffer(const uint8_t* data, size_t len)
        : bytes_(data && len ? std::vector<uint8_t>(data, data + len) : std::vector<uint8_t>()) {}
    size_t size() const override { return bytes_.size(); }
    const uint8_t* data() const override { return bytes_.data(); }
};

/* Zero-copy OS-page-backed buffer for Hermes .hbc files: pages are demand-faulted directly
 * from the OS page cache without duplicating bytecode into heap RAM. */
class MappedFileBuffer final : public jsi::Buffer {
    uint8_t* addr_ = nullptr;
    size_t size_ = 0;
public:
    explicit MappedFileBuffer(const std::string& path) {
        int fd = ::open(path.c_str(), O_RDONLY);
        if (fd < 0) {
            throw std::runtime_error("Failed to open Hermes bundle file '" + path + "': " + std::strerror(errno));
        }
        struct stat st{};
        if (::fstat(fd, &st) != 0) {
            const int err = errno;
            ::close(fd);
            throw std::runtime_error("Failed to stat Hermes bundle file '" + path + "': " + std::strerror(err));
        }
        if (st.st_size < 0) {
            ::close(fd);
            throw std::runtime_error("Invalid file size for Hermes bundle '" + path + "'");
        }
        size_ = static_cast<size_t>(st.st_size);
        if (size_ > 0) {
            void* mapped = ::mmap(nullptr, size_, PROT_READ, MAP_PRIVATE, fd, 0);
            const int err = errno;
            ::close(fd);
            if (mapped == MAP_FAILED) {
                throw std::runtime_error("Failed to mmap Hermes bundle file '" + path + "': " + std::strerror(err));
            }
            addr_ = static_cast<uint8_t*>(mapped);
        } else {
            ::close(fd);
        }
    }
    ~MappedFileBuffer() override {
        if (addr_ && size_ > 0) {
            ::munmap(addr_, size_);
            addr_ = nullptr;
            size_ = 0;
        }
    }
    MappedFileBuffer(const MappedFileBuffer&) = delete;
    MappedFileBuffer& operator=(const MappedFileBuffer&) = delete;
    size_t size() const override { return size_; }
    const uint8_t* data() const override { return addr_; }
};

facebook::hermes::IHermesRootAPI* hermesRootApi() {
    return jsi::castInterface<facebook::hermes::IHermesRootAPI>(facebook::hermes::makeHermesRootAPI());
}

inline uint32_t jsNumberToU32(double value) noexcept {
    return static_cast<uint32_t>(static_cast<int64_t>(value));
}

inline size_t jsNonNegativeSize(jsi::Runtime& rt, const jsi::Value& value, const char* name) {
    if (!value.isNumber()) throw jsi::JSError(rt, std::string("ReaktorFFI: ") + name + " must be a number");
    const double d = value.asNumber();
    if (d < 0.0 || d > static_cast<double>(UINT32_MAX))
        throw jsi::JSError(rt, std::string("ReaktorFFI: ") + name + " out of range");
    return static_cast<size_t>(d);
}
} // namespace

class RuntimeKernel::Call {
    RuntimeKernel& kernel_;
public:
    explicit Call(RuntimeKernel& kernel): kernel_(kernel) { kernel_.checkThread(); ++kernel_.activeCalls_; }
    ~Call() { --kernel_.activeCalls_; }
};

RuntimeKernel::~RuntimeKernel() {
    javascript_.reset();
    if (ownsRffiHandle_ && rffiHandle_ != 0) {
        rffi_runtime_close(rffiHandle_);
        rffiHandle_ = 0;
        ownsRffiHandle_ = false;
    }
}

void RuntimeKernel::checkThread() const {
    if (std::this_thread::get_id() != owner_) throw std::logic_error("Interop runtime used from a different thread");
}

void RuntimeKernel::checkCanClose() const {
    checkThread();
    if (activeCalls_) throw std::logic_error("Cannot close an interop runtime inside an active call");
}

uint64_t RuntimeKernel::rffiHandle() {
    checkThread();
    if (rffiHandle_ == 0) {
        rffiHandle_ = rffi_runtime_create();
        if (rffiHandle_ == 0) throw std::runtime_error("Failed to create RFFI binary runtime");
        rffi_register_builtin_ops(rffiHandle_);
        ownsRffiHandle_ = true;
    }
    return rffiHandle_;
}

void RuntimeKernel::attachRffiRuntime(uint64_t handle) {
    checkThread();
    if (handle == 0) throw std::invalid_argument("Cannot attach null RFFI runtime handle");
    if (ownsRffiHandle_ && rffiHandle_ != 0 && rffiHandle_ != handle) {
        rffi_runtime_close(rffiHandle_);
    }
    rffiHandle_ = handle;
    ownsRffiHandle_ = false;
}

bool RuntimeKernel::isHermesBytecode(const uint8_t* bytes, size_t length) {
    if (!bytes || length == 0) return false;
    if (auto* root = hermesRootApi()) return root->isHermesBytecode(bytes, length);
    return false;
}

uint32_t RuntimeKernel::bytecodeVersion() {
    if (auto* root = hermesRootApi()) return root->getBytecodeVersion();
    return 0;
}

void RuntimeKernel::exportFunction(std::string module, std::string operation, Function function) {
    checkThread();
    if (module.empty() || operation.empty() || module.find('\0') != std::string::npos || operation.find('\0') != std::string::npos || !function) throw std::invalid_argument("A native export needs a module, operation and implementation");
    if (!functions_.emplace(std::make_pair(std::move(module), std::move(operation)), std::move(function)).second)
        throw std::invalid_argument("Native operation is already exported");
}

std::string RuntimeKernel::callNative(std::string_view module, std::string_view operation, std::string_view request) {
    Call call(*this);
    const auto function = functions_.find({std::string(module), std::string(operation)});
    if (function != functions_.end()) return function->second(request);
    if (host_) return host_(module, operation, request);
    throw std::invalid_argument("No native or Kotlin operation is exported: " + std::string(module) + "." + std::string(operation));
}

void RuntimeKernel::trimMemory(std::string_view cause) {
    Call call(*this);
    if (!javascript_) return;
    javascript_->instrumentation().collectGarbage(cause.empty() ? std::string("memory_pressure") : std::string(cause));
}

HeapStats RuntimeKernel::heapStats() const {
    checkThread();
    HeapStats stats{};
    if (!javascript_) return stats;
    const auto info = javascript_->instrumentation().getHeapInfo(false);
    auto readU64 = [&info](const char* key) -> uint64_t {
        const auto it = info.find(key);
        return (it != info.end() && it->second > 0) ? static_cast<uint64_t>(it->second) : 0u;
    };
    stats.allocatedBytes = readU64("hermes_allocatedBytes");
    stats.heapSizeBytes = readU64("hermes_heapSize");
    stats.externalBytes = readU64("hermes_externalBytes");
    stats.totalAllocatedBytes = readU64("hermes_totalAllocatedBytes");
    stats.vaBytes = readU64("hermes_va");
    stats.numCollections = readU64("hermes_numCollections");
    return stats;
}

facebook::hermes::HermesRuntime& RuntimeKernel::javascript() {
    checkThread();
    if (javascript_) return *javascript_;
    const size_t initHeap = memory_.initHeapBytes > 0 ? memory_.initHeapBytes : (8u << 20);
    const size_t maxHeap = std::max(initHeap, memory_.maxHeapBytes > 0 ? memory_.maxHeapBytes : (64u << 20));
    const double occupancy = std::clamp(memory_.occupancyTarget, 0.1, 0.9);
    const auto gcConfig = hermes::vm::GCConfig::Builder()
        .withInitHeapSize(initHeap)
        .withMaxHeapSize(maxHeap)
        .withOccupancyTarget(occupancy)
        .withShouldReleaseUnused(memory_.releaseUnusedYoungOnFull
            ? hermes::vm::kReleaseUnusedYoungOnFull
            : hermes::vm::kReleaseUnusedOld)
        .withShouldRecordStats(memory_.recordGcStats)
        .withName(memory_.name.empty() ? std::string("reaktor-hermes") : memory_.name)
        .build();
    javascript_ = facebook::hermes::makeHermesRuntime(hermes::vm::RuntimeConfig::Builder()
        .withGCConfig(gcConfig)
        .withIntl(false)
        .build());
    auto& runtime = *javascript_;

    // 1. Legacy JSON JSI bridge (backward-compatible ReaktorNative.invoke)
    jsi::Object bridge(runtime);
    bridge.setProperty(runtime, "invoke", jsi::Function::createFromHostFunction(runtime,
        jsi::PropNameID::forAscii(runtime, "invoke"), 3,
        [this](jsi::Runtime& runtime, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
            if (count != 3 || !args[0].isString() || !args[1].isString() || !args[2].isString())
                throw jsi::JSError(runtime, "Native invoke expects module, operation and JSON strings");
            try {
                return jsi::String::createFromUtf8(runtime, callNative(args[0].asString(runtime).utf8(runtime),
                    args[1].asString(runtime).utf8(runtime), args[2].asString(runtime).utf8(runtime)));
            } catch (const std::exception& error) { throw jsi::JSError(runtime, error.what()); }
        }));
    runtime.global().setProperty(runtime, "ReaktorNative", std::move(bridge));

    // 2. Zero-copy binary RFFI JSI bridge (ReaktorFFI: direct jsi::ArrayBuffer -> rffi_call_sync_len)
    jsi::Object rffi(runtime);

    // callBinary(opId, reqAb, reqLen, respAb, respCap) OR (opId, reqAb, reqOff, reqLen, respAb, respOff, respCap)
    rffi.setProperty(runtime, "callBinary", jsi::Function::createFromHostFunction(runtime,
        jsi::PropNameID::forAscii(runtime, "callBinary"), 7,
        [this](jsi::Runtime& rt, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
            if (count != 5 && count != 7) {
                throw jsi::JSError(rt, "ReaktorFFI.callBinary expects 5 or 7 arguments");
            }
            if (!args[0].isNumber() || !args[1].isObject()) {
                throw jsi::JSError(rt, "ReaktorFFI.callBinary requires (opId, ArrayBuffer, ...)");
            }
            const uint32_t opId = jsNumberToU32(args[0].asNumber());
            jsi::ArrayBuffer reqAb = args[1].asObject(rt).getArrayBuffer(rt);
            const size_t reqSize = reqAb.size(rt);

            size_t reqOff = 0, reqLen = 0, respOff = 0, respCap = 0;
            size_t respArgIdx = 3;
            if (count == 5) {
                reqLen = jsNonNegativeSize(rt, args[2], "reqLen");
                respArgIdx = 3;
                respCap = jsNonNegativeSize(rt, args[4], "respCap");
            } else {
                reqOff = jsNonNegativeSize(rt, args[2], "reqOff");
                reqLen = jsNonNegativeSize(rt, args[3], "reqLen");
                respArgIdx = 4;
                respOff = jsNonNegativeSize(rt, args[5], "respOff");
                respCap = jsNonNegativeSize(rt, args[6], "respCap");
            }
            if (!args[respArgIdx].isObject()) {
                throw jsi::JSError(rt, "ReaktorFFI.callBinary requires response ArrayBuffer");
            }
            jsi::ArrayBuffer respAb = args[respArgIdx].asObject(rt).getArrayBuffer(rt);
            const size_t respSize = respAb.size(rt);

            if (reqOff > reqSize || reqLen > reqSize - reqOff || respOff > respSize || respCap > respSize - respOff) {
                return jsi::Value(-static_cast<int>(RFFI_ERR_INVALID_ARG));
            }
            const uint8_t* reqPtr = reqLen > 0 ? (reqAb.data(rt) + reqOff) : nullptr;
            uint8_t* respPtr = respCap > 0 ? (respAb.data(rt) + respOff) : nullptr;
            const int32_t written = rffi_call_sync_len(
                rffiHandle(),
                opId,
                reqPtr,
                static_cast<uint32_t>(reqLen),
                respPtr,
                static_cast<uint32_t>(respCap)
            );
            return jsi::Value(static_cast<int>(written));
        }));

    // batchCall(opId, count, reqStride, reqAb, respStride, respAb) -> number of OK items (or negated error)
    rffi.setProperty(runtime, "batchCall", jsi::Function::createFromHostFunction(runtime,
        jsi::PropNameID::forAscii(runtime, "batchCall"), 6,
        [this](jsi::Runtime& rt, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
            if (count != 6 || !args[0].isNumber() || !args[3].isObject() || !args[5].isObject()) {
                throw jsi::JSError(rt, "ReaktorFFI.batchCall expects (opId, count, reqStride, reqAb, respStride, respAb)");
            }
            const uint32_t opId = jsNumberToU32(args[0].asNumber());
            const size_t n = jsNonNegativeSize(rt, args[1], "count");
            const size_t reqStride = jsNonNegativeSize(rt, args[2], "reqStride");
            const size_t respStride = jsNonNegativeSize(rt, args[4], "respStride");
            jsi::ArrayBuffer reqAb = args[3].asObject(rt).getArrayBuffer(rt);
            jsi::ArrayBuffer respAb = args[5].asObject(rt).getArrayBuffer(rt);
            const size_t reqTotal = reqAb.size(rt);
            const size_t respTotal = respAb.size(rt);
            if (n > 0 && (reqStride > reqTotal / n || respStride > respTotal / n)) {
                return jsi::Value(-static_cast<int>(RFFI_ERR_INVALID_ARG));
            }
            rffi_batch_item_t stackItems[256];
            std::vector<rffi_batch_item_t> heapItems;
            rffi_batch_item_t* items = stackItems;
            if (n > 256) {
                heapItems.resize(n);
                items = heapItems.data();
            }
            for (size_t i = 0; i < n; ++i) {
                items[i].op_id = opId;
                items[i].req_off = static_cast<uint32_t>(i * reqStride);
                items[i].req_len = static_cast<uint32_t>(reqStride);
                items[i].resp_off = 0;
                items[i].resp_len = 0;
                items[i].status = RFFI_OK;
            }
            const uint32_t rc = rffi_batch_call(
                rffiHandle(),
                items,
                static_cast<uint32_t>(n),
                reqAb.data(rt),
                static_cast<uint32_t>(reqTotal),
                respAb.data(rt),
                static_cast<uint32_t>(respTotal)
            );
            if (rc != RFFI_OK) return jsi::Value(-static_cast<int>(rc));
            int ok = 0;
            for (size_t i = 0; i < n; ++i) {
                if (items[i].status == RFFI_OK) ++ok;
            }
            return jsi::Value(ok);
        }));

    // verifyStruct(ab, len) OR verifyStruct(ab, off, len) -> rffi_status_t (0 = OK)
    rffi.setProperty(runtime, "verifyStruct", jsi::Function::createFromHostFunction(runtime,
        jsi::PropNameID::forAscii(runtime, "verifyStruct"), 3,
        [](jsi::Runtime& rt, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
            if ((count != 2 && count != 3) || !args[0].isObject()) {
                throw jsi::JSError(rt, "ReaktorFFI.verifyStruct expects (ArrayBuffer, [off,] len)");
            }
            jsi::ArrayBuffer ab = args[0].asObject(rt).getArrayBuffer(rt);
            const size_t total = ab.size(rt);
            const size_t off = (count == 3) ? jsNonNegativeSize(rt, args[1], "off") : 0;
            const size_t len = (count == 3) ? jsNonNegativeSize(rt, args[2], "len") : jsNonNegativeSize(rt, args[1], "len");
            if (off > total || len > total - off) return jsi::Value(static_cast<int>(RFFI_ERR_BAD_STRUCT_BLOCK));
            return jsi::Value(static_cast<int>(rffi_verify_struct_block(ab.data(rt) + off, static_cast<uint32_t>(len))));
        }));

    // fnv1a32(name) -> unsigned 32-bit opId matching Kotlin Service.Call.opId
    rffi.setProperty(runtime, "fnv1a32", jsi::Function::createFromHostFunction(runtime,
        jsi::PropNameID::forAscii(runtime, "fnv1a32"), 1,
        [](jsi::Runtime& rt, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
            if (count != 1 || !args[0].isString()) throw jsi::JSError(rt, "ReaktorFFI.fnv1a32 expects a string");
            const std::string s = args[0].asString(rt).utf8(rt);
            return jsi::Value(static_cast<double>(rffi_fnv1a32(s.data(), static_cast<uint32_t>(s.size()))));
        }));

    rffi.setProperty(runtime, "bytecodeVersion", jsi::Function::createFromHostFunction(runtime,
        jsi::PropNameID::forAscii(runtime, "bytecodeVersion"), 0,
        [](jsi::Runtime&, const jsi::Value&, const jsi::Value*, size_t) -> jsi::Value {
            return jsi::Value(static_cast<int>(bytecodeVersion()));
        }));

    rffi.setProperty(runtime, "engineInfo", jsi::Function::createFromHostFunction(runtime,
        jsi::PropNameID::forAscii(runtime, "engineInfo"), 0,
        [](jsi::Runtime& rt, const jsi::Value&, const jsi::Value*, size_t) -> jsi::Value {
            return jsi::String::createFromUtf8(rt, "hermes-v1-1.0.0");
        }));

    // Report off-heap reaktor-struct/native bytes retained by a JS wrapper to Hermes Hades GC
    rffi.setProperty(runtime, "setExternalMemoryPressure", jsi::Function::createFromHostFunction(runtime,
        jsi::PropNameID::forAscii(runtime, "setExternalMemoryPressure"), 2,
        [](jsi::Runtime& rt, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
            if (count != 2 || !args[0].isObject() || !args[1].isNumber()) {
                throw jsi::JSError(rt, "ReaktorFFI.setExternalMemoryPressure expects (object, bytes)");
            }
            const size_t bytes = jsNonNegativeSize(rt, args[1], "bytes");
            args[0].asObject(rt).setExternalMemoryPressure(rt, bytes);
            return jsi::Value::undefined();
        }));

    rffi.setProperty(runtime, "heapInfo", jsi::Function::createFromHostFunction(runtime,
        jsi::PropNameID::forAscii(runtime, "heapInfo"), 0,
        [this](jsi::Runtime& rt, const jsi::Value&, const jsi::Value*, size_t) -> jsi::Value {
            const auto stats = heapStats();
            jsi::Object obj(rt);
            obj.setProperty(rt, "allocatedBytes", static_cast<double>(stats.allocatedBytes));
            obj.setProperty(rt, "heapSizeBytes", static_cast<double>(stats.heapSizeBytes));
            obj.setProperty(rt, "externalBytes", static_cast<double>(stats.externalBytes));
            obj.setProperty(rt, "totalAllocatedBytes", static_cast<double>(stats.totalAllocatedBytes));
            obj.setProperty(rt, "vaBytes", static_cast<double>(stats.vaBytes));
            obj.setProperty(rt, "numCollections", static_cast<double>(stats.numCollections));
            return obj;
        }));

    runtime.global().setProperty(runtime, "ReaktorFFI", std::move(rffi));

    // 3. Minimal headless WebCrypto intrinsic (`crypto.getRandomValues`) required by Kotlin/JS stdlib (`Uuid.random()`)
    if (!runtime.global().hasProperty(runtime, "crypto")) {
        jsi::Object cryptoObj(runtime);
        cryptoObj.setProperty(runtime, "getRandomValues", jsi::Function::createFromHostFunction(runtime,
            jsi::PropNameID::forAscii(runtime, "getRandomValues"), 1,
            [](jsi::Runtime& rt, const jsi::Value&, const jsi::Value* args, size_t count) -> jsi::Value {
                if (count != 1 || !args[0].isObject()) {
                    throw jsi::JSError(rt, "crypto.getRandomValues expects a TypedArray");
                }
                jsi::Object view = args[0].asObject(rt);
                jsi::ArrayBuffer ab = view.getProperty(rt, "buffer").asObject(rt).getArrayBuffer(rt);
                const size_t byteOffset = static_cast<size_t>(view.getProperty(rt, "byteOffset").asNumber());
                const size_t byteLength = static_cast<size_t>(view.getProperty(rt, "byteLength").asNumber());
                if (byteOffset <= ab.size(rt) && byteLength <= ab.size(rt) - byteOffset && byteLength > 0) {
                    uint8_t* dst = ab.data(rt) + byteOffset;
#if defined(__APPLE__) || defined(__ANDROID__) || defined(__FreeBSD__)
                    arc4random_buf(dst, byteLength);
#else
                    std::random_device rd;
                    for (size_t i = 0; i < byteLength; ++i) dst[i] = static_cast<uint8_t>(rd());
#endif
                }
                return jsi::Value(rt, args[0]);
            }));
        runtime.global().setProperty(runtime, "crypto", std::move(cryptoObj));
    }

    return runtime;
}

void RuntimeKernel::evaluate(std::string_view source, std::string_view sourceName) {
    Call call(*this);
    try {
        javascript().evaluateJavaScript(std::make_unique<jsi::StringBuffer>(std::string(source)), std::string(sourceName));
    } catch (const jsi::JSError& e) {
        throw std::runtime_error(e.what());
    }
}

void RuntimeKernel::evaluateBytes(const uint8_t* bytes, size_t length, std::string_view sourceName) {
    Call call(*this);
    if (!bytes && length > 0) throw std::invalid_argument("Byte buffer is null");
    if (isHermesBytecode(bytes, length)) {
        std::string err;
        if (auto* root = hermesRootApi(); root && !root->hermesBytecodeSanityCheck(bytes, length, &err)) {
            throw std::invalid_argument("Invalid Hermes bytecode: " + err);
        }
    }
    try {
        javascript().evaluateJavaScript(std::make_shared<OwnedByteBuffer>(bytes, length), std::string(sourceName));
    } catch (const jsi::JSError& e) {
        throw std::runtime_error(e.what());
    }
}

void RuntimeKernel::evaluateFile(std::string_view filePath, std::string_view sourceName) {
    Call call(*this);
    if (filePath.empty()) throw std::invalid_argument("Bundle file path is empty");
    auto mapped = std::make_shared<MappedFileBuffer>(std::string(filePath));
    if (mapped->size() > 0 && isHermesBytecode(mapped->data(), mapped->size())) {
        std::string err;
        if (auto* root = hermesRootApi(); root && !root->hermesBytecodeSanityCheck(mapped->data(), mapped->size(), &err)) {
            throw std::invalid_argument("Invalid Hermes bytecode file: " + err);
        }
    }
    try {
        const std::string name = sourceName.empty() ? std::string(filePath) : std::string(sourceName);
        javascript().evaluateJavaScript(std::move(mapped), name);
    } catch (const jsi::JSError& e) {
        throw std::runtime_error(e.what());
    }
}

std::string RuntimeKernel::callTypeScript(std::string_view module, std::string_view operation, std::string_view request) {
    Call call(*this);
    auto& runtime = javascript();
    try {
        const auto bridge = runtime.global().getProperty(runtime, "ReaktorTypeScript");
        if (!bridge.isObject()) throw std::logic_error("Load a TypeScript interop bundle before importing its modules");
        const auto object = bridge.asObject(runtime);
        const auto invoke = object.getPropertyAsFunction(runtime, "invoke");
        const auto result = invoke.callWithThis(runtime, object, jsi::String::createFromUtf8(runtime, std::string(module)),
            jsi::String::createFromUtf8(runtime, std::string(operation)), jsi::String::createFromUtf8(runtime, std::string(request)));
        if (!result.isString()) throw std::logic_error("A TypeScript interop operation must return JSON synchronously");
        return result.asString(runtime).utf8(runtime);
    } catch (const jsi::JSError& e) {
        throw std::runtime_error(e.what());
    }
}
}
