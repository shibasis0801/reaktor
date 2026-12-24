#include <reaktor/ffi/RffiAbi.h>
#include "rffi/RffiNetTransport.hpp"
#include "rffi/RffiShmRing.hpp"
#include "rffi/RffiStructVerify.hpp"

#include <algorithm>
#include <arpa/inet.h>
#include <atomic>
#include <cassert>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <string>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <thread>
#include <unistd.h>
#include <vector>

using namespace reaktor::ffi;
using namespace std::chrono_literals;

static void test_tier1_registry_and_drain() {
    const uint64_t rt = rffi_runtime_create();
    assert(rt != 0);
    assert(rffi_register_builtin_ops(rt) == RFFI_OK);

    /* Verified reaktor-struct Rev 4 block test (op 2: sum int64 lanes) */
    uint8_t payload[32];
    store_u64_le(payload + 0, 10);
    store_u64_le(payload + 8, 20);
    store_u64_le(payload + 16, 30);
    store_u64_le(payload + 24, 40);

    uint8_t req[128];
    const uint32_t req_len = write_minimal_struct_block(req, sizeof(req), 0x123456789ABCDEF0ull, payload, sizeof(payload));
    assert(req_len == 96u);
    assert(rffi_verify_struct_block(req, req_len) == RFFI_OK);

    uint8_t resp[128];
    uint32_t resp_len = 0;
    assert(rffi_call_sync(rt, 2u, req, req_len, resp, sizeof(resp), &resp_len) == RFFI_OK);
    assert(resp_len == 72u);
    assert(rffi_verify_struct_block(resp, resp_len) == RFFI_OK);
    assert(load_u64_le(resp + 64) == 100ull);

    /* Malformed block must be rejected with RFFI_ERR_BAD_STRUCT_BLOCK */
    uint8_t bad[64]{};
    assert(rffi_call_sync(rt, 2u, bad, sizeof(bad), resp, sizeof(resp), &resp_len) == RFFI_ERR_BAD_STRUCT_BLOCK);

    /* Batched call test (64 items in 1 crossing) */
    constexpr uint32_t N = 64;
    std::vector<uint8_t> req_slab(N * 96u);
    std::vector<uint8_t> resp_slab(N * 80u);
    std::vector<rffi_batch_item_t> items(N);
    for (uint32_t i = 0; i < N; ++i) {
        uint8_t p[8];
        store_u64_le(p, i + 1);
        const uint32_t len = write_minimal_struct_block(req_slab.data() + i * 96u, 96u, 1ull, p, 8u);
        items[i] = rffi_batch_item_t{2u, i * 96u, len, 0u, 0u, 0u};
    }
    assert(rffi_batch_call(rt, items.data(), N, req_slab.data(), static_cast<uint32_t>(req_slab.size()),
                           resp_slab.data(), static_cast<uint32_t>(resp_slab.size())) == RFFI_OK);
    uint64_t total_sum = 0;
    for (uint32_t i = 0; i < N; ++i) {
        assert(items[i].status == RFFI_OK);
        assert((items[i].resp_off & 7u) == 0u);
        assert(items[i].resp_len == 72u);
        total_sum += load_u64_le(resp_slab.data() + items[i].resp_off + 64u);
    }
    assert(total_sum == (N * (N + 1ull)) / 2ull);

    /* Generational close + stale handle rejection */
    assert(rffi_runtime_close(rt) == RFFI_OK);
    assert(rffi_call_sync(rt, 2u, req, req_len, resp, sizeof(resp), &resp_len) == RFFI_ERR_CLOSED);
    std::printf("[PASS] Tier-1 registry, struct verify, batch_call, generational drain\n");
}

static uint32_t empty_response(void*, rffi_slice_t, rffi_out_buf_t* response) {
    response->len = 0;
    return RFFI_OK;
}

static uint32_t nested_dispatch(void* context, rffi_slice_t, rffi_out_buf_t*) {
    const auto runtime = *static_cast<const uint64_t*>(context);
    return rffi_call_sync(runtime, 71u, nullptr, 0, nullptr, 0, nullptr);
}

static void test_leaf_guard_and_slot_reuse() {
    uint64_t runtime = rffi_runtime_create();
    assert(runtime != 0);
    assert(rffi_register_handler(runtime, 71u, empty_response, nullptr) == RFFI_OK);
    assert(rffi_register_handler_flags(runtime, 72u, nested_dispatch, &runtime, RFFI_OP_LEAF) == RFFI_ERR_REJECTED);
    assert(rffi_register_handler(runtime, 72u, nested_dispatch, &runtime) == RFFI_OK);
    assert(rffi_call_leaf_sync_len(runtime, 71u, nullptr, 0, nullptr, 0) == RFFI_LEAF_UNAVAILABLE);
    assert(rffi_call_leaf_sync_len(runtime, 72u, nullptr, 0, nullptr, 0) == RFFI_LEAF_UNAVAILABLE);
    assert(rffi_call_sync_len(runtime, 72u, nullptr, 0, nullptr, 0) == 0);
    assert(rffi_register_handler(runtime, 72u, empty_response, nullptr) == RFFI_OK);
    assert(rffi_call_leaf_sync_len(runtime, 72u, nullptr, 0, nullptr, 0) == RFFI_LEAF_UNAVAILABLE);
    assert(rffi_runtime_close(runtime) == RFFI_OK);

    const uint64_t replacement = rffi_runtime_create();
    assert(replacement != runtime && uint32_t(replacement) == uint32_t(runtime));
    assert(rffi_register_handler(runtime, 71u, empty_response, nullptr) == RFFI_ERR_CLOSED);
    assert(rffi_call_sync_len(replacement, 71u, nullptr, 0, nullptr, 0) == -int32_t(RFFI_ERR_UNKNOWN_OP));
    assert(rffi_runtime_close(replacement) == RFFI_OK);
}

