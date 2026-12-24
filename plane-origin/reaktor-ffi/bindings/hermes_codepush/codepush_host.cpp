#include <reaktor/ffi/RffiAbi.h>
#include <reaktor/interop/Runtime.hpp>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <memory>
#include <numeric>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {

std::vector<uint8_t> readFileBytes(const std::string& path) {
    std::ifstream in(path, std::ios::binary | std::ios::ate);
    if (!in.good()) throw std::runtime_error("Cannot open file: " + path);
    const std::streamsize sz = in.tellg();
    if (sz < 0) throw std::runtime_error("Failed to stat file: " + path);
    std::vector<uint8_t> buf(static_cast<size_t>(sz));
    in.seekg(0, std::ios::beg);
    if (sz > 0 && !in.read(reinterpret_cast<char*>(buf.data()), sz)) {
        throw std::runtime_error("Failed to read file: " + path);
    }
    return buf;
}

void require(bool cond, const std::string& msg) {
    if (!cond) throw std::runtime_error("ASSERT FAILED: " + msg);
}

double median(std::vector<double> v) {
    if (v.empty()) return 0.0;
    std::sort(v.begin(), v.end());
    const size_t n = v.size();
    return (n % 2 == 1) ? v[n / 2] : 0.5 * (v[n / 2 - 1] + v[n / 2]);
}

double percentile(std::vector<double> v, double p) {
    if (v.empty()) return 0.0;
    std::sort(v.begin(), v.end());
    const size_t idx = std::min(v.size() - 1, static_cast<size_t>(std::ceil(p * static_cast<double>(v.size())) - 1.0));
    return v[idx];
}

// Fast JSON integer array reducer on host C++ side for apples-to-apples legacy JSON JSI baseline
std::string legacyJsonReduce(std::string_view jsonReq) {
    uint64_t sum = 0;
    uint64_t cur = 0;
    bool inNum = false;
    for (char c : jsonReq) {
        if (c >= '0' && c <= '9') {
            cur = cur * 10 + static_cast<uint64_t>(c - '0');
            inNum = true;
        } else if (inNum) {
            sum += cur;
            cur = 0;
            inNum = false;
        }
    }
    if (inNum) sum += cur;
    return "{\"sum\":" + std::to_string(sum) + "}";
}

void installBenchHarness(reaktor::interop::Runtime& rt) {
    rt.evaluate(R"(
        (function() {
            var reqAb = new ArrayBuffer(96);
            var dv = new DataView(reqAb);
            dv.setUint32(0, 0x52535452, true);
            dv.setUint8(4, 4);
            dv.setUint16(6, 64, true);
            dv.setUint32(12, 96, true);
            dv.setUint32(16, 64, true);
            dv.setUint32(24, 64, true);
            dv.setUint32(32, 32, true);
            dv.setUint32(64, 11, true); dv.setUint32(68, 0, true);
            dv.setUint32(72, 22, true); dv.setUint32(76, 0, true);
            dv.setUint32(80, 33, true); dv.setUint32(84, 0, true);
            dv.setUint32(88, 44, true); dv.setUint32(92, 0, true);
            var respAb = new ArrayBuffer(128);
            var respDv = new DataView(respAb);

            var batchReq = new ArrayBuffer(64 * 96);
            var batchResp = new ArrayBuffer(64 * 72);
            var srcU8 = new Uint8Array(reqAb);
            var dstU8 = new Uint8Array(batchReq);
            for (var b = 0; b < 64; b++) dstU8.set(srcU8, b * 96);
            var batchRespDv = new DataView(batchResp);

            var jsonPayload = { words: [11, 22, 33, 44] };

            globalThis.ReaktorTypeScript = {
                invoke: function(mod, op, reqJson) {
                    var arg = JSON.parse(reqJson);
                    if (mod === 'codepush') {
                        if (op === 'fingerprint') return JSON.stringify(ReaktorCodePush.contractFingerprint(arg.mode));
                        if (op === 'boot') return ReaktorCodePush.boot(arg.version);
                        if (op === 'execute') return ReaktorCodePush.executeFeature(arg.key, arg.value);
                        if (op === 'recall') return JSON.stringify(ReaktorCodePush.recall(arg.key));
                        if (op === 'close') { ReaktorCodePush.close(); return '{"closed":true}'; }
                        if (op === 'benchKotlinDirect') {
                            return JSON.stringify(ReaktorCodePush.benchDirectHandle(arg.iters));
                        }
                        if (op === 'benchKotlinBatch') {
                            return JSON.stringify(ReaktorCodePush.benchBatch(arg.batches, arg.batchSize));
                        }
                    }
                    if (mod === 'bench') {
                        if (op === 'legacyJson') {
                            var iters = arg.iters;
                            var acc = 0;
                            for (var i = 0; i < iters; i++) {
                                var outStr = ReaktorNative.invoke('bench', 'jsonReduce', JSON.stringify(jsonPayload));
                                acc += JSON.parse(outStr).sum;
                            }
                            return JSON.stringify(acc);
                        }
                        if (op === 'rawBinary') {
                            var iters = arg.iters;
                            var acc = 0;
                            var callBin = ReaktorFFI.callBinary;
                            for (var i = 0; i < iters; i++) {
                                var n = callBin(2, reqAb, 96, respAb, 128);
                                if (n !== 72) throw new Error('Bad len ' + n);
                                acc += respDv.getUint32(64, true);
                            }
                            return JSON.stringify(acc);
                        }
                        if (op === 'rawBatch64') {
                            var batches = arg.batches;
                            var acc = 0;
                            var batchFn = ReaktorFFI.batchCall;
                            for (var i = 0; i < batches; i++) {
                                var ok = batchFn(2, 64, 96, batchReq, 72, batchResp);
                                if (ok !== 64) throw new Error('Bad batch ' + ok);
                                acc += batchRespDv.getUint32(63 * 72 + 64, true);
                            }
                            return JSON.stringify(acc);
                        }
                    }
                    throw new Error('Unknown dispatch: ' + mod + '.' + op);
                }
            };
        })();
    )", "codepush-harness.js");
}

} // namespace

