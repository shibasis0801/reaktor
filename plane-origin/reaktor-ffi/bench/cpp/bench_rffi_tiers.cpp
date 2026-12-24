#include <reaktor/ffi/RffiAbi.h>
#include "rffi/RffiStructVerify.hpp"

#include <algorithm>
#include <arpa/inet.h>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <map>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <string>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <thread>
#include <unistd.h>
#include <vector>

using namespace reaktor::ffi;
using Clock = std::chrono::steady_clock;

static inline double ns_since(Clock::time_point t0) {
    return static_cast<double>(std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now() - t0).count());
}

static bool read_all(int fd, uint8_t* dst, size_t len) {
    size_t got = 0;
    while (got < len) {
        ssize_t n = ::recv(fd, dst + got, len - got, 0);
        if (n <= 0) return false;
        got += static_cast<size_t>(n);
    }
    return true;
}

static bool write_all(int fd, const uint8_t* src, size_t len) {
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = ::send(fd, src + sent, len - sent, 0);
        if (n <= 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

/* ============================================================================
 * TIER 1: Direct C++23 rffi_call_sync_len / rffi_batch_call vs Legacy std::map JSON
 * ============================================================================ */
static void bench_tier1_cpp() {
    uint64_t rt = rffi_runtime_create();
    rffi_register_builtin_ops(rt);

    uint8_t payload[32];
    store_u64_le(payload + 0, 10);
    store_u64_le(payload + 8, 20);
    store_u64_le(payload + 16, 30);
    store_u64_le(payload + 24, 40);
    uint8_t req[96], resp[128];
    write_minimal_struct_block(req, sizeof(req), 1ull, payload, sizeof(payload));

    // Warmup
    uint64_t sink = 0;
    for (int i = 0; i < 100000; ++i) {
        int32_t n = rffi_call_sync_len(rt, 2u, req, 96u, resp, 128u);
        sink += load_u64_le(resp + 64) + static_cast<uint64_t>(n);
    }

    constexpr int ITERS = 2000000;
    auto t0 = Clock::now();
    uint64_t chk1 = 0;
    for (int i = 0; i < ITERS; ++i) {
        int32_t n = rffi_call_sync_len(rt, 2u, req, 96u, resp, 128u);
        chk1 += load_u64_le(resp + 64) + static_cast<uint64_t>(n);
    }
    double rffi_ns = ns_since(t0) / ITERS;

    // Batch 64
    constexpr uint32_t B = 64;
    std::vector<uint8_t> b_req(B * 96), b_resp(B * 80);
    std::vector<rffi_batch_item_t> items(B);
    for (uint32_t j = 0; j < B; ++j) {
        std::memcpy(b_req.data() + j * 96, req, 96);
        items[j] = rffi_batch_item_t{2u, j * 96, 96u, 0u, 0u, 0u};
    }
    constexpr int B_ITERS = 100000;
    t0 = Clock::now();
    uint64_t chk2 = 0;
    for (int i = 0; i < B_ITERS; ++i) {
        rffi_batch_call(rt, items.data(), B, b_req.data(), static_cast<uint32_t>(b_req.size()),
                        b_resp.data(), static_cast<uint32_t>(b_resp.size()));
        chk2 += load_u64_le(b_resp.data() + items[0].resp_off + 64);
    }
    double batch_ns = ns_since(t0) / (static_cast<double>(B_ITERS) * B);

    // Legacy RuntimeKernel style: std::map<pair<string,string>, std::function<string(string_view)>> + JSON string
    std::map<std::pair<std::string, std::string>, std::function<std::string(std::string_view)>> legacy;
    legacy[{"math", "reduce"}] = [](std::string_view s) -> std::string {
        int64_t vals[4] = {0, 0, 0, 0};
        int idx = 0;
        const char* p = s.data();
        const char* end = p + s.size();
        while (p < end && idx < 4) {
            if (*p == ':') {
                ++p;
                char* nxt = nullptr;
                vals[idx++] = std::strtoll(p, &nxt, 10);
                p = nxt ? nxt : end;
            } else {
                ++p;
            }
        }
        return "{\"sum\":" + std::to_string(vals[0] + vals[1] + vals[2] + vals[3]) + "}";
    };

    constexpr int L_ITERS = 300000;
    t0 = Clock::now();
    uint64_t chk3 = 0;
    for (int i = 0; i < L_ITERS; ++i) {
        std::string req_json = "{\"a\":10,\"b\":20,\"c\":30,\"d\":40}";
        auto it = legacy.find({std::string("math"), std::string("reduce")});
        std::string out = it->second(req_json);
        chk3 += static_cast<uint64_t>(out.size());
    }
    double legacy_ns = ns_since(t0) / L_ITERS;

    std::printf("CPP_TIER1 rffi_sync_ns=%.2f rffi_batch64_ns=%.2f legacy_map_json_ns=%.2f speedup=%.1fx chk=%llu:%llu:%llu:%llu\n",
                rffi_ns, batch_ns, legacy_ns, legacy_ns / rffi_ns,
                static_cast<unsigned long long>(chk1), static_cast<unsigned long long>(chk2),
                static_cast<unsigned long long>(chk3), static_cast<unsigned long long>(sink));
    rffi_runtime_close(rt);
}

/* ============================================================================
 * TIER 2: Cross-Process (fork) IPC Payload Sweep: 64 B -> 1 MB
 *   Compare: RffiShmRing (zero-copy) vs UDS Binary Copy vs UDS JSON-lines vs Loopback HTTP/JSON
 * ============================================================================ */
static double bench_shm_fork_size(uint32_t sz, int iters) {
    const std::string name = "rffi_bench_shm_" + std::to_string(sz) + "_" + std::to_string(::getpid());
    const uint32_t arena = std::max(8u * 1024u * 1024u, sz * 8u);
    rffi_shm_channel_t* ch = rffi_shm_create(name.c_str(), 256u, arena);
    pid_t pid = ::fork();
    if (pid == 0) {
        uint64_t rt = rffi_runtime_create();
        rffi_register_builtin_ops(rt);
        rffi_shm_channel_t* c = rffi_shm_attach(name.c_str());
        int total = iters + 200;
        for (int served = 0; served < total; ) {
            if (rffi_shm_serve_once(c, rt, 8192u, 2000u) > 0) ++served;
        }
        rffi_shm_close(c, 0);
        rffi_runtime_close(rt);
        _exit(0);
    }

    std::vector<uint8_t> req(sz), resp(sz);
    std::vector<uint8_t> body(sz - 64u, 0x5Au);
    write_minimal_struct_block(req.data(), sz, 0x777ull, body.data(), static_cast<uint32_t>(body.size()));

    for (int i = 0; i < 200; ++i) {
        rffi_shm_call(ch, 1u, req.data(), sz, resp.data(), sz, 8192u);
    }
    auto t0 = Clock::now();
    uint64_t chk = 0;
    for (int i = 0; i < iters; ++i) {
        int32_t n = rffi_shm_call(ch, 1u, req.data(), sz, resp.data(), sz, 8192u);
        chk += static_cast<uint64_t>(n) + resp[64];
    }
    double us = (ns_since(t0) / iters) / 1000.0;
    int st = 0;
    ::waitpid(pid, &st, 0);
    rffi_shm_close(ch, 1);
    if (chk == 0) std::fprintf(stderr, "unexpected 0 chk\n");
    return us;
}

static double bench_uds_fork_size(uint32_t sz, int iters, bool json_mode) {
    int sv[2];
    if (::socketpair(AF_UNIX, SOCK_STREAM, 0, sv) != 0) return -1.0;

    pid_t pid = ::fork();
    if (pid == 0) {
        ::close(sv[0]);
        int total = iters + 100;
        std::vector<uint8_t> buf(sz * 2 + 1024);
        for (int i = 0; i < total; ++i) {
            uint32_t len = 0;
            if (!read_all(sv[1], reinterpret_cast<uint8_t*>(&len), 4)) break;
            if (!read_all(sv[1], buf.data(), len)) break;
            if (json_mode) {
                /* Simulate JSON scan + wrap (hex/base64-free ASCII JSON string payload) */
                uint32_t out_len = len;
                write_all(sv[1], reinterpret_cast<const uint8_t*>(&out_len), 4);
                write_all(sv[1], buf.data(), out_len);
            } else {
                write_all(sv[1], reinterpret_cast<const uint8_t*>(&len), 4);
                write_all(sv[1], buf.data(), len);
            }
        }
        ::close(sv[1]);
        _exit(0);
    }
    ::close(sv[1]);

    std::vector<uint8_t> req(sz, 'A');
    std::vector<uint8_t> resp(sz * 2 + 1024);
    std::string json_prefix = "{\"op\":\"echo\",\"data\":\"";
    std::string json_suffix = "\"}\n";
    if (json_mode) {
        // Approximate JSON expansion (typical ~1.5x overhead + framing + scan)
        size_t jlen = sz + json_prefix.size() + json_suffix.size();
        req.resize(jlen);
        std::memcpy(req.data(), json_prefix.data(), json_prefix.size());
        std::memset(req.data() + json_prefix.size(), 'a', sz);
        std::memcpy(req.data() + json_prefix.size() + sz, json_suffix.data(), json_suffix.size());
    }
    const uint32_t send_len = static_cast<uint32_t>(req.size());

    auto roundtrip = [&]() -> uint32_t {
        write_all(sv[0], reinterpret_cast<const uint8_t*>(&send_len), 4);
        write_all(sv[0], req.data(), send_len);
        uint32_t rlen = 0;
        read_all(sv[0], reinterpret_cast<uint8_t*>(&rlen), 4);
        read_all(sv[0], resp.data(), rlen);
        if (json_mode) {
            // Count quotes/colons to simulate minimal JSON validation scan
            volatile uint32_t quotes = 0;
            for (uint32_t k = 0; k < rlen; ++k) if (resp[k] == '"') quotes = quotes + 1;
            return rlen + quotes;
        }
        return rlen;
    };

    for (int i = 0; i < 100; ++i) roundtrip();
    auto t0 = Clock::now();
    uint64_t chk = 0;
    for (int i = 0; i < iters; ++i) chk += roundtrip();
    double us = (ns_since(t0) / iters) / 1000.0;

    ::close(sv[0]);
    int st = 0;
    ::waitpid(pid, &st, 0);
    if (chk == 0) std::fprintf(stderr, "unexpected 0\n");
    return us;
}

static double bench_http_loopback_size(uint32_t sz, int iters) {
    int lfd = ::socket(AF_INET, SOCK_STREAM, 0);
    int one = 1;
    ::setsockopt(lfd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    struct sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;
    ::bind(lfd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr));
    ::listen(lfd, 8);
    socklen_t alen = sizeof(addr);
    ::getsockname(lfd, reinterpret_cast<struct sockaddr*>(&addr), &alen);
    uint16_t port = ntohs(addr.sin_port);

    std::string body_str(sz, 'x');
    std::string req_http =
        "POST /echo HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: " +
        std::to_string(sz + 14) + "\r\nConnection: keep-alive\r\n\r\n{\"payload\":\"" + body_str + "\"}";
    std::string resp_http =
        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " +
        std::to_string(sz + 14) + "\r\nConnection: keep-alive\r\n\r\n{\"payload\":\"" + body_str + "\"}";

    pid_t pid = ::fork();
    if (pid == 0) {
        int cfd = ::accept(lfd, nullptr, nullptr);
        ::setsockopt(cfd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
        std::vector<uint8_t> rbuf(req_http.size());
        int total = iters + 50;
        for (int i = 0; i < total; ++i) {
            if (!read_all(cfd, rbuf.data(), req_http.size())) break;
            if (!write_all(cfd, reinterpret_cast<const uint8_t*>(resp_http.data()), resp_http.size())) break;
        }
        ::close(cfd);
        ::close(lfd);
        _exit(0);
    }
    ::close(lfd);

    int cfd = ::socket(AF_INET, SOCK_STREAM, 0);
    ::setsockopt(cfd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    addr.sin_port = htons(port);
    ::connect(cfd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr));

    std::vector<uint8_t> rbuf(resp_http.size());
    for (int i = 0; i < 50; ++i) {
        write_all(cfd, reinterpret_cast<const uint8_t*>(req_http.data()), req_http.size());
        read_all(cfd, rbuf.data(), resp_http.size());
    }
    auto t0 = Clock::now();
    uint64_t chk = 0;
    for (int i = 0; i < iters; ++i) {
        write_all(cfd, reinterpret_cast<const uint8_t*>(req_http.data()), req_http.size());
        read_all(cfd, rbuf.data(), resp_http.size());
        chk += rbuf[resp_http.size() - 1];
    }
    double us = (ns_since(t0) / iters) / 1000.0;
    ::close(cfd);
    int st = 0;
    ::waitpid(pid, &st, 0);
    if (chk == 0) std::fprintf(stderr, "unexpected 0\n");
    return us;
}

static double bench_shm_zerocopy_loan_size(uint32_t sz, int iters) {
    const std::string name = "rffi_bench_zc_" + std::to_string(sz) + "_" + std::to_string(::getpid());
    const uint32_t arena = std::max(8u * 1024u * 1024u, sz * 8u);
    rffi_shm_channel_t* ch = rffi_shm_create(name.c_str(), 256u, arena);
    pid_t pid = ::fork();
    if (pid == 0) {
        uint64_t rt = rffi_runtime_create();
        rffi_register_builtin_ops(rt);
        rffi_shm_channel_t* c = rffi_shm_attach(name.c_str());
        int total = iters + 200;
        for (int served = 0; served < total; ) {
            if (rffi_shm_serve_once(c, rt, 8192u, 2000u) > 0) ++served;
        }
        rffi_shm_close(c, 0);
        rffi_runtime_close(rt);
        _exit(0);
    }

    std::vector<uint8_t> body(sz - 64u, 0x5Au);
    auto invoke = [&]() {
        uint64_t token = 0;
        uint8_t* ptr = rffi_shm_loan_req(ch, sz, &token);
        if (!ptr) std::abort();
        write_minimal_struct_block(ptr, sz, 0x777ull, body.data(), static_cast<uint32_t>(body.size()));
        const uint8_t* response = nullptr;
        uint32_t count = 0;
        auto n = rffi_shm_submit_borrow(ch, 5u, token, sz, &response, &count, 8192u);
        if (n != 72 || count != 72) std::abort();
        auto sum = static_cast<uint64_t>(n) + load_u64_le(response + 64);
        if (rffi_shm_release(ch, token)) std::abort();
        return sum;
    };
    for (int i = 0; i < 200; ++i) invoke();
    auto t0 = Clock::now();
    uint64_t chk = 0;
    for (int i = 0; i < iters; ++i) chk += invoke();
    double us = (ns_since(t0) / iters) / 1000.0;
    int st = 0;
    ::waitpid(pid, &st, 0);
    rffi_shm_close(ch, 1);
    if (chk == 0) std::fprintf(stderr, "unexpected 0 chk\n");
    return us;
}

static void bench_tier2_ipc_sweep() {
    const uint32_t sizes[6] = {64u, 512u, 4096u, 65536u, 262144u, 1048576u};
    const int iters[6]      = {20000, 20000, 10000, 3000, 1500, 600};
    for (int i = 0; i < 6; ++i) {
        double shm_copy_us = bench_shm_fork_size(sizes[i], iters[i]);
        double shm_zc_us = bench_shm_zerocopy_loan_size(sizes[i], iters[i]);
        double uds_bin_us = bench_uds_fork_size(sizes[i], iters[i], false);
        double uds_json_us = bench_uds_fork_size(sizes[i], iters[i], true);
        double http_us = bench_http_loopback_size(sizes[i], std::min(iters[i], 3000));
        std::printf("TIER2_IPC size=%u shm_zc_us=%.2f shm_copy_us=%.2f uds_bin_us=%.2f uds_json_us=%.2f http_json_us=%.2f zc_vs_uds_json=%.1fx zc_vs_http=%.1fx\n",
                    sizes[i], shm_zc_us, shm_copy_us, uds_bin_us, uds_json_us, http_us,
                    uds_json_us / shm_zc_us, http_us / shm_zc_us);
    }
}

/* ============================================================================
 * TIER 3: Cross-Machine Binary RFFI/1 TCP + Promise Pipelining (LAN & Simulated WAN)
 * ============================================================================ */
static void bench_tier3_net_and_pipelining() {
    uint64_t rt = rffi_runtime_create();
    rffi_register_builtin_ops(rt);
    uint16_t port = 0;
    rffi_net_server_t* srv = rffi_net_server_start(0, rt, &port);
    rffi_net_client_t* cli = rffi_net_client_connect("127.0.0.1", port);

    // 1. Loopback unary 96 B RSTR block vs 5-hop sequential vs 5-hop Promise Pipelining
    uint8_t req[96], resp[128], p[32]{};
    store_u64_le(p, 10); store_u64_le(p + 8, 20); store_u64_le(p + 16, 30); store_u64_le(p + 24, 40);
    write_minimal_struct_block(req, 96, 1ull, p, 32);

    for (int i = 0; i < 500; ++i) rffi_net_call(cli, 2u, req, 96, resp, 128);
    constexpr int U_ITERS = 15000;
    auto t0 = Clock::now();
    uint64_t chk = 0;
    for (int i = 0; i < U_ITERS; ++i) {
        int32_t n = rffi_net_call(cli, 2u, req, 96, resp, 128);
        chk += load_u64_le(resp + 64) + static_cast<uint64_t>(n);
    }
    double tcp_unary_us = (ns_since(t0) / U_ITERS) / 1000.0;

    // 5-hop chain on loopback (0 ms WAN delay)
    const uint32_t ops[5] = {10u, 11u, 12u, 13u, 14u};
    uint8_t cur[8], nxt[8];
    constexpr int C_ITERS = 5000;
    t0 = Clock::now();
    uint64_t seq_chk = 0;
    for (int i = 0; i < C_ITERS; ++i) {
        store_u64_le(cur, static_cast<uint64_t>(i + 1));
        for (int h = 0; h < 5; ++h) {
            rffi_net_call(cli, ops[h], cur, 8, nxt, 8);
            std::memcpy(cur, nxt, 8);
        }
        seq_chk ^= load_u64_le(cur);
    }
    double seq_lan_us = (ns_since(t0) / C_ITERS) / 1000.0;

    t0 = Clock::now();
    uint64_t pipe_chk = 0;
    for (int i = 0; i < C_ITERS; ++i) {
        store_u64_le(cur, static_cast<uint64_t>(i + 1));
        rffi_net_call_pipeline(cli, ops, 5u, cur, 8, nxt, 8);
        pipe_chk ^= load_u64_le(nxt);
    }
    double pipe_lan_us = (ns_since(t0) / C_ITERS) / 1000.0;
    if (seq_chk != pipe_chk) {
        std::fprintf(stderr, "PIPELINE CHECKSUM MISMATCH!\n");
        std::exit(1);
    }

    // 2. Real WAN RTT simulation proxy (injects exact half-RTT on forward & return socket link!)
    auto run_wan_rtt = [&](int rtt_ms) {
        // TCP proxy thread introducing rtt_ms/2 delay per flight
        int lfd = ::socket(AF_INET, SOCK_STREAM, 0);
        int one = 1;
        ::setsockopt(lfd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
        struct sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        addr.sin_port = 0;
        ::bind(lfd, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr));
        ::listen(lfd, 8);
        socklen_t alen = sizeof(addr);
        ::getsockname(lfd, reinterpret_cast<struct sockaddr*>(&addr), &alen);
        uint16_t proxy_port = ntohs(addr.sin_port);

        std::atomic<bool> stop_proxy{false};
        std::thread proxy([&, lfd, port, rtt_ms]() {
            int cfd = ::accept(lfd, nullptr, nullptr);
            if (cfd < 0) { ::close(lfd); return; }
            ::setsockopt(cfd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
            int sfd = ::socket(AF_INET, SOCK_STREAM, 0);
            ::setsockopt(sfd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
            struct sockaddr_in sa{};
            sa.sin_family = AF_INET;
            sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
            sa.sin_port = htons(port);
            ::connect(sfd, reinterpret_cast<struct sockaddr*>(&sa), sizeof(sa));

            auto relay = [rtt_ms](int from, int to) {
                uint8_t buf[4096];
                while (true) {
                    ssize_t n = ::recv(from, buf, sizeof(buf), 0);
                    if (n <= 0) break;
                    std::this_thread::sleep_for(std::chrono::milliseconds(rtt_ms / 2));
                    if (!write_all(to, buf, static_cast<size_t>(n))) break;
                }
                ::shutdown(to, SHUT_WR);
            };
            std::thread t_c2s(relay, cfd, sfd);
            std::thread t_s2c(relay, sfd, cfd);
            t_c2s.join();
            t_s2c.join();
            ::close(cfd);
            ::close(sfd);
            ::close(lfd);
        });

        rffi_net_client_t* wcli = rffi_net_client_connect("127.0.0.1", proxy_port);
        constexpr int W_ITERS = 5;
        auto wt0 = Clock::now();
        uint64_t w_seq_chk = 0;
        for (int i = 0; i < W_ITERS; ++i) {
            store_u64_le(cur, static_cast<uint64_t>(i + 100));
            for (int h = 0; h < 5; ++h) {
                rffi_net_call(wcli, ops[h], cur, 8, nxt, 8);
                std::memcpy(cur, nxt, 8);
            }
            w_seq_chk ^= load_u64_le(cur);
        }
        double seq_wan_ms = (ns_since(wt0) / W_ITERS) / 1e6;

        wt0 = Clock::now();
        uint64_t w_pipe_chk = 0;
        for (int i = 0; i < W_ITERS; ++i) {
            store_u64_le(cur, static_cast<uint64_t>(i + 100));
            rffi_net_call_pipeline(wcli, ops, 5u, cur, 8, nxt, 8);
            w_pipe_chk ^= load_u64_le(nxt);
        }
        double pipe_wan_ms = (ns_since(wt0) / W_ITERS) / 1e6;
        if (w_seq_chk != w_pipe_chk) std::exit(2);

        rffi_net_client_close(wcli);
        proxy.join();
        std::printf("TIER3_WAN rtt_ms=%d seq_5hop_ms=%.2f pipe_5hop_ms=%.2f speedup=%.2fx\n",
                    rtt_ms, seq_wan_ms, pipe_wan_ms, seq_wan_ms / pipe_wan_ms);
    };

    std::printf("TIER3_LAN unary_96b_us=%.2f seq_5hop_us=%.2f pipe_5hop_us=%.2f lan_pipe_speedup=%.2fx chk=%llu:%llu\n",
                tcp_unary_us, seq_lan_us, pipe_lan_us, seq_lan_us / pipe_lan_us,
                static_cast<unsigned long long>(chk), static_cast<unsigned long long>(pipe_chk));
    run_wan_rtt(20);
    run_wan_rtt(40);

    rffi_net_client_close(cli);
    rffi_net_server_stop(srv);
    rffi_runtime_close(rt);
}

int main() {
    bench_tier1_cpp();
    bench_tier2_ipc_sweep();
    bench_tier3_net_and_pipelining();
    return 0;
}