struct StalledCallback {
    void run() {
        std::unique_lock lock(mu);
        ++entered;
        changed.notify_all();
        changed.wait(lock, [&] { return released; });
    }

    void await_entered(size_t count) {
        std::unique_lock lock(mu);
        assert(changed.wait_for(lock, 2s, [&] { return entered == count; }));
    }

    void release() {
        std::lock_guard lock(mu);
        released = true;
        changed.notify_all();
    }

    std::mutex mu;
    std::condition_variable changed;
    size_t entered = 0;
    bool released = false;
};

static uint32_t stall_unary(void* ctx, rffi_slice_t, rffi_out_buf_t* response) {
    static_cast<StalledCallback*>(ctx)->run();
    response->len = 0;
    return RFFI_OK;
}

static void test_close_deadline() {
    const auto runtime = rffi_runtime_create();
    StalledCallback callback;
    assert(rffi_register_handler(runtime, 50, stall_unary, &callback) == RFFI_OK);
    std::thread caller([&] { assert(rffi_call_sync_len(runtime, 50, nullptr, 0, nullptr, 0) == 0); });
    callback.await_entered(1);
    const auto start = std::chrono::steady_clock::now();
    assert(rffi_runtime_close(runtime) == RFFI_ERR_TIMEOUT);
    assert(std::chrono::steady_clock::now() - start < 2s);
    assert(rffi_register_handler(runtime, 50, empty_response, nullptr) == RFFI_ERR_CLOSED);
    assert(rffi_call_sync_len(runtime, 50, nullptr, 0, nullptr, 0) == -int32_t(RFFI_ERR_CLOSED));
    const auto other = rffi_runtime_create();
    assert(other != 0 && uint32_t(other) != uint32_t(runtime));

    callback.release();
    caller.join();
    assert(rffi_runtime_close(runtime) == RFFI_OK);
    const auto replacement = rffi_runtime_create();
    assert(replacement != runtime && uint32_t(replacement) == uint32_t(runtime));
    assert(rffi_runtime_close(runtime) == RFFI_ERR_CLOSED);
    assert(rffi_runtime_close(replacement) == RFFI_OK);
    assert(rffi_runtime_close(other) == RFFI_OK);
    std::puts("[PASS] Runtime close deadline fences stalled callbacks and permits safe retry");
}

static void test_tier2_shm_multiprocess() {
    const std::string unique = "rffi_test_mp_" + std::to_string(::getpid());
    const char* name = unique.c_str();
    rffi_shm_channel_t* srv_ch = rffi_shm_create(name, 256u, 8u * 1024u * 1024u);
    assert(srv_ch != nullptr);

    pid_t pid = ::fork();
    assert(pid >= 0);
    if (pid == 0) {
        /* Child process: attach to SHM, serve 5 requests including 1 MB zero-copy payload */
        uint64_t rt = rffi_runtime_create();
        rffi_register_builtin_ops(rt);
        rffi_shm_channel_t* ch = rffi_shm_attach(name);
        assert(ch != nullptr);
        for (int served = 0; served < 5; ) {
            int32_t r = rffi_shm_serve_once(ch, rt, 2048u, 5000u);
            if (r > 0) ++served;
        }
        rffi_shm_close(ch, 0);
        rffi_runtime_close(rt);
        _exit(0);
    }

    /* Parent process: send 64 B, 4 KB, 64 KB, 256 KB, and 1 MB verified RSTR blocks across process boundary */
    const uint32_t sizes[5] = {64u, 4096u, 65536u, 262144u, 1048576u};
    for (int i = 0; i < 5; ++i) {
        const uint32_t sz = sizes[i];
        std::vector<uint8_t> req(sz), resp(sz);
        std::vector<uint8_t> body(sz - 64u);
        for (size_t j = 0; j < body.size(); ++j) body[j] = static_cast<uint8_t>((j + i * 13) & 0xFF);
        const uint32_t written = write_minimal_struct_block(req.data(), sz, 0xCAFEull, body.data(), static_cast<uint32_t>(body.size()));
        assert(written == sz);

        const int32_t n = rffi_shm_call(srv_ch, 1u, req.data(), sz, resp.data(), sz, 4096u);
        assert(n == static_cast<int32_t>(sz));
        assert(std::memcmp(req.data(), resp.data(), sz) == 0);
    }

    int st = 0;
    ::waitpid(pid, &st, 0);
    assert(WIFEXITED(st) && WEXITSTATUS(st) == 0);
    rffi_shm_close(srv_ch, 1);
    std::printf("[PASS] Tier-2 cross-process (fork) zero-copy SHM IPC (64 B .. 1 MB)\n");
}

struct MappedRange {
    const uint8_t* base;
    size_t size;
    std::atomic<bool> inside{true};
};

static uint32_t echo_recording_address(void* ctx, rffi_slice_t req, rffi_out_buf_t* out) {
    auto* range = static_cast<MappedRange*>(ctx);
    range->inside.store(req.data >= range->base && req.data < range->base + range->size);
    const uint32_t n = std::min(req.len, out->cap);
    if (n) std::memcpy(out->data, req.data, n);
    out->len = n;
    return RFFI_OK;
}

