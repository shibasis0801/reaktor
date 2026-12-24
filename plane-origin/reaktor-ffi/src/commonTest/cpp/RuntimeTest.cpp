#include <reaktor/interop/Runtime.h>
#include <reaktor/interop/Runtime.hpp>
#include <reaktor/ffi/RffiAbi.h>
#include <fstream>
#include <iostream>
#include <sstream>
#include <stdexcept>
#include <thread>
#include <vector>

static void require(bool condition, const char* message) { if (!condition) throw std::runtime_error(message); }
template<class Operation> static void rejects(Operation operation, const char* expected) {
    try { operation(); } catch (const std::exception& error) {
        require(std::string(error.what()).find(expected) != std::string::npos, error.what());
        return;
    }
    throw std::runtime_error("Expected operation to fail");
}
static ReaktorInteropResult* callback(void* context, const char* module, const char* operation, const char* request) {
    ++*static_cast<unsigned*>(context);
    require(std::string(module) == "host" && std::string(operation) == "echo", "Host dispatch lost operation identity");
    return ReaktorInterop_success(request);
}
int main(int argc, char** argv) {
    try {
        require(argc == 2, "Expected the generated TypeScript bundle path");
        std::ifstream input(argv[1]); require(input.good(), "TypeScript bundle is missing");
        std::ostringstream source; source << input.rdbuf();
        unsigned callbacks = 0;
        reaktor::interop::Runtime runtime([&](std::string_view module, std::string_view operation, std::string_view request) {
            require(module == "host" && operation == "echo", "Unexpected host operation"); ++callbacks; return std::string(request);
        });
        runtime.exportFunction("cpp", "echo", [](std::string_view request) { return std::string(request); });
        runtime.evaluate(source.str(), "reaktor-ffi.js");
        require(runtime.callTypeScript("reaktor.diagnostics", "hello", "{}") == R"json("Hello from C++ (Hermes 2)")json",
                "Declarative C++ exports are missing from the runtime");
        runtime.evaluate(R"(ReaktorFfi.exportModule('roundtrip', {
            cpp: request => ReaktorFfi.native.module('cpp').function('echo')(request),
            host: request => ReaktorFfi.native.module('host').function('echo')(request)
        });)", "roundtrip.js");
        const std::string request = R"({"text":"unicode λ 🎉","nested":{"count":42},"nullable":null})";
        require(runtime.callTypeScript("roundtrip", "cpp", request) == request, "C++ → TypeScript → C++ round trip failed");
        require(runtime.callTypeScript("roundtrip", "host", request) == request && callbacks == 1, "TypeScript host callback failed");
        require(runtime.callNative("host", "echo", request) == request && callbacks == 2, "C++ host callback failed");
        rejects([&] { runtime.callTypeScript("roundtrip", "missing", request); }, "No TypeScript operation");
        rejects([&] { runtime.exportFunction("cpp", "echo", [](std::string_view value) { return std::string(value); }); }, "already exported");
        std::thread different([&] { rejects([&] { runtime.callNative("cpp", "echo", request); }, "different thread"); }); different.join();

        // Hermes V1 + zero-copy jsi::ArrayBuffer ReaktorFFI bridge verification
        require(reaktor::interop::Runtime::bytecodeVersion() >= 99u, "Expected Hermes V1 bytecode version >= 99");
        require(ReaktorInterop_bytecodeVersion() >= 99u, "C ABI bytecodeVersion must report Hermes V1");
        runtime.evaluate(R"(
            if (typeof ReaktorFFI !== 'object') throw new Error('ReaktorFFI bridge missing');
            if (ReaktorFFI.engineInfo() !== 'hermes-v1-1.0.0') throw new Error('Unexpected engineInfo');
            if (ReaktorFFI.bytecodeVersion() < 99) throw new Error('Expected HBC >= 99');

            function makeStructBlock(words) {
                var ab = new ArrayBuffer(64 + words.length * 8);
                var dv = new DataView(ab);
                dv.setUint32(0, 0x52535452, true); // "RSTR"
                dv.setUint8(4, 4);                 // Rev 4
                dv.setUint16(6, 64, true);         // header_bytes
                dv.setUint32(12, ab.byteLength, true);
                dv.setUint32(16, 64, true);        // shape_off
                dv.setUint32(24, 64, true);        // heap_off
                dv.setUint32(32, words.length * 8, true);
                for (var i = 0; i < words.length; i++) {
                    dv.setUint32(64 + i * 8, words[i] >>> 0, true);
                    dv.setUint32(64 + i * 8 + 4, 0, true);
                }
                return ab;
            }

            var req = makeStructBlock([11, 22, 33, 44]);
            if (ReaktorFFI.verifyStruct(req, 0, 96) !== 0) throw new Error('verifyStruct failed');
            var resp = new ArrayBuffer(128);
            var written = ReaktorFFI.callBinary(2, req, 0, 96, resp, 0, 128);
            if (written !== 72) throw new Error('Expected 72B reduced block, got ' + written);
            if (ReaktorFFI.verifyStruct(resp, 0, written) !== 0) throw new Error('Reduced block failed verify');
            var sumLo = new DataView(resp).getUint32(64, true);
            if (sumLo !== 110) throw new Error('Expected sum 110, got ' + sumLo);

            // Batch call 16 blocks across one JSI boundary crossing
            var batchReq = new ArrayBuffer(16 * 96);
            var batchResp = new ArrayBuffer(16 * 72);
            var srcU8 = new Uint8Array(req);
            var dstU8 = new Uint8Array(batchReq);
            for (var b = 0; b < 16; b++) dstU8.set(srcU8, b * 96);
            var okCount = ReaktorFFI.batchCall(2, 16, 96, batchReq, 72, batchResp);
            if (okCount !== 16) throw new Error('Expected 16 OK batch items, got ' + okCount);
            if (new DataView(batchResp).getUint32(15 * 72 + 64, true) !== 110) throw new Error('Batch item 15 mismatch');

            var held = {};
            ReaktorFFI.setExternalMemoryPressure(held, 1024 * 1024);
            globalThis.__reaktorHeld = held;
            var info = ReaktorFFI.heapInfo();
            if (!(info.allocatedBytes > 0) || !(info.heapSizeBytes > 0)) throw new Error('Invalid heapInfo');
            if (!(info.externalBytes >= 1024 * 1024)) throw new Error('External memory pressure not reflected');
        )", "rffi-binary-check.js");

        // Hermes V1 MemoryConfig, trimMemory, and heapStats checks
        {
            const auto beforeTrim = runtime.heapStats();
            require(beforeTrim.allocatedBytes > 0 && beforeTrim.heapSizeBytes > 0, "heapStats must report live bytes");
            require(beforeTrim.externalBytes >= (1024u * 1024u), "heapStats must include external memory pressure");
            runtime.trimMemory("test_pressure");
            const auto afterTrim = runtime.heapStats();
            require(afterTrim.numCollections > beforeTrim.numCollections, "trimMemory must trigger Hermes GC");

            reaktor::interop::MemoryConfig tight{};
            tight.initHeapBytes = 4u << 20;
            tight.maxHeapBytes = 16u << 20;
            tight.occupancyTarget = 0.5;
            tight.releaseUnusedYoungOnFull = true;
            tight.name = "reaktor-ota-staging";
            reaktor::interop::Runtime staging({}, tight);
            require(staging.heapStats().heapSizeBytes == 0, "Lazy Hermes VM should report 0 before boot");
            staging.trimMemory("before_boot");
            staging.evaluate("1 + 1", "staging.js");
            require(staging.heapStats().allocatedBytes > 0, "Staging VM must boot with bounded GCConfig");
            staging.trimMemory("ota_release");
        }

        // Shared host rffi_runtime state persistence across live VM swap (OTA Code Push model)
        const uint64_t sharedRffi = rffi_runtime_create();
        require(sharedRffi != 0 && rffi_register_builtin_ops(sharedRffi) == RFFI_OK, "Shared RFFI runtime setup failed");
        {
            reaktor::interop::Runtime vmV1;
            vmV1.attachRffiRuntime(sharedRffi);
            const std::string putScript = R"(
                var kv = new ArrayBuffer(16);
                var dv = new DataView(kv);
                dv.setUint32(0, 42, true); dv.setUint32(4, 0, true);
                dv.setUint32(8, 9001, true); dv.setUint32(12, 0, true);
                var out = new ArrayBuffer(8);
                if (ReaktorFFI.callBinary(3, kv, 16, out, 8) !== 8) throw new Error('KV put failed');
            )";
            vmV1.evaluateBytes(reinterpret_cast<const uint8_t*>(putScript.data()), putScript.size(), "ota-v1.js");
        }
        {
            reaktor::interop::Runtime vmV2;
            vmV2.attachRffiRuntime(sharedRffi);
            const std::string getScript = R"(
                var k = new ArrayBuffer(8);
                new DataView(k).setUint32(0, 42, true);
                var out = new ArrayBuffer(8);
                if (ReaktorFFI.callBinary(4, k, 8, out, 8) !== 8) throw new Error('KV get failed');
                if (new DataView(out).getUint32(0, true) !== 9001) throw new Error('Host KV state lost across VM swap');
            )";
            vmV2.evaluateBytes(reinterpret_cast<const uint8_t*>(getScript.data()), getScript.size(), "ota-v2.js");
        }
        require(rffi_runtime_close(sharedRffi) == RFFI_OK, "Shared RFFI close failed");

        auto* abi = ReaktorInterop_create(callback, &callbacks);
        require(abi, "C ABI runtime creation failed");
        auto* result = ReaktorInterop_native(abi, "host", "echo", request.c_str());
        require(!ReaktorInterop_error(result) && std::string(ReaktorInterop_value(result)) == request, "C ABI callback round trip failed");
        ReaktorInterop_release(result);
        result = ReaktorInterop_native(nullptr, "host", "echo", request.c_str());
        require(ReaktorInterop_error(result), "Null runtime must return an owned failure"); ReaktorInterop_release(result);
        result = ReaktorInterop_native(abi, nullptr, "echo", request.c_str());
        require(ReaktorInterop_error(result), "Null module must return an owned failure"); ReaktorInterop_release(result);
        const reaktor::interop::Codec<std::string> json{[](const auto& value) { return value; }, [](std::string_view value) { return std::string(value); }};
        require(runtime.callTypeScript("roundtrip", "cpp", request, json, json) == request, "Typed C++ import failed");
        auto* closed = ReaktorInterop_close(abi); require(!ReaktorInterop_error(closed), "C ABI close failed"); ReaktorInterop_release(closed);

        ReaktorInteropMemoryConfig cMem{4u << 20, 16u << 20, 0.5, 1, 0};
        auto* boundedAbi = ReaktorInterop_createWithMemory(callback, &callbacks, &cMem);
        require(boundedAbi, "C ABI createWithMemory failed");
        auto* evalRes = ReaktorInterop_evaluate(boundedAbi, "globalThis.__x = 42;", "c-mem.js");
        require(!ReaktorInterop_error(evalRes), "C ABI evaluate failed"); ReaktorInterop_release(evalRes);
        ReaktorInteropHeapStats cStats{};
        require(ReaktorInterop_heapStats(boundedAbi, &cStats) == 1 && cStats.allocatedBytes > 0, "C ABI heapStats failed");
        auto* trimRes = ReaktorInterop_trimMemory(boundedAbi, "c_abi_trim");
        require(!ReaktorInterop_error(trimRes), "C ABI trimMemory failed"); ReaktorInterop_release(trimRes);
        ReaktorInteropHeapStats cStatsAfter{};
        require(ReaktorInterop_heapStats(boundedAbi, &cStatsAfter) == 1 && cStatsAfter.numCollections > cStats.numCollections, "C ABI trimMemory did not collect");
        auto* boundedClosed = ReaktorInterop_close(boundedAbi); require(!ReaktorInterop_error(boundedClosed), "C ABI bounded close failed"); ReaktorInterop_release(boundedClosed);
        std::cout << "C++, TypeScript, Hermes V1 zero-copy ReaktorFFI, host callbacks, C ABI ownership and thread checks passed\n";
        return 0;
    } catch (const std::exception& error) { std::cerr << error.what() << '\n'; return 1; }
}