int main(int argc, char** argv) {
    try {
        if (argc < 3) {
            std::cerr << "Usage: codepush_host <codepush_bundle.js> <codepush_bundle.hbc>\n";
            return 2;
        }
        const std::string jsPath = argv[1];
        const std::string hbcPath = argv[2];
        const auto jsBytes = readFileBytes(jsPath);
        const auto hbcBytes = readFileBytes(hbcPath);

        const uint32_t hbcVer = reaktor::interop::Runtime::bytecodeVersion();
        require(hbcVer >= 99u, "Expected Hermes V1 bytecode version >= 99, got " + std::to_string(hbcVer));
        require(!reaktor::interop::Runtime::isHermesBytecode(jsBytes.data(), jsBytes.size()), "JS source unexpectedly detected as HBC");
        require(reaktor::interop::Runtime::isHermesBytecode(hbcBytes.data(), hbcBytes.size()), "HBC bundle missing Hermes bytecode header");

        // Probe whether supplied .hbc matches this VM's exact HBC version (e.g. HBC 100 vs Android Prefab HBC 99)
        bool hbcMatchesVm = true;
        {
            reaktor::interop::Runtime probeVm;
            try {
                probeVm.evaluateBytes(hbcBytes.data(), hbcBytes.size(), "probe.hbc");
            } catch (const std::exception& err) {
                hbcMatchesVm = false;
                std::cout << "[HBC Admission Guard] Cleanly rejected version-mismatched .hbc (" << err.what()
                          << "); falling back to JS source on HBC v" << hbcVer << " VM\n";
            }
        }
        const auto& activeBundle = hbcMatchesVm ? hbcBytes : jsBytes;
        const std::string activeExt = hbcMatchesVm ? ".hbc" : ".js";

        std::cout << "=== Hermes V1 Kotlin/JS Reaktor-Graph OTA Code Push Verification ===\n";
        std::cout << "Engine: Hermes V1 (1.0.0), HBC version = " << hbcVer
                  << ", JS size = " << std::fixed << std::setprecision(1) << (jsBytes.size() / 1024.0) << " KiB"
                  << ", HBC file size = " << (hbcBytes.size() / 1024.0) << " KiB"
                  << ", activeFormat=" << activeExt << "\n";

        // 1. Create ONE long-lived native C++23 host RFFI runtime (survives across live OTA VM swaps)
        const uint64_t hostRffi = rffi_runtime_create();
        require(hostRffi != 0 && rffi_register_builtin_ops(hostRffi) == RFFI_OK, "Failed to initialize host RFFI runtime");

        // 2. Boot OTA v1 running REAL Kotlin/JS reaktor-graph + reaktor-service + reaktor-ffi
        auto activeVm = std::make_unique<reaktor::interop::Runtime>();
        activeVm->attachRffiRuntime(hostRffi);
        activeVm->exportFunction("bench", "jsonReduce", legacyJsonReduce);
        activeVm->evaluateBytes(activeBundle.data(), activeBundle.size(), "ota-v1" + activeExt);
        installBenchHarness(*activeVm);

        const std::string hostExpectedFp = activeVm->callTypeScript("codepush", "fingerprint", R"({"mode":"v1"})");
        const std::string v1Boot = activeVm->callTypeScript("codepush", "boot", R"({"version":1})");
        const std::string v1Out = activeVm->callTypeScript("codepush", "execute", R"({"key":42,"value":7})");
        std::cout << "[OTA v1] Contract fingerprint : " << hostExpectedFp << "\n";
        std::cout << "[OTA v1] Graph wired          : " << v1Boot << "\n";
        std::cout << "[OTA v1] executeFeature(42,7) : " << v1Out << "\n";
        require(v1Out.find("\"version\":1") != std::string::npos, "v1 version mismatch");
        require(v1Out.find("\"theme\":\"emerald-v1\"") != std::string::npos, "v1 theme mismatch");
        require(v1Out.find("\"stored\":7") != std::string::npos, "v1 stored mismatch");
        require(v1Out.find("\"reduced\":85") != std::string::npos, "v1 C++23 op_struct_reduce mismatch (7+1+33+44=85)");

        // 3. Admission Gate: Attempt OTA v3-drift (incompatible Service contract fingerprint)
        {
            auto stageVm = std::make_unique<reaktor::interop::Runtime>();
            stageVm->attachRffiRuntime(hostRffi);
            stageVm->evaluateBytes(activeBundle.data(), activeBundle.size(), "ota-v3-drift" + activeExt);
            installBenchHarness(*stageVm);
            const std::string driftFp = stageVm->callTypeScript("codepush", "fingerprint", R"({"mode":"v3-drift"})");
            require(driftFp != hostExpectedFp, "Drifted contract MUST produce a different Service.fingerprint!");
            std::cout << "[OTA v3-drift] REJECTED by contract admission gate! expected="
                      << hostExpectedFp << " got=" << driftFp << " -> v1 preserved untouched\n";
        }
        // Confirm active v1 continues serving with zero interruption
        const std::string stillV1 = activeVm->callTypeScript("codepush", "recall", R"({"key":42})");
        require(stillV1 == "7", "v1 recall after drift rejection failed: " + stillV1);

        // 4. Live Atomic Hot-Swap: OTA v1 -> OTA v2 in SAME process with ZERO host restart!
        {
            auto nextVm = std::make_unique<reaktor::interop::Runtime>();
            nextVm->attachRffiRuntime(hostRffi);
            nextVm->exportFunction("bench", "jsonReduce", legacyJsonReduce);
            nextVm->evaluateBytes(activeBundle.data(), activeBundle.size(), "ota-v2" + activeExt);
            installBenchHarness(*nextVm);
            const std::string v2Fp = nextVm->callTypeScript("codepush", "fingerprint", R"({"mode":"v2"})");
            require(v2Fp == hostExpectedFp, "v2 fingerprint must match host contract");
            const std::string v2Boot = nextVm->callTypeScript("codepush", "boot", R"({"version":2})");

            // Verify state written by OTA v1 in native C++23 host KV is immediately readable by OTA v2!
            const std::string recalledFromV1 = nextVm->callTypeScript("codepush", "recall", R"({"key":42})");
            require(recalledFromV1 == "7", "OTA v2 lost host KV state from v1: " + recalledFromV1);

            // Swap active pointer atomically and retire v1
            activeVm->callTypeScript("codepush", "close", "{}");
            activeVm = std::move(nextVm);

            const std::string v2Out = activeVm->callTypeScript("codepush", "execute", R"({"key":42,"value":7})");
            std::cout << "[OTA v2] Graph wired          : " << v2Boot << "\n";
            std::cout << "[OTA v2] Recalled v1 KV(42)   : " << recalledFromV1 << " (0 state lost across swap)\n";
            std::cout << "[OTA v2] executeFeature(42,7) : " << v2Out << "\n";
            require(v2Out.find("\"version\":2") != std::string::npos, "v2 version mismatch");
            require(v2Out.find("\"theme\":\"indigo-v2\"") != std::string::npos, "v2 theme mismatch");
            require(v2Out.find("\"stored\":70") != std::string::npos, "v2 stored mismatch (7*10=70)");
            require(v2Out.find("\"reduced\":149") != std::string::npos, "v2 C++23 op_struct_reduce mismatch (70+2+33+44=149)");
        }

        // 5. Hardware Benchmarks
        std::cout << "\n=== Hardware Benchmarks (Real Kotlin/JS Reaktor-Graph inside Hermes V1) ===\n";

        const int kColdRuns = hbcMatchesVm ? 15 : 5;
        std::vector<double> jsLoadMs, hbcLoadMs, swapMs;
        jsLoadMs.reserve(kColdRuns);
        hbcLoadMs.reserve(kColdRuns);
        swapMs.reserve(kColdRuns);

        for (int r = 0; r < kColdRuns; ++r) {
            {
                auto t0 = std::chrono::steady_clock::now();
                reaktor::interop::Runtime vm;
                vm.attachRffiRuntime(hostRffi);
                vm.evaluateBytes(jsBytes.data(), jsBytes.size(), "cold.js");
                auto t1 = std::chrono::steady_clock::now();
                jsLoadMs.push_back(std::chrono::duration<double, std::milli>(t1 - t0).count());
            }
            if (hbcMatchesVm) {
                auto t0 = std::chrono::steady_clock::now();
                reaktor::interop::Runtime vm;
                vm.attachRffiRuntime(hostRffi);
                vm.evaluateBytes(hbcBytes.data(), hbcBytes.size(), "cold.hbc");
                auto t1 = std::chrono::steady_clock::now();
                hbcLoadMs.push_back(std::chrono::duration<double, std::milli>(t1 - t0).count());
            }
            {
                auto t0 = std::chrono::steady_clock::now();
                reaktor::interop::Runtime vm;
                vm.attachRffiRuntime(hostRffi);
                vm.evaluateBytes(activeBundle.data(), activeBundle.size(), "swap" + activeExt);
                installBenchHarness(vm);
                const std::string fp = vm.callTypeScript("codepush", "fingerprint", R"({"mode":"v2"})");
                require(fp == hostExpectedFp, "swap fp mismatch");
                vm.callTypeScript("codepush", "boot", R"({"version":2})");
                const std::string out = vm.callTypeScript("codepush", "execute", R"({"key":42,"value":7})");
                require(out.find("\"reduced\":149") != std::string::npos, "swap exec mismatch");
                auto t1 = std::chrono::steady_clock::now();
                swapMs.push_back(std::chrono::duration<double, std::milli>(t1 - t0).count());
            }
        }

        const double jsLoadMed = median(jsLoadMs);
        const double hbcLoadMed = hbcMatchesVm ? median(hbcLoadMs) : 0.0;
        const double swapMed = median(swapMs);
        const double swapP99 = percentile(swapMs, 0.99);

        // Warmup all call paths before timing
        activeVm->callTypeScript("bench", "legacyJson", R"({"iters":5000})");
        activeVm->callTypeScript("codepush", "benchKotlinDirect", R"({"iters":10000})");
        activeVm->callTypeScript("bench", "rawBinary", R"({"iters":10000})");
        activeVm->callTypeScript("codepush", "benchKotlinBatch", R"({"batches":200,"batchSize":64})");
        activeVm->callTypeScript("bench", "rawBatch64", R"({"batches":200})");

        // 5a. Legacy Hermes JSON JSI (ReaktorNative.invoke + JSON.stringify/parse)
        constexpr int kJsonIters = 100000;
        auto t0 = std::chrono::steady_clock::now();
        const std::string jsonAcc = activeVm->callTypeScript("bench", "legacyJson", "{\"iters\":" + std::to_string(kJsonIters) + "}");
        auto t1 = std::chrono::steady_clock::now();
        require(std::stoll(jsonAcc) == static_cast<long long>(kJsonIters) * 110LL, "JSON checksum mismatch: " + jsonAcc);
        const double legacyJsonNs = std::chrono::duration<double, std::nano>(t1 - t0).count() / kJsonIters;

        // 5b. Real Kotlin/JS DirectCallHandle.invokeRaw -> zero-copy Int8Array.buffer -> ReaktorFFI.callBinary -> C++23
        constexpr int kBinIters = 250000;
        t0 = std::chrono::steady_clock::now();
        const std::string ktAcc = activeVm->callTypeScript("codepush", "benchKotlinDirect", "{\"iters\":" + std::to_string(kBinIters) + "}");
        t1 = std::chrono::steady_clock::now();
        require(std::stoll(ktAcc) == static_cast<long long>(kBinIters) * 110LL, "Kotlin direct checksum mismatch: " + ktAcc);
        const double ktDirectNs = std::chrono::duration<double, std::nano>(t1 - t0).count() / kBinIters;

        // 5c. Raw JS inside Hermes V1 -> ReaktorFFI.callBinary (5-arg zero-copy ArrayBuffer) -> C++23
        t0 = std::chrono::steady_clock::now();
        const std::string rawAcc = activeVm->callTypeScript("bench", "rawBinary", "{\"iters\":" + std::to_string(kBinIters) + "}");
        t1 = std::chrono::steady_clock::now();
        require(std::stoll(rawAcc) == static_cast<long long>(kBinIters) * 110LL, "Raw binary checksum mismatch: " + rawAcc);
        const double rawBinNs = std::chrono::duration<double, std::nano>(t1 - t0).count() / kBinIters;

        // 5d. Real Kotlin/JS HermesBinaryRuntime.batchCall(64) -> C++23 rffi_batch_call
        constexpr int kBatches = 10000;
        constexpr int kBatchSz = 64;
        t0 = std::chrono::steady_clock::now();
        const std::string ktBatchAcc = activeVm->callTypeScript("codepush", "benchKotlinBatch",
            "{\"batches\":" + std::to_string(kBatches) + ",\"batchSize\":" + std::to_string(kBatchSz) + "}");
        t1 = std::chrono::steady_clock::now();
        require(std::stoll(ktBatchAcc) == static_cast<long long>(kBatches) * 110LL, "Kotlin batch checksum mismatch");
        const double ktBatchPerCallNs = std::chrono::duration<double, std::nano>(t1 - t0).count() / (kBatches * kBatchSz);

        // 5e. Raw JS ReaktorFFI.batchCall(64) -> C++23 rffi_batch_call
        t0 = std::chrono::steady_clock::now();
        const std::string rawBatchAcc = activeVm->callTypeScript("bench", "rawBatch64", "{\"batches\":" + std::to_string(kBatches) + "}");
        t1 = std::chrono::steady_clock::now();
        require(std::stoll(rawBatchAcc) == static_cast<long long>(kBatches) * 110LL, "Raw batch checksum mismatch");
        const double rawBatchPerCallNs = std::chrono::duration<double, std::nano>(t1 - t0).count() / (kBatches * kBatchSz);

        std::cout << std::fixed << std::setprecision(2);
        std::cout << "COLD_LOAD   js_source_ms=" << jsLoadMed
                  << "  hbc_ms=" << hbcLoadMed
                  << "  speedup=" << (hbcLoadMed > 0.0 ? (jsLoadMed / hbcLoadMed) : 0.0) << "x\n";
        std::cout << "HOT_SWAP    e2e_median_ms=" << swapMed
                  << "  e2e_p99_ms=" << swapP99 << "\n";
        std::cout << "CALL_LATENCY  legacy_json_jsi_ns=" << legacyJsonNs
                  << "  kotlin_js_direct_rffi_ns=" << ktDirectNs
                  << "  raw_js_rffi_ns=" << rawBinNs
                  << "  kotlin_js_batch64_ns=" << ktBatchPerCallNs
                  << "  raw_js_batch64_ns=" << rawBatchPerCallNs << "\n";
        std::cout << "SPEEDUPS    kotlin_direct_vs_json=" << (legacyJsonNs / ktDirectNs) << "x"
                  << "  raw_rffi_vs_json=" << (legacyJsonNs / rawBinNs) << "x"
                  << "  kotlin_batch64_vs_json=" << (legacyJsonNs / ktBatchPerCallNs) << "x"
                  << "  raw_batch64_vs_json=" << (legacyJsonNs / rawBatchPerCallNs) << "x\n";

        activeVm->callTypeScript("codepush", "close", "{}");
        activeVm.reset();
        require(rffi_runtime_close(hostRffi) == RFFI_OK, "Failed to close host RFFI runtime");
        return 0;
    } catch (const std::exception& e) {
        std::cerr << "ERROR: " << e.what() << "\n";
        return 1;
    }
}