static void test_tier2_shm_hardening() {
    const std::string name = "rffi_hard_" + std::to_string(::getpid());
    const std::string path = "/tmp/rffi_shm_" + name + ".bin";
    rffi_shm_channel_t* client = rffi_shm_create(name.c_str(), 16u, 1u << 20);
    assert(client != nullptr);
    struct stat st{};
    assert(::stat(path.c_str(), &st) == 0 && (st.st_mode & 0777) == 0600);
    assert(rffi_shm_create(name.c_str(), 16u, 1u << 20) == nullptr);

    const std::string link = "/tmp/rffi_link_" + std::to_string(::getpid()) + ".bin";
    assert(::symlink(path.c_str(), link.c_str()) == 0);
    assert(rffi_shm_attach(link.c_str()) == nullptr);
    assert(rffi_shm_create(link.c_str(), 16u, 1u << 20) == nullptr);
    assert(::lstat(link.c_str(), &st) == 0 && S_ISLNK(st.st_mode));
    ::unlink(link.c_str());

    assert(::chmod(path.c_str(), 0640) == 0);
    assert(rffi_shm_attach(name.c_str()) == nullptr);
    assert(::chmod(path.c_str(), 0600) == 0);

    uint8_t req[64], resp[64];
    for (int i = 0; i < 64; ++i) req[i] = static_cast<uint8_t>(i * 3);
    rffi_shm_set_timeout_ms(client, 20u);
    const auto started = std::chrono::steady_clock::now();
    for (uint32_t i = 0; i < 16u; ++i) {
        assert(rffi_shm_call(client, 77u, req, 64u, resp, 64u, 16u) == -int32_t(RFFI_ERR_TIMEOUT));
    }
    assert(rffi_shm_call(client, 77u, req, 64u, resp, 64u, 16u) == -int32_t(RFFI_ERR_DEADLINE_PRE_SEND));
    assert(std::chrono::steady_clock::now() - started < std::chrono::seconds(10));

    rffi_shm_channel_t* server = rffi_shm_attach(name.c_str());
    assert(server != nullptr);
    const auto* mapped = reinterpret_cast<const ShmChannel*>(server);
    MappedRange range{mapped->base, mapped->mapped_size};
    const uint64_t rt = rffi_runtime_create();
    assert(rffi_register_handler(rt, 77u, echo_recording_address, &range) == RFFI_OK);
    std::atomic<bool> stop{false};
    std::thread serving([&] {
        while (!stop.load()) rffi_shm_serve_once(server, rt, 64u, 1000u);
    });
    rffi_shm_set_timeout_ms(client, 10000u);
    std::memset(resp, 0, sizeof resp);
    const int32_t answered = rffi_shm_call(client, 77u, req, 64u, resp, 64u, 64u);
    stop.store(true);
    serving.join();
    assert(answered == 64);
    assert(std::memcmp(req, resp, 64) == 0);
    assert(!range.inside.load());

    rffi_shm_close(server, 0);
    rffi_runtime_close(rt);
    rffi_shm_close(client, 1);
    assert(::stat(path.c_str(), &st) != 0);
    std::printf("[PASS] Tier-2 SHM: exclusive 0600 create, no-follow owner-checked attach, clean timeouts, "
                "abandoned answers skipped, private request copy\n");
}

static void test_tier3_net_and_pipelining() {
    const uint64_t rt = rffi_runtime_create();
    assert(rffi_register_builtin_ops(rt) == RFFI_OK);

    uint16_t port = 0;
    rffi_net_server_t* srv = rffi_net_server_start(0, rt, &port);
    assert(srv != nullptr && port > 0);

    rffi_net_client_t* cli = rffi_net_client_connect("127.0.0.1", port);
    assert(cli != nullptr);

    /* Sequential 5-hop reference */
    const uint32_t ops[5] = {10u, 11u, 12u, 13u, 14u};
    uint8_t cur[8], nxt[8];
    store_u64_le(cur, 42ull);
    for (int i = 0; i < 5; ++i) {
        int32_t n = rffi_net_call(cli, ops[i], cur, 8u, nxt, 8u);
        assert(n == 8);
        std::memcpy(cur, nxt, 8);
    }
    const uint64_t seq_expected = load_u64_le(cur);

    /* 1-RTT Promise Pipelined 5-hop chain */
    uint8_t seed[8], pipe_out[8];
    store_u64_le(seed, 42ull);
    const int32_t pn = rffi_net_call_pipeline(cli, ops, 5u, seed, 8u, pipe_out, 8u);
    assert(pn == 8);
    assert(load_u64_le(pipe_out) == seq_expected);

    /* Broken pipeline short-circuit (unknown op 999 -> op 11 must return RFFI_ERR_PIPELINE_BROKEN) */
    const uint32_t bad_ops[2] = {999u, 11u};
    const int32_t bn = rffi_net_call_pipeline(cli, bad_ops, 2u, seed, 8u, pipe_out, 8u);
    assert(bn == -static_cast<int32_t>(RFFI_ERR_PIPELINE_BROKEN));

    rffi_net_client_close(cli);
    assert(rffi_net_server_stop(srv) == RFFI_OK);
    assert(rffi_runtime_close(rt) == RFFI_OK);
    std::printf("[PASS] Tier-3 multiplexed TCP RFFI/1 + 1-RTT 5-hop Promise Pipelining (val=%llu)\n",
                static_cast<unsigned long long>(seq_expected));
}

