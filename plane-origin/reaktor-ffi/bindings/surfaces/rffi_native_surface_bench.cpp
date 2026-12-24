#include <reaktor/ffi/RffiAbi.h>
#include <rffi/RffiStructVerify.hpp>

#include <arpa/inet.h>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <iomanip>
#include <iostream>
#include <string>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <unistd.h>
#include <vector>

namespace {

void require(bool cond, const char* msg) {
    if (!cond) {
        std::cerr << "FAIL: " << msg << "\n";
        std::exit(1);
    }
}

std::vector<uint8_t> makeTestStruct(uint32_t totalBytes) {
    if (totalBytes < 96u) totalBytes = 96u;
    totalBytes = (totalBytes + 7u) & ~7u;
    std::vector<uint8_t> buf(totalBytes, 0);
    const uint32_t payloadLen = totalBytes - 64u;
    std::vector<uint8_t> payload(payloadLen, 0);
    const uint32_t words = payloadLen / 8u;
    for (uint32_t i = 0; i < words; ++i) {
        reaktor::ffi::store_u64_le(payload.data() + i * 8u, static_cast<uint64_t>((i & 3u) + 1u) * 11ull);
    }
    const uint32_t written = reaktor::ffi::write_minimal_struct_block(
        buf.data(), static_cast<uint32_t>(buf.size()), 0x1BCDEF0123456789ull, payload.data(), payloadLen);
    require(written == totalBytes, "write_minimal_struct_block failed");
    return buf;
}

uint64_t jsonReduceBaseline(const std::string& json) {
    uint64_t sum = 0, cur = 0;
    bool inNum = false;
    for (char c : json) {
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
    return sum;
}

bool readAll(int fd, uint8_t* dst, size_t n) {
    size_t got = 0;
    while (got < n) {
        ssize_t r = ::read(fd, dst + got, n - got);
        if (r <= 0) return false;
        got += static_cast<size_t>(r);
    }
    return true;
}

bool writeAll(int fd, const uint8_t* src, size_t n) {
    size_t put = 0;
    while (put < n) {
        ssize_t w = ::write(fd, src + put, n - put);
        if (w <= 0) return false;
        put += static_cast<size_t>(w);
    }
    return true;
}

double benchUdsCrossProcess(const std::string& /*sockPath*/, uint32_t payloadBytes, bool jsonMode, int iters) {
    int sv[2] = {-1, -1};
    require(::socketpair(AF_UNIX, SOCK_STREAM, 0, sv) == 0, "uds socketpair failed");

    pid_t pid = ::fork();
    require(pid >= 0, "fork failed");
    if (pid == 0) {
        ::close(sv[0]);
        int cfd = sv[1];
        std::vector<uint8_t> buf;
        uint8_t reply[32];
        for (int i = 0; i < iters; ++i) {
            uint32_t len = 0;
            if (!readAll(cfd, reinterpret_cast<uint8_t*>(&len), 4)) _exit(3);
            buf.resize(len);
            if (len > 0 && !readAll(cfd, buf.data(), len)) _exit(4);
            if (jsonMode) {
                uint64_t s = 0;
                for (uint8_t b : buf) s += b;
                char out[64];
                int n = std::snprintf(out, sizeof(out), "{\"s\":%llu}\n", static_cast<unsigned long long>(s));
                uint32_t rlen = static_cast<uint32_t>(n);
                writeAll(cfd, reinterpret_cast<uint8_t*>(&rlen), 4);
                writeAll(cfd, reinterpret_cast<uint8_t*>(out), rlen);
            } else {
                uint64_t h = (len >= 72) ? reaktor::ffi::load_u64_le(buf.data() + 64) : 0;
                reaktor::ffi::store_u64_le(reply, h ^ len);
                uint32_t rlen = 8;
                writeAll(cfd, reinterpret_cast<uint8_t*>(&rlen), 4);
                writeAll(cfd, reply, 8);
            }
        }
        ::close(cfd);
        _exit(0);
    }

    ::close(sv[1]);
    int fd = sv[0];

    std::vector<uint8_t> req = jsonMode
        ? std::vector<uint8_t>(payloadBytes, 'a')
        : makeTestStruct(payloadBytes);
    if (jsonMode && req.size() >= 12) {
        std::memcpy(req.data(), "{\"d\":\"", 6);
        req[req.size() - 3] = '"';
        req[req.size() - 2] = '}';
        req[req.size() - 1] = '\n';
    }
    std::vector<uint8_t> resp(128);
    uint32_t reqLen = static_cast<uint32_t>(req.size());

    auto t0 = std::chrono::steady_clock::now();
    for (int i = 0; i < iters; ++i) {
        require(writeAll(fd, reinterpret_cast<uint8_t*>(&reqLen), 4), "uds write len");
        require(writeAll(fd, req.data(), reqLen), "uds write body");
        uint32_t rlen = 0;
        require(readAll(fd, reinterpret_cast<uint8_t*>(&rlen), 4), "uds read len");
        require(readAll(fd, resp.data(), rlen), "uds read body");
    }
    auto t1 = std::chrono::steady_clock::now();
    ::close(fd);
    int st = 0;
    ::waitpid(pid, &st, 0);
    return std::chrono::duration<double, std::micro>(t1 - t0).count() / iters;
}

double benchShmCrossProcess(const std::string& shmPath, uint32_t payloadBytes, int iters) {
    rffi_shm_channel_t* srvCh = rffi_shm_create(shmPath.c_str(), 256, 8u * 1024u * 1024u);
    require(srvCh != nullptr, "rffi_shm_create failed");

    pid_t pid = ::fork();
    require(pid >= 0, "fork failed");
    if (pid == 0) {
        uint64_t rt = rffi_runtime_create();
        rffi_register_builtin_ops(rt);
        int served = 0;
        while (served < iters) {
            int r = rffi_shm_serve_once(srvCh, rt, 65536, 1000);
            if (r > 0) served += r;
        }
        rffi_runtime_close(rt);
        rffi_shm_close(srvCh, 0);
        _exit(0);
    }

    rffi_shm_channel_t* cliCh = rffi_shm_attach(shmPath.c_str());
    require(cliCh != nullptr, "rffi_shm_attach failed");

    std::vector<uint8_t> tmpl = makeTestStruct(payloadBytes);
    uint64_t acc = 0;
    // Warmup 200 calls
    const uint32_t warm = (iters > 400) ? 200u : 20u;
    const uint32_t meas = static_cast<uint32_t>(iters) - warm;
    for (uint32_t i = 0; i < warm; ++i) {
        uint64_t reqOff = 0;
        uint8_t* loaned = rffi_shm_loan_req(cliCh, static_cast<uint32_t>(tmpl.size()), &reqOff);
        require(loaned != nullptr, "rffi_shm_loan_req failed");
        std::memcpy(loaned, tmpl.data(), tmpl.size());
        const uint8_t* rptr = nullptr;
        uint32_t rlen = 0;
        int32_t n = rffi_shm_submit_borrow(cliCh, 5u, reqOff, static_cast<uint32_t>(tmpl.size()), &rptr, &rlen, 65536);
        require(n == 72, "shm warmup failed");
        require(rffi_shm_release(cliCh, reqOff) == 0, "shm release failed");
    }

    auto t0 = std::chrono::steady_clock::now();
    for (uint32_t i = 0; i < meas; ++i) {
        uint64_t reqOff = 0;
        uint8_t* loaned = rffi_shm_loan_req(cliCh, static_cast<uint32_t>(tmpl.size()), &reqOff);
        require(loaned != nullptr, "rffi_shm_loan_req failed");
        std::memcpy(loaned, tmpl.data(), tmpl.size());
        const uint8_t* rptr = nullptr;
        uint32_t rlen = 0;
        int32_t n = rffi_shm_submit_borrow(cliCh, 5u, reqOff, static_cast<uint32_t>(tmpl.size()), &rptr, &rlen, 65536);
        require(n == 72, "shm call failed");
        acc += reaktor::ffi::load_u64_le(rptr + 64);
        require(rffi_shm_release(cliCh, reqOff) == 0, "shm release failed");
    }
    auto t1 = std::chrono::steady_clock::now();
    require(acc != 0, "shm checksum zero");

    rffi_shm_close(cliCh, 0);
    int st = 0;
    ::waitpid(pid, &st, 0);
    rffi_shm_close(srvCh, 1);
    return std::chrono::duration<double, std::micro>(t1 - t0).count() / meas;
}

} // namespace

int main(int argc, char** argv) {
    const std::string surface = (argc >= 2) ? argv[1] : "native";
    const std::string tmpDir  = (argc >= 3) ? argv[2] : "/tmp";

    uint64_t rt = rffi_runtime_create();
    require(rt != 0 && rffi_register_builtin_ops(rt) == RFFI_OK, "runtime init failed");

    // ---- TIER 1: Same-Process C++23 ----
    auto block96 = makeTestStruct(96);
    uint8_t resp[128];
    constexpr int kT1Iters = 1000000;
    for (int i = 0; i < 10000; ++i) {
        rffi_call_sync_len(rt, 2u, block96.data(), 96u, resp, 128u);
    }
    uint64_t acc = 0;
    auto t0 = std::chrono::steady_clock::now();
    for (int i = 0; i < kT1Iters; ++i) {
        int32_t n = rffi_call_sync_len(rt, 2u, block96.data(), 96u, resp, 128u);
        if (n != 72) return 11;
        acc += reaktor::ffi::load_u64_le(resp + 64);
    }
    auto t1 = std::chrono::steady_clock::now();
    require(acc == static_cast<uint64_t>(kT1Iters) * 110ull, "T1 checksum mismatch");
    const double t1SingleNs = std::chrono::duration<double, std::nano>(t1 - t0).count() / kT1Iters;

    // Tier 1 Batch-64
    constexpr int kBatchSz = 64;
    constexpr int kBatches = 50000;
    std::vector<uint8_t> reqSlab(kBatchSz * 96);
    std::vector<uint8_t> respSlab(kBatchSz * 72);
    rffi_batch_item_t items[kBatchSz];
    for (int b = 0; b < kBatchSz; ++b) {
        std::memcpy(reqSlab.data() + b * 96, block96.data(), 96);
        items[b] = rffi_batch_item_t{2u, static_cast<uint32_t>(b * 96), 96u, 0u, 0u, 0u};
    }
    acc = 0;
    t0 = std::chrono::steady_clock::now();
    for (int i = 0; i < kBatches; ++i) {
        rffi_batch_call(rt, items, kBatchSz, reqSlab.data(), static_cast<uint32_t>(reqSlab.size()),
                        respSlab.data(), static_cast<uint32_t>(respSlab.size()));
        acc += reaktor::ffi::load_u64_le(respSlab.data() + (kBatchSz - 1) * 72 + 64);
    }
    t1 = std::chrono::steady_clock::now();
    require(acc == static_cast<uint64_t>(kBatches) * 110ull, "T1 batch checksum mismatch");
    const double t1BatchNs = std::chrono::duration<double, std::nano>(t1 - t0).count() / (kBatches * kBatchSz);

    // Tier 1 JSON baseline
    constexpr int kJsonIters = 200000;
    acc = 0;
    t0 = std::chrono::steady_clock::now();
    for (int i = 0; i < kJsonIters; ++i) {
        std::string reqJson = "{\"words\":[11,22,33,44]}";
        uint64_t s = jsonReduceBaseline(reqJson);
        std::string outJson = "{\"sum\":" + std::to_string(s) + "}";
        acc += jsonReduceBaseline(outJson);
    }
    t1 = std::chrono::steady_clock::now();
    require(acc == static_cast<uint64_t>(kJsonIters) * 110ull, "T1 JSON checksum mismatch");
    const double t1JsonNs = std::chrono::duration<double, std::nano>(t1 - t0).count() / kJsonIters;

    // ---- TIER 2: Real Two-Process Shared-Memory IPC vs UDS JSON & Binary ----
    const uint32_t sizes[] = {64, 4096, 65536, 262144, 1048576};
    const int shmIters[]   = {10000, 10000, 5000, 3000, 2000};
    const int udsIters[]   = {2000, 1500, 400, 200, 100};

    std::cout << std::fixed << std::setprecision(2);
    std::cout << "SURFACE=" << surface << "\n";
    std::cout << "TIER1 cpp_single_ns=" << t1SingleNs
              << " cpp_batch64_ns=" << t1BatchNs
              << " cpp_json_ns=" << t1JsonNs
              << " speedup_single=" << (t1JsonNs / t1SingleNs) << "x\n";

    for (int idx = 0; idx < 5; ++idx) {
        const uint32_t sz = sizes[idx];
        const std::string shmFile = tmpDir + "/rffi_surf_" + surface + "_" + std::to_string(sz) + ".shm";
        const std::string udsFile = tmpDir + "/rffi_surf_" + surface + "_" + std::to_string(sz) + ".sock";
        const double shmUs = benchShmCrossProcess(shmFile, sz, shmIters[idx]);
        const double udsBinUs = benchUdsCrossProcess(udsFile, sz, false, udsIters[idx]);
        const double udsJsonUs = benchUdsCrossProcess(udsFile, sz, true, udsIters[idx]);
        std::cout << "TIER2 bytes=" << sz
                  << " shm_zc_us=" << shmUs
                  << " uds_bin_us=" << udsBinUs
                  << " uds_json_us=" << udsJsonUs
                  << " vs_uds_json=" << (udsJsonUs / shmUs) << "x\n";
    }

    // ---- TIER 3: Loopback Multiplexed Binary TCP + 5-Hop 1-RTT Promise Pipelining ----
    uint16_t port = 0;
    rffi_net_server_t* srv = rffi_net_server_start(0, rt, &port);
    require(srv != nullptr && port > 0, "net server start failed");
    rffi_net_client_t* cli = rffi_net_client_connect("127.0.0.1", port);
    require(cli != nullptr, "net client connect failed");

    uint8_t seed[8], out8[8];
    reaktor::ffi::store_u64_le(seed, 42ull);
    const uint32_t ops[5] = {10, 11, 12, 13, 14};

    // Warmup
    for (int i = 0; i < 100; ++i) {
        rffi_net_call(cli, 10u, seed, 8u, out8, 8u);
        rffi_net_call_pipeline(cli, ops, 5u, seed, 8u, out8, 8u);
    }

    constexpr int kNetIters = 2000;
    // Unary
    t0 = std::chrono::steady_clock::now();
    for (int i = 0; i < kNetIters; ++i) {
        require(rffi_net_call(cli, 10u, seed, 8u, out8, 8u) == 8, "net unary failed");
    }
    t1 = std::chrono::steady_clock::now();
    const double t3UnaryUs = std::chrono::duration<double, std::micro>(t1 - t0).count() / kNetIters;

    // 5-hop sequential
    uint64_t seqVal = 0;
    t0 = std::chrono::steady_clock::now();
    for (int i = 0; i < kNetIters; ++i) {
        uint8_t cur[8];
        std::memcpy(cur, seed, 8);
        for (int h = 0; h < 5; ++h) {
            require(rffi_net_call(cli, ops[h], cur, 8u, out8, 8u) == 8, "net seq hop failed");
            std::memcpy(cur, out8, 8);
        }
        seqVal = reaktor::ffi::load_u64_le(cur);
    }
    t1 = std::chrono::steady_clock::now();
    const double t3Seq5Us = std::chrono::duration<double, std::micro>(t1 - t0).count() / kNetIters;

    // 5-hop pipelined (1 RTT!)
    uint64_t pipeVal = 0;
    t0 = std::chrono::steady_clock::now();
    for (int i = 0; i < kNetIters; ++i) {
        require(rffi_net_call_pipeline(cli, ops, 5u, seed, 8u, out8, 8u) == 8, "net pipe failed");
        pipeVal = reaktor::ffi::load_u64_le(out8);
    }
    t1 = std::chrono::steady_clock::now();
    require(pipeVal == seqVal, "T3 pipeline checksum mismatch");
    const double t3Pipe5Us = std::chrono::duration<double, std::micro>(t1 - t0).count() / kNetIters;

    std::cout << "TIER3 unary_us=" << t3UnaryUs
              << " seq5_us=" << t3Seq5Us
              << " pipe5_us=" << t3Pipe5Us
              << " pipe_speedup=" << (t3Seq5Us / t3Pipe5Us) << "x\n";

    rffi_net_client_close(cli);
    rffi_net_server_stop(srv);
    rffi_runtime_close(rt);
    return 0;
}