static void test_shm_descriptor_transfer() {
    int sockets[2];
    int pipe_fds[2];
    assert(::socketpair(AF_UNIX, SOCK_STREAM, 0, sockets) == 0);
    assert(::pipe(pipe_fds) == 0);
    assert(shm_send_fd_unix(sockets[0], pipe_fds[1]) == 0);
    const int received = shm_recv_fd_unix(sockets[1]);
    assert(received >= 0 && ::fcntl(received, F_GETFD) == FD_CLOEXEC);
    ::close(received);

    char tag = 'R';
    iovec data{&tag, 1};
    alignas(cmsghdr) char control[CMSG_SPACE(2 * sizeof(int))]{};
    msghdr message{};
    message.msg_iov = &data;
    message.msg_iovlen = 1;
    message.msg_control = control;
    message.msg_controllen = sizeof(control);
    auto* header = CMSG_FIRSTHDR(&message);
    header->cmsg_level = SOL_SOCKET;
    header->cmsg_type = SCM_RIGHTS;
    header->cmsg_len = CMSG_LEN(2 * sizeof(int));
    const int duplicate[] = {pipe_fds[1], pipe_fds[1]};
    std::memcpy(CMSG_DATA(header), duplicate, sizeof(duplicate));
    assert(::sendmsg(sockets[0], &message, 0) == 1);
    ::close(pipe_fds[1]);
    assert(shm_recv_fd_unix(sockets[1]) == -1);
    assert(::fcntl(pipe_fds[0], F_SETFL, O_NONBLOCK) == 0);
    assert(::read(pipe_fds[0], &tag, 1) == 0);
    ::close(pipe_fds[0]);
    ::close(sockets[0]);
    ::close(sockets[1]);
    std::puts("[PASS] SHM descriptor transfer is close-on-exec and cleans up rejected ancillary data");
}

class TestTcpSocket {
public:
    explicit TestTcpSocket(uint16_t port) : fd(::socket(AF_INET, SOCK_STREAM, 0)) {
        sockaddr_in address{};
        address.sin_family = AF_INET;
        address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        address.sin_port = htons(port);
        timeval timeout{2, 0};
        assert(fd >= 0);
        assert(::setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) == 0);
        assert(::connect(fd, reinterpret_cast<sockaddr*>(&address), sizeof(address)) == 0);
    }

    TestTcpSocket(const TestTcpSocket&) = delete;
    ~TestTcpSocket() { ::close(fd); }

    void send(uint8_t kind, uint32_t id, uint32_t op, uint32_t len = 0) const {
        const rffi_frame_header_t header{pack_frame_word0(kind, 0), id, op, len};
        assert(::send(fd, &header, sizeof(header), 0) == sizeof(header));
    }

    void receive_challenge() const {
        const auto header = receive();
        assert(frame_kind(header.magic_ver_kind_flags) == RFFI_KIND_HANDSHAKE);
        assert(header.payload_len == 37);
        uint8_t payload[37];
        assert(::recv(fd, payload, sizeof(payload), MSG_WAITALL) == sizeof(payload));
    }

    rffi_frame_header_t receive() const {
        rffi_frame_header_t header{};
        assert(::recv(fd, &header, sizeof(header), MSG_WAITALL) == sizeof(header));
        return header;
    }

    void expect_closed() const {
        uint8_t byte = 0;
        const auto result = ::recv(fd, &byte, 1, 0);
        assert(result == 0 || (result < 0 && errno == ECONNRESET));
    }

    const int fd;
};

static uint32_t counted_echo(void* ctx, rffi_slice_t input, rffi_out_buf_t* output) {
    static_cast<std::atomic<unsigned>*>(ctx)->fetch_add(1);
    output->len = input.len;
    if (input.len > output->cap) return RFFI_ERR_BUFFER_TOO_SMALL;
    if (input.len > 0) std::memcpy(output->data, input.data, input.len);
    return RFFI_OK;
}

static void test_authenticated_bounded_tcp() {
    const auto runtime = rffi_runtime_create();
    std::atomic<unsigned> calls{0};
    assert(rffi_register_handler(runtime, 50, counted_echo, &calls) == RFFI_OK);
    const NetKey key{17};
    const NetKey other_key{31};
    uint16_t port = 0;
    auto* server = rffi_net_server_start_authenticated(0, runtime, &port, key.data(), key.size());
    assert(server);
    {
        const TestTcpSocket unauthenticated(port);
        unauthenticated.receive_challenge();
        unauthenticated.send(RFFI_KIND_ASK, 1, 50);
        unauthenticated.expect_closed();
    }
    {
        const TestTcpSocket malformed(port);
        malformed.receive_challenge();
        malformed.send(RFFI_KIND_HANDSHAKE, 0, 0, UINT32_MAX);
        malformed.expect_closed();
    }
    assert(!rffi_net_client_connect_authenticated("127.0.0.1", port, other_key.data(), other_key.size()));
    assert(calls.load() == 0);
    auto* client = rffi_net_client_connect_authenticated("127.0.0.1", port, key.data(), key.size());
    assert(client);
    std::vector<uint8_t> request(65'553, 0x5a);
    std::vector<uint8_t> answer(request.size());
    assert(rffi_net_call(client, 50, request.data(), request.size(), answer.data(), answer.size()) ==
           static_cast<int32_t>(request.size()));
    assert(request == answer && calls.load() == 1);
    rffi_net_client_close(client);
    {
        const TestTcpSocket oversized(port);
        assert(dial_net_hello(oversized.fd, key));
        oversized.send(RFFI_KIND_ASK, 1, 50, kMaxFramePayloadBytes + 1);
        assert(oversized.receive().op_id_or_status == RFFI_ERR_CONTRACT_DRIFT);
        oversized.expect_closed();
    }
    {
        const TestTcpSocket duplicate_hello(port);
        assert(dial_net_hello(duplicate_hello.fd, key));
        duplicate_hello.send(RFFI_KIND_HANDSHAKE, 0, 0);
        duplicate_hello.expect_closed();
    }
    assert(calls.load() == 1);
    assert(rffi_net_server_stop(server) == RFFI_OK);
    assert(rffi_runtime_close(runtime) == RFFI_OK);
    std::puts("[PASS] TCP authenticates before dispatch and bounds frame allocation");
}

static void test_connection_limit() {
    const auto runtime = rffi_runtime_create();
    uint16_t port = 0;
    auto* server = rffi_net_server_start(0, runtime, &port);
    assert(server);
    std::vector<std::unique_ptr<TestTcpSocket>> sockets;
    for (size_t i = 0; i < kMaxNetConnections; ++i) {
        auto socket = std::make_unique<TestTcpSocket>(port);
        socket->receive_challenge();
        sockets.push_back(std::move(socket));
    }
    const TestTcpSocket refused(port);
    refused.expect_closed();
    assert(rffi_net_server_stop(server) == RFFI_OK);
    for (auto& socket : sockets) socket->expect_closed();
    assert(rffi_runtime_close(runtime) == RFFI_OK);
    std::puts("[PASS] TCP connection limit includes peers stalled in HELLO");
}

static uint32_t stall_stream(void* ctx, rffi_slice_t, rffi_stream_ctx_t*) {
    static_cast<StalledCallback*>(ctx)->run();
    return RFFI_OK;
}

static void test_stream_limit_and_stop_deadline() {
    const auto runtime = rffi_runtime_create();
    StalledCallback callback;
    assert(rffi_register_stream_handler(runtime, 51, RFFI_STREAM_BIDI, stall_stream, &callback) == RFFI_OK);
    uint16_t port = 0;
    auto* server = rffi_net_server_start(0, runtime, &port);
    assert(server);
    const TestTcpSocket socket(port);
    assert(dial_net_hello(socket.fd, *local_net_key()));
    for (uint32_t i = 1; i <= kMaxNetStreams; ++i) socket.send(RFFI_KIND_OPEN, i, 51);
    callback.await_entered(kMaxNetStreams);

    socket.send(RFFI_KIND_CANCEL, 1, 0);
    socket.send(RFFI_KIND_OPEN, kMaxNetStreams + 1, 51);
    const auto refused = socket.receive();
    assert(frame_kind(refused.magic_ver_kind_flags) == RFFI_KIND_END);
    assert(refused.call_id == kMaxNetStreams + 1 && refused.op_id_or_status == RFFI_ERR_BACKPRESSURED);
    socket.send(RFFI_KIND_OPEN, 2, 51);
    socket.expect_closed();

    const auto start = std::chrono::steady_clock::now();
    assert(rffi_net_server_stop(server) == RFFI_ERR_TIMEOUT);
    assert(std::chrono::steady_clock::now() - start < 2s);
    callback.release();
    assert(rffi_net_server_stop(server) == RFFI_OK);
    assert(rffi_runtime_close(runtime) == RFFI_OK);
    std::puts("[PASS] Cancel retains the stream slot, duplicate IDs close the link, and stop times out safely");
}

static void test_stream_input_limit() {
    const auto runtime = rffi_runtime_create();
    StalledCallback callback;
    assert(rffi_register_stream_handler(runtime, 51, RFFI_STREAM_BIDI, stall_stream, &callback) == RFFI_OK);
    uint16_t port = 0;
    auto* server = rffi_net_server_start(0, runtime, &port);
    assert(server);
    const TestTcpSocket socket(port);
    assert(dial_net_hello(socket.fd, *local_net_key()));
    socket.send(RFFI_KIND_OPEN, 1, 51);
    callback.await_entered(1);
    for (size_t i = 0; i <= kMaxStreamQueueItems; ++i) socket.send(RFFI_KIND_ITEM, 1, 0);
    socket.expect_closed();
    callback.release();
    assert(rffi_net_server_stop(server) == RFFI_OK);
    assert(rffi_runtime_close(runtime) == RFFI_OK);
    std::puts("[PASS] TCP stream input queue bounds even zero-byte items");
}

static uint32_t counted_grow_handler(void* ctx, rffi_slice_t input, rffi_out_buf_t* output) {
    static_cast<std::atomic<unsigned>*>(ctx)->fetch_add(1);
    if (!input.data || input.len < 4u) return RFFI_ERR_INVALID_ARG;
    uint32_t target = 0u;
    std::memcpy(&target, input.data, sizeof(target));
    if (target > output->cap && !rffi_out_buf_reserve(output, target)) {
        output->len = target;
        return RFFI_ERR_OUTCOME_UNKNOWN;
    }
    for (uint32_t i = 0; i < target; ++i) {
        output->data[i] = static_cast<uint8_t>((i * 31u + 7u) & 0xFFu);
    }
    output->len = target;
    return RFFI_OK;
}

static uint32_t counted_legacy_overflow(void* ctx, rffi_slice_t input, rffi_out_buf_t* output) {
    static_cast<std::atomic<unsigned>*>(ctx)->fetch_add(1);
    if (!input.data || input.len < 4u) return RFFI_ERR_INVALID_ARG;
    uint32_t target = 0u;
    std::memcpy(&target, input.data, sizeof(target));
    output->len = target;
    if (target > output->cap) return RFFI_ERR_BUFFER_TOO_SMALL;
    std::memset(output->data, 0x3C, target);
    return RFFI_OK;
}

static void test_single_execution_growing_response() {
    const auto runtime = rffi_runtime_create();
    std::atomic<unsigned> grow_calls{0};
    std::atomic<unsigned> legacy_calls{0};
    assert(rffi_register_handler(runtime, 70, counted_grow_handler, &grow_calls) == RFFI_OK);
    assert(rffi_register_handler(runtime, 71, counted_legacy_overflow, &legacy_calls) == RFFI_OK);

    const uint32_t sizes[] = {15u, 16u, 17u, 128u, 262'144u};
    for (uint32_t sz : sizes) {
        grow_calls.store(0);
        uint8_t req[4];
        std::memcpy(req, &sz, sizeof(sz));
        uint8_t* data = nullptr;
        uint32_t out_len = 0u;
        const uint32_t st = rffi_call_sync_grow(runtime, 70, req, 4u, 16u, 512u * 1024u, &data, &out_len);
        assert(st == RFFI_OK && out_len == sz && data != nullptr);
        assert(grow_calls.load() == 1);
        for (uint32_t i = 0; i < sz; ++i) {
            assert(data[i] == static_cast<uint8_t>((i * 31u + 7u) & 0xFFu));
        }
        rffi_free_buf(data);
    }

    // Exceeding max_cap must fail without re-executing the handler.
    {
        grow_calls.store(0);
        const uint32_t too_big = 2048u;
        uint8_t req[4];
        std::memcpy(req, &too_big, sizeof(too_big));
        uint8_t* data = nullptr;
        uint32_t out_len = 0u;
        const uint32_t st = rffi_call_sync_grow(runtime, 70, req, 4u, 16u, 1024u, &data, &out_len);
        assert(st == RFFI_ERR_OUTCOME_UNKNOWN && data == nullptr && grow_calls.load() == 1);
    }

    // Over TCP, a tiny 4-byte request producing a 256 KiB growing response must execute ONCE.
    uint16_t port = 0;
    auto* server = rffi_net_server_start(0, runtime, &port);
    assert(server);
    auto* client = rffi_net_client_connect("127.0.0.1", port);
    assert(client);
    {
        grow_calls.store(0);
        const uint32_t big = 262'144u;
        uint8_t req[4];
        std::memcpy(req, &big, sizeof(big));
        std::vector<uint8_t> resp(big);
        const int32_t n = rffi_net_call(client, 70, req, 4u, resp.data(), static_cast<uint32_t>(resp.size()));
        assert(n == static_cast<int32_t>(big));
        assert(grow_calls.load() == 1);
        assert(resp[0] == 7u && resp[big - 1] == static_cast<uint8_t>(((big - 1) * 31u + 7u) & 0xFFu));
    }
    // A legacy non-growing handler returning ERR_BUFFER_TOO_SMALL must NEVER be re-executed by TCP server.
    {
        legacy_calls.store(0);
        const uint32_t big = 1024u * 1024u;
        uint8_t req[4];
        std::memcpy(req, &big, sizeof(big));
        std::vector<uint8_t> resp(big);
        const int32_t n = rffi_net_call(client, 71, req, 4u, resp.data(), static_cast<uint32_t>(resp.size()));
        assert(n == -static_cast<int32_t>(RFFI_ERR_BUFFER_TOO_SMALL));
        assert(legacy_calls.load() == 1);
    }
    rffi_net_client_close(client);
    assert(rffi_net_server_stop(server) == RFFI_OK);
    assert(rffi_runtime_close(runtime) == RFFI_OK);
    std::puts("[PASS] Single-execution growing responses execute handlers exactly once (in-proc & TCP)");
}

static uint32_t forged_output(void*, rffi_slice_t, rffi_out_buf_t* out) {
    out->len = out->cap = UINT32_MAX;
    return RFFI_OK;
}

static void test_abi_and_retirement() {
    assert(rffi_abi_identity(8) == RFFI_ABI_VERSION);
    assert((rffi_abi_identity(9) & 255) == sizeof(void*));
    assert((rffi_abi_identity(9) >> 24) == sizeof(rffi_batch_item_t));
    assert(rffi_abi_identity(10) == 0);
    uint64_t stale = 0;
    for (int cycle = 0; cycle < 512; ++cycle) {
        const auto rt = rffi_runtime_create();
        assert(rt && rt != stale);
        assert(rffi_register_builtin_ops(rt) == RFFI_OK);
        assert(rffi_register_handler(rt, 80, forged_output, nullptr) == RFFI_OK);
        uint8_t buf[8]{};
        uint32_t size = 42;
        assert(rffi_call_sync(rt, 80, nullptr, 0, buf, 8, &size) == RFFI_ERR_CONTRACT_DRIFT && !size);
        uint8_t* data = nullptr;
        assert(rffi_call_sync_grow(rt, 80, nullptr, 0, 8, 32, &data, &size) == RFFI_ERR_CONTRACT_DRIFT);
        assert(!data && !size);
        assert(rffi_call_sync_grow(rt, 80, nullptr, 0, 8, UINT32_MAX, &data, &size) == RFFI_ERR_INVALID_ARG);
        rffi_batch_item_t item{80, 0, 0, 0, 0, 0};
        assert(rffi_batch_call(rt, &item, 1, nullptr, 0, buf, 8) == RFFI_OK);
        assert(item.status == RFFI_ERR_CONTRACT_DRIFT && !item.resp_len);
        assert(rffi_call_leaf_sync_len(rt, 10, buf, sizeof(buf), buf, sizeof(buf)) == 8);
        assert(rffi_call_leaf_sync_len(rt, 10, buf, UINT32_MAX, buf, sizeof(buf)) == RFFI_LEAF_UNAVAILABLE);
        assert(rffi_runtime_close(rt) == RFFI_OK);
        assert(rffi_call_sync_len(rt, 10, buf, 8, buf, 8) == -int32_t(RFFI_ERR_CLOSED));
        stale = rt;
    }
}

static void test_struct_header_bounds() {
    uint8_t bytes[96]{};
    store_u64_le(bytes, RFFI_RKSTRUCT_MAGIC);
    bytes[10] = 1;
    store_u64_le(bytes + 16, sizeof(bytes));
    store_u32_le(bytes + 40, 1);
    store_u32_le(bytes + 44, 8);
    assert(rffi_verify_struct_block(bytes, sizeof(bytes)) == RFFI_OK);
    for (const auto ref : {0u, 7u, 9u, 64u, UINT32_MAX}) {
        store_u32_le(bytes + 44, ref);
        assert(rffi_verify_struct_block(bytes, sizeof(bytes)) == RFFI_ERR_BAD_STRUCT_BLOCK);
    }
    store_u32_le(bytes + 44, 8);
    bytes[10] = 0;
    assert(rffi_verify_struct_block(bytes, sizeof(bytes)) == RFFI_OK);
    bytes[12] = 4;
    assert(rffi_verify_struct_block(bytes, sizeof(bytes)) == RFFI_ERR_BAD_STRUCT_BLOCK);
    bytes[12] = 0;
    bytes[10] = 2;
    assert(rffi_verify_struct_block(bytes, sizeof(bytes)) == RFFI_ERR_BAD_STRUCT_BLOCK);
    assert(!write_minimal_struct_block(bytes, sizeof(bytes), 0, bytes, UINT32_MAX));
}

static void test_anonymous_descriptor_lifetime() {
    assert(!rffi_shm_attach_fd(-1));
    int fd = 0;
    assert(!rffi_shm_create_fd("rffi-test", UINT32_MAX, 65536, &fd) && fd == -1);
    for (int cycle = 0; cycle < 32; ++cycle) {
        auto* creator = rffi_shm_create_fd("rffi-test", 16, 65536, &fd);
        assert(creator && fd >= 0 && fd == rffi_shm_get_fd(creator));
        int sockets[2];
        assert(::socketpair(AF_UNIX, SOCK_STREAM, 0, sockets) == 0);
        assert(rffi_shm_send_fd(sockets[0], fd) == 0);
        const int received = rffi_shm_recv_fd(sockets[1]);
        assert(received >= 0 && (::fcntl(received, F_GETFD) & FD_CLOEXEC));
        auto* peer = rffi_shm_attach_fd(received);
        assert(peer && rffi_shm_get_fd(peer) != received);
        ::close(received);
        ::close(sockets[0]);
        ::close(sockets[1]);
        size_t n = 0, m = 0;
        auto* a = rffi_shm_base_ptr(creator, &n);
        auto* b = rffi_shm_base_ptr(peer, &m);
        assert(a && b && n == m && n > 0);
        const uint8_t* stale = a;
        uint32_t stale_len = 1;
        assert(rffi_shm_submit_borrow(creator, 1, UINT64_MAX, 1, &stale, &stale_len, 0) ==
               -static_cast<int32_t>(RFFI_ERR_INVALID_ARG));
        assert(!stale && !stale_len);
        assert(rffi_shm_call(creator, 1, a, 1, b, UINT32_MAX, 0) == -static_cast<int32_t>(RFFI_ERR_INVALID_ARG));
        a[n - 1] = static_cast<uint8_t>(cycle + 1);
        rffi_shm_close(creator, 1);
        assert(::fcntl(fd, F_GETFD) == -1 && b[m - 1] == cycle + 1);
        const int peer_fd = rffi_shm_get_fd(peer);
        rffi_shm_close(peer, 1);
        assert(::fcntl(peer_fd, F_GETFD) == -1);
    }
}

static uint32_t terminate_after_admission(void*, rffi_slice_t, rffi_out_buf_t*) {
    ::_exit(42);
}

static void test_shm_owner_recovery() {
    int fd = -1;
    auto* client = rffi_shm_create_fd("recovery", 16, 65536, &fd);
    uint8_t key[16];
    assert(client && !rffi_shm_identity(client, key));
    key[0] ^= 1;
    assert(!rffi_shm_attach_fd_verified(fd, key));
    key[0] ^= 1;
    int ready[2];
    assert(::pipe(ready) == 0);
    const auto pid = ::fork();
    assert(pid >= 0);
    if (pid == 0) {
        ::close(ready[0]);
        auto* peer = rffi_shm_attach_fd_verified(fd, key);
        const auto runtime = rffi_runtime_create();
        if (!peer || rffi_register_handler(runtime, 77, terminate_after_admission, nullptr)) ::_exit(1);
        if (::write(ready[1], key, 1) != 1) ::_exit(2);
        rffi_shm_serve_once(peer, runtime, 0, 2000000);
        ::_exit(3);
    }
    ::close(ready[1]);
    uint8_t value = 0;
    assert(::read(ready[0], &value, 1) == 1);
    ::close(ready[0]);
    assert(rffi_shm_call_timeout(client, 77, &value, 1, &value, 1, 0, 250000000) == -int(RFFI_ERR_TIMEOUT));
    int status = 0;
    assert(::waitpid(pid, &status, 0) == pid && WIFEXITED(status) && WEXITSTATUS(status) == 42);
    auto* replacement = rffi_shm_attach_fd_verified(fd, key);
    assert(replacement);
    const auto runtime = rffi_runtime_create();
    auto* mapped = reinterpret_cast<ShmChannel*>(replacement);
    MappedRange range{mapped->base, mapped->mapped_size};
    assert(!rffi_register_handler(runtime, 77, echo_recording_address, &range));
    assert(rffi_shm_serve_once(replacement, runtime, 0, 0) == 0); // no replay
    assert(rffi_shm_serve_once(client, runtime, 0, 0) == -int(RFFI_ERR_BACKPRESSURED));
    std::thread serving([&] { assert(rffi_shm_serve_once(replacement, runtime, 0, 2000000) == 1); });
    uint8_t response = 0;
    assert(rffi_shm_call_timeout(client, 77, &value, 1, &response, 1, 0, 2000000000) == 1);
    serving.join();
    assert(response == value);
    rffi_shm_close(replacement, 0);
    rffi_shm_close(client, 0);
    rffi_runtime_close(runtime);
}

static void test_shm_generations_and_call_ids() {
    int fd = -1;
    auto* client = rffi_shm_create_fd("generations", 16, 65536, &fd);
    auto* server = rffi_shm_attach_fd(fd);
    assert(client && server);
    const auto rt = rffi_runtime_create();
    auto* mapped = reinterpret_cast<ShmChannel*>(server);
    MappedRange range{mapped->base, mapped->mapped_size};
    assert(!rffi_register_handler(rt, 77, echo_recording_address, &range));
    auto* header = mapped->hdr();
    assert(header->version == 2 && header->ring_req_off == 768);
    header->next_call_id.store(UINT32_MAX);
    assert(rffi_shm_call_timeout(client, 77, nullptr, 0, nullptr, 0, 0, 0) == -int(RFFI_ERR_DEADLINE_PRE_SEND));
    assert(mapped->req_ctrl()->tail.load() == 0);
    uint64_t token = 0, old = 0;
    assert(rffi_shm_loan_req(client, 1, &old));
    assert(!rffi_shm_release(client, old));
    auto* input = rffi_shm_loan_req(client, 1, &token);
    assert(input && token != old && rffi_shm_release(client, old) < 0);
    *input = 73;
    const uint8_t* borrowed = nullptr;
    uint32_t length = 0;
    assert(rffi_shm_submit_borrow(client, 77, old, 1, &borrowed, &length, 0) == -int(RFFI_ERR_INVALID_ARG));
    std::atomic<bool> stop{false};
    std::thread serving([&] { while (!stop.load()) rffi_shm_serve_once(server, rt, 0, 2000); });
    assert(rffi_shm_submit_borrow(client, 77, token, 1, &borrowed, &length, 0) == 1);
    assert(length == 1 && *borrowed == 73 && !mapped->resp_ctrl()->head.load());
    assert(!rffi_shm_loan_req(client, 1, &old));
    assert(!rffi_shm_release(client, token) && rffi_shm_release(client, token) < 0);
    assert(mapped->resp_ctrl()->head.load() == 1);
    std::vector<std::thread> callers;
    for (uint8_t i = 1; i <= 4; ++i) {
        callers.emplace_back([=] {
            for (uint8_t j = 0; j < 24; ++j) {
                const uint8_t request[] = {i, j};
                uint8_t answer[2]{};
                assert(rffi_shm_call_timeout(client, 77, request, 2, answer, 2, 0, 2000000000) == 2);
                assert(std::memcmp(request, answer, 2) == 0);
            }
        });
    }
    for (auto& caller : callers) caller.join();
    stop.store(true);
    serving.join();
    assert(header->next_call_id.load() == 97); // UINT32_MAX, then 1..96
    assert(mapped->req_ctrl()->head.load() == 97);
    rffi_shm_close(client, 0);
    rffi_shm_close(server, 0);
    rffi_runtime_close(rt);
}

int main() {
    test_shm_owner_recovery();
    test_shm_generations_and_call_ids();
    test_anonymous_descriptor_lifetime();
    test_struct_header_bounds();
    test_abi_and_retirement();
    test_tier1_registry_and_drain();
    test_leaf_guard_and_slot_reuse();
    test_close_deadline();
    test_tier2_shm_multiprocess();
    test_tier2_shm_hardening();
    test_shm_descriptor_transfer();
    test_tier3_net_and_pipelining();
    test_authenticated_bounded_tcp();
    test_connection_limit();
    test_stream_limit_and_stop_deadline();
    test_stream_input_limit();
    test_single_execution_growing_response();
    std::printf("ALL RFFI C++23 CORE TESTS PASSED!\n");
    return 0;
}
