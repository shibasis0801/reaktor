#include "RffiNetTransport.hpp"
#include "RffiRegistry.hpp"
#include "RffiStructVerify.hpp"

#include <algorithm>
#include <arpa/inet.h>
#include <cerrno>
#include <condition_variable>
#include <cstring>
#include <deque>
#include <fcntl.h>
#include <functional>
#include <memory>
#include <mutex>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <new>
#include <poll.h>
#include <sys/socket.h>
#include <sys/uio.h>
#include <unistd.h>
#include <unordered_map>

struct rffi_stream_ctx_t {
    int fd = -1;
    uint32_t call_id = 0;
    std::mutex* tx_mu = nullptr;
    std::mutex mu;
    std::condition_variable cv;
    bool credit_flow = false;
    int64_t credits = 0;
    bool byte_credit_flow = false;
    int64_t byte_credits = 0;
    bool cancelled = false;
    bool inbound_eof = false;
    bool answered = false;
    size_t inbound_bytes = 0;
    std::deque<std::vector<uint8_t>> inbound;
};

namespace reaktor::ffi {

static void configure_socket_nosigpipe(int fd) noexcept {
#ifdef SO_NOSIGPIPE
    int one = 1;
    ::setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof(one));
#else
    (void)fd;
#endif
}

static bool read_exact(int fd, uint8_t* dst, size_t len) noexcept {
    size_t got = 0;
    while (got < len) {
        ssize_t n = ::recv(fd, dst + got, len - got, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        got += static_cast<size_t>(n);
    }
    return true;
}

static bool read_payload(int fd, uint32_t len, std::vector<uint8_t>& buffer) {
    if (len > kMaxFramePayloadBytes) return false;
    buffer.clear();
    uint8_t chunk[16 * 1024];
    while (len > 0) {
        const auto bytes = std::min<size_t>(len, sizeof(chunk));
        if (!read_exact(fd, chunk, bytes)) return false;
        buffer.insert(buffer.end(), chunk, chunk + bytes);
        len -= static_cast<uint32_t>(bytes);
    }
    return true;
}

static bool drain_exact(int fd, uint32_t len) noexcept {
    uint8_t sink[4096];
    uint32_t remaining = len;
    while (remaining > 0u) {
        uint32_t chunk = remaining < sizeof(sink) ? remaining : static_cast<uint32_t>(sizeof(sink));
        if (!read_exact(fd, sink, chunk)) return false;
        remaining -= chunk;
    }
    return true;
}

static bool write_all_iov(int fd, struct iovec* iov, int iovcnt) noexcept {
    int idx = 0;
    while (idx < iovcnt) {
#ifdef MSG_NOSIGNAL
        struct msghdr msg{};
        msg.msg_iov = iov + idx;
        msg.msg_iovlen = static_cast<size_t>(iovcnt - idx);
        ssize_t n = ::sendmsg(fd, &msg, MSG_NOSIGNAL);
#else
        ssize_t n = ::writev(fd, iov + idx, iovcnt - idx);
#endif
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        size_t rem = static_cast<size_t>(n);
        while (idx < iovcnt && rem >= iov[idx].iov_len) {
            rem -= iov[idx].iov_len;
            ++idx;
        }
        if (idx < iovcnt && rem > 0) {
            iov[idx].iov_base = static_cast<uint8_t*>(iov[idx].iov_base) + rem;
            iov[idx].iov_len -= rem;
        }
    }
    return true;
}

static bool send_frame(int fd, uint8_t kind, uint8_t flags, uint32_t call_id, uint32_t word2,
                       const uint8_t* body, uint32_t body_len) noexcept {
    if (body_len > kMaxFramePayloadBytes || (body_len > 0 && !body)) return false;
    rffi_frame_header_t hdr{};
    hdr.magic_ver_kind_flags = pack_frame_word0(kind, flags);
    hdr.call_id = call_id;
    hdr.op_id_or_status = word2;
    hdr.payload_len = body_len;

    struct iovec iov[2];
    iov[0].iov_base = &hdr;
    iov[0].iov_len = sizeof(hdr);
    int cnt = 1;
    if (body && body_len > 0) {
        iov[1].iov_base = const_cast<uint8_t*>(body);
        iov[1].iov_len = body_len;
        cnt = 2;
    }
    return write_all_iov(fd, iov, cnt);
}

static bool send_frame_locked(std::mutex& tx_mu, int fd, uint8_t kind, uint8_t flags, uint32_t call_id, uint32_t word2,
                              const uint8_t* body, uint32_t body_len) noexcept {
    std::lock_guard<std::mutex> lk(tx_mu);
    return send_frame(fd, kind, flags, call_id, word2, body, body_len);
}

struct PromiseSlot {
    uint32_t call_id = 0u;
    uint32_t status = RFFI_OK;
    uint32_t len = 0u;
    uint8_t  inline_bytes[256];
    std::vector<uint8_t> overflow;

    const uint8_t* data() const noexcept { return (len <= sizeof(inline_bytes)) ? inline_bytes : overflow.data(); }
    void store(uint32_t cid, uint32_t st, const uint8_t* p, uint32_t n, size_t& retained) {
        constexpr size_t kPromiseBudget = kMaxFramePayloadBytes;
        retained -= overflow.size();
        std::vector<uint8_t>().swap(overflow);
        call_id = cid;
        if (n > sizeof(inline_bytes) && n > kPromiseBudget - retained) {
            status = RFFI_ERR_PIPELINE_BROKEN;
            len = 0;
            return;
        }
        status = st;
        len = n;
        if (n == 0 || !p) return;
        if (n <= sizeof(inline_bytes)) {
            std::memcpy(inline_bytes, p, n);
        } else {
            overflow.assign(p, p + n);
            retained += n;
        }
    }
};

static bool flush_tx_buf(std::mutex& tx_mu, int fd, std::vector<uint8_t>& tx_buf) noexcept {
    if (tx_buf.empty()) return true;
    std::lock_guard<std::mutex> lk(tx_mu);
    struct iovec io{tx_buf.data(), tx_buf.size()};
    bool ok = write_all_iov(fd, &io, 1);
    tx_buf.clear();
    return ok;
}

static void append_frame(std::vector<uint8_t>& tx_buf, uint8_t kind, uint8_t flags,
                         uint32_t call_id, uint32_t word2, const uint8_t* body, uint32_t body_len) {
    rffi_frame_header_t hdr{};
    hdr.magic_ver_kind_flags = pack_frame_word0(kind, flags);
    hdr.call_id = call_id;
    hdr.op_id_or_status = word2;
    hdr.payload_len = body_len;
    const size_t cur = tx_buf.size();
    tx_buf.resize(cur + sizeof(hdr) + body_len);
    std::memcpy(tx_buf.data() + cur, &hdr, sizeof(hdr));
    if (body && body_len > 0) {
        std::memcpy(tx_buf.data() + cur + sizeof(hdr), body, body_len);
    }
}

static bool has_buffered_input(int fd) noexcept {
    uint8_t peek_byte = 0;
    ssize_t n = ::recv(fd, &peek_byte, 1, MSG_PEEK | MSG_DONTWAIT);
    return n > 0;
}

static void cancel_stream(rffi_stream_ctx_t& stream) {
    std::lock_guard lock(stream.mu);
    stream.cancelled = true;
    stream.inbound_eof = true;
    stream.inbound.clear();
    stream.inbound_bytes = 0;
    stream.cv.notify_all();
}

static uint8_t stream_reply_kind(uint32_t mode) noexcept {
    return mode == RFFI_STREAM_CLIENT ? RFFI_KIND_ANSWER : RFFI_KIND_END;
}

static void finish_stream(rffi_stream_ctx_t& stream, uint8_t kind, uint32_t status) {
    {
        std::lock_guard lock(stream.mu);
        if (stream.cancelled || (kind == RFFI_KIND_ANSWER && stream.answered)) return;
    }
    send_frame_locked(*stream.tx_mu, stream.fd, kind, 0, stream.call_id, status, nullptr, 0);
}

class ConnectionStreams {
public:
    ConnectionStreams(int fd, std::mutex& tx_mu) : fd_(fd), tx_mu_(tx_mu) {
        workers_.reserve(kMaxNetStreams);
    }

    ~ConnectionStreams() {
        // Wake socket writers before cancelling and joining workers.
        ::shutdown(fd_, SHUT_RDWR);
        {
            std::lock_guard lock(mu_);
            for (auto& entry : active_) cancel_stream(*entry.second);
        }
        for (auto& worker : workers_) worker.thread.join();
    }

    std::shared_ptr<rffi_stream_ctx_t> find(uint32_t id) {
        std::lock_guard lock(mu_);
        const auto found = active_.find(id);
        return found == active_.end() ? nullptr : found->second;
    }

    bool idle() {
        std::lock_guard lock(mu_);
        return active_.empty();
    }

    bool full() {
        std::erase_if(workers_, [](auto& worker) {
            if (!worker.done->load(std::memory_order_acquire)) return false;
            worker.thread.join();
            return true;
        });
        return workers_.size() >= kMaxNetStreams;
    }

    void launch(uint32_t id, uint8_t flags, PinnedStream handler, std::vector<uint8_t> request) {
        auto stream = std::make_shared<rffi_stream_ctx_t>();
        stream->fd = fd_;
        stream->call_id = id;
        stream->tx_mu = &tx_mu_;
        stream->credit_flow = (flags & RFFI_FLAG_CREDIT_FLOW) != 0;
        {
            std::lock_guard lock(mu_);
            active_.emplace(id, stream);
        }
        auto done = std::make_shared<std::atomic<bool>>(false);
        workers_.push_back(Worker{
            done,
            std::thread([this, stream, handler = std::move(handler), request = std::move(request), done] {
                const rffi_slice_t input{
                    request.empty() ? nullptr : request.data(), static_cast<uint32_t>(request.size()), RFFI_FLAG_NONE};
                const auto status = handler.invoke(input, stream.get());
                finish_stream(*stream, stream_reply_kind(handler.handler.mode), status);
                {
                    std::lock_guard lock(mu_);
                    active_.erase(stream->call_id);
                }
                done->store(true, std::memory_order_release);
            }),
        });
    }

private:
    struct Worker {
        std::shared_ptr<std::atomic<bool>> done;
        std::thread thread;
    };

    int fd_;
    std::mutex& tx_mu_;
    std::mutex mu_;
    std::unordered_map<uint32_t, std::shared_ptr<rffi_stream_ctx_t>> active_;
    std::vector<Worker> workers_;
};

struct VecGrowState {
    std::vector<uint8_t>* buf = nullptr;
    uint32_t max_cap = 0u;
};

static uint8_t* vec_grow_cb(rffi_out_buf_t* out, uint32_t needed) noexcept {
    if (!out || !out->owner) return nullptr;
    auto* st = static_cast<VecGrowState*>(out->owner);
    if (!st->buf || needed > st->max_cap) return nullptr;
    try {
        const uint64_t doubled = std::max<uint64_t>(st->buf->size(), 64u) * 2ull;
        const uint32_t next_cap = static_cast<uint32_t>(
            std::min<uint64_t>(st->max_cap, std::max<uint64_t>(needed, doubled)));
        st->buf->resize(next_cap);
        out->data = st->buf->data();
        out->cap = static_cast<uint32_t>(st->buf->size());
        return out->data;
    } catch (...) {
        return nullptr;
    }
}

static void serve_connection(int client_fd, uint64_t rt_handle, const NetKey& key,
                             const std::atomic<bool>& retiring) {
    int one = 1;
    ::setsockopt(client_fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    configure_socket_nosigpipe(client_fd);
    if (!accept_net_hello(client_fd, key)) return;

    constexpr uint32_t kPromiseMask = 63u;
    std::vector<PromiseSlot> promises(64);
    size_t retained_promises = 0;
    std::vector<uint8_t> req_buf;
    std::vector<uint8_t> resp_buf(65536);
    std::vector<uint8_t> tx_buf;
    tx_buf.reserve(65536);

    std::mutex tx_mu;
    ConnectionStreams streams(client_fd, tx_mu);

    while (true) {
        const bool draining = retiring.load(std::memory_order_acquire);
        if (!tx_buf.empty() && (draining || tx_buf.size() >= 32768u || !has_buffered_input(client_fd)) &&
            !flush_tx_buf(tx_mu, client_fd, tx_buf)) break;
        if (draining && streams.idle()) break;
        pollfd input{client_fd, POLLIN, 0};
        const int ready = ::poll(&input, 1, 25);
        if (ready == 0 || (ready < 0 && errno == EINTR)) continue;
        if (ready < 0 || !(input.revents & POLLIN)) break;
        rffi_frame_header_t hdr{};
        if (!read_exact(client_fd, reinterpret_cast<uint8_t*>(&hdr), sizeof(hdr))) break;
        if (!frame_magic_valid(hdr.magic_ver_kind_flags)) {
            append_frame(tx_buf, RFFI_KIND_ANSWER, 0, hdr.call_id, RFFI_ERR_BAD_FRAME, nullptr, 0);
            flush_tx_buf(tx_mu, client_fd, tx_buf);
            break;
        }
        const uint8_t kind = frame_kind(hdr.magic_ver_kind_flags);
        const uint8_t flags = frame_flags(hdr.magic_ver_kind_flags);

        const auto limit = (kind == RFFI_KIND_OPEN || kind == RFFI_KIND_ITEM)
            ? kMaxStreamInputBytes : kMaxFramePayloadBytes;
        if (hdr.payload_len > limit) {
            append_frame(tx_buf, RFFI_KIND_ANSWER, 0, hdr.call_id, RFFI_ERR_CONTRACT_DRIFT, nullptr, 0);
            flush_tx_buf(tx_mu, client_fd, tx_buf);
            break;
        }
        if (kind == RFFI_KIND_HANDSHAKE ||
            ((kind == RFFI_KIND_PING || kind == RFFI_KIND_CANCEL || kind == RFFI_KIND_END) && hdr.payload_len != 0) ||
            (kind == RFFI_KIND_CREDIT && hdr.payload_len != 0 && hdr.payload_len != 8)) break;
        if (!read_payload(client_fd, hdr.payload_len, req_buf)) break;

        if (kind == RFFI_KIND_PING) {
            append_frame(tx_buf, RFFI_KIND_PONG, 0, hdr.call_id, 0, nullptr, 0);
            continue;
        }
        if (kind == RFFI_KIND_CREDIT) {
            auto sctx = streams.find(hdr.call_id);
            if (sctx) {
                uint32_t delta_bytes = 0u;
                if (req_buf.size() == 8u) {
                    delta_bytes = static_cast<uint32_t>(req_buf[0]) |
                                  (static_cast<uint32_t>(req_buf[1]) << 8) |
                                  (static_cast<uint32_t>(req_buf[2]) << 16) |
                                  (static_cast<uint32_t>(req_buf[3]) << 24);
                }
                if (hdr.op_id_or_status > 0u || delta_bytes > 0u) {
                    std::lock_guard<std::mutex> lk(sctx->mu);
                    if (hdr.op_id_or_status > 0u) {
                        sctx->credits = std::min<int64_t>(UINT32_MAX, sctx->credits + hdr.op_id_or_status);
                    }
                    if (req_buf.size() == 8u && delta_bytes > 0u) {
                        sctx->byte_credit_flow = true;
                        sctx->byte_credits = std::min<int64_t>(
                            static_cast<int64_t>(kMaxFramePayloadBytes) * 4ll,
                            sctx->byte_credits + delta_bytes);
                    }
                    sctx->cv.notify_all();
                }
            }
            continue;
        }
        if (kind == RFFI_KIND_CANCEL) {
            if (auto sctx = streams.find(hdr.call_id)) cancel_stream(*sctx);
            continue;
        }
        if (kind == RFFI_KIND_ITEM) {
            auto sctx = streams.find(hdr.call_id);
            if (sctx) {
                std::lock_guard<std::mutex> lk(sctx->mu);
                if (sctx->cancelled || sctx->inbound_eof) continue;
                if (sctx->inbound.size() >= kMaxStreamQueueItems ||
                    req_buf.size() > kMaxStreamInputBytes - sctx->inbound_bytes) break;
                sctx->inbound.push_back(req_buf);
                sctx->inbound_bytes += req_buf.size();
                sctx->cv.notify_all();
            }
            continue;
        }
        if (kind == RFFI_KIND_END) {
            auto sctx = streams.find(hdr.call_id);
            if (sctx) {
                std::lock_guard<std::mutex> lk(sctx->mu);
                sctx->inbound_eof = true;
                sctx->cv.notify_all();
            }
            continue;
        }
        if (kind == RFFI_KIND_OPEN) {
            if (!flush_tx_buf(tx_mu, client_fd, tx_buf) || streams.find(hdr.call_id)) break;
            auto handler = RuntimeTable::instance().lookup_stream_handler(rt_handle, hdr.op_id_or_status);
            const auto status = retiring.load(std::memory_order_acquire) ? RFFI_ERR_CLOSED
                : !handler.handler.fn ? RFFI_ERR_UNKNOWN_OP
                : streams.full() ? RFFI_ERR_BACKPRESSURED : RFFI_OK;
            if (status != RFFI_OK) {
                const auto reply = stream_reply_kind(handler.handler.mode);
                if (!send_frame_locked(tx_mu, client_fd, reply, 0, hdr.call_id, status, nullptr, 0)) break;
            } else {
                streams.launch(hdr.call_id, flags, std::move(handler), req_buf);
            }
            continue;
        }
        if (kind != RFFI_KIND_ASK) {
            append_frame(tx_buf, RFFI_KIND_ANSWER, 0, hdr.call_id, RFFI_ERR_BAD_FRAME, nullptr, 0);
            continue;
        }

        if (retiring.load(std::memory_order_acquire)) {
            append_frame(tx_buf, RFFI_KIND_ANSWER, 0, hdr.call_id, RFFI_ERR_CLOSED, nullptr, 0);
            continue;
        }
        const uint8_t* call_in_ptr = req_buf.data();
        uint32_t call_in_len = hdr.payload_len;
        bool broken = false;

        if ((flags & RFFI_FLAG_PIPELINED) != 0u) {
            if (hdr.payload_len != sizeof(rffi_promise_ref_t)) {
                append_frame(tx_buf, RFFI_KIND_ANSWER, 0, hdr.call_id, RFFI_ERR_BAD_FRAME, nullptr, 0);
                continue;
            }
            rffi_promise_ref_t pref{};
            std::memcpy(&pref, req_buf.data(), sizeof(pref));
            const PromiseSlot& ps = promises[pref.parent_call_id & kPromiseMask];
            if (pref.parent_call_id == 0 || pref.parent_call_id == hdr.call_id ||
                ps.call_id != pref.parent_call_id || ps.status != RFFI_OK) {
                broken = true;
            } else {
                if (pref.extract_len == 0u || pref.extract_offset == 0xFFFFu) {
                    call_in_ptr = ps.data();
                    call_in_len = ps.len;
                } else if (static_cast<uint32_t>(pref.extract_offset) + pref.extract_len <= ps.len) {
                    call_in_ptr = ps.data() + pref.extract_offset;
                    call_in_len = pref.extract_len;
                } else {
                    broken = true;
                }
            }
        }

        if (broken) {
            promises[hdr.call_id & kPromiseMask].store(
                hdr.call_id, RFFI_ERR_PIPELINE_BROKEN, nullptr, 0u, retained_promises);
            append_frame(tx_buf, RFFI_KIND_ANSWER, 0, hdr.call_id, RFFI_ERR_PIPELINE_BROKEN, nullptr, 0);
            continue;
        }

        if (resp_buf.size() < call_in_len + 1024u) {
            resp_buf.resize(std::min(call_in_len + 4096u, kMaxFramePayloadBytes));
        }
        VecGrowState grow_state{&resp_buf, kMaxFramePayloadBytes};
        uint32_t out_len = 0u;
        uint32_t st = RuntimeTable::instance().call_sync_with_grow(
            rt_handle, hdr.op_id_or_status, call_in_ptr, call_in_len,
            resp_buf.data(), static_cast<uint32_t>(resp_buf.size()),
            vec_grow_cb, &grow_state, &out_len);

        if (st == RFFI_OK && out_len > resp_buf.size()) st = RFFI_ERR_CONTRACT_DRIFT;
        promises[hdr.call_id & kPromiseMask].store(
            hdr.call_id, st, st == RFFI_OK ? resp_buf.data() : nullptr, st == RFFI_OK ? out_len : 0, retained_promises);

        const uint8_t* out_data = (st == RFFI_OK && out_len > 0) ? resp_buf.data() : nullptr;
        const uint32_t out_sz = (st == RFFI_OK) ? out_len : 0u;
        append_frame(tx_buf, RFFI_KIND_ANSWER, 0, hdr.call_id, st, out_data, out_sz);
    }
}

static void reap_connections(NetServer& server) {
    std::erase_if(server.connections, [](const auto& entry) {
        if (!entry->done.load(std::memory_order_acquire)) return false;
        entry->thread.join();
        return true;
    });
}

static void accept_connections(NetServer& server) {
    while (!server.stop.load(std::memory_order_acquire)) {
        pollfd listener{server.listen_fd, POLLIN, 0};
        if (::poll(&listener, 1, 50) <= 0 || !(listener.revents & POLLIN)) continue;

        const int fd = ::accept(server.listen_fd, nullptr, nullptr);
        if (fd < 0) continue;
        reap_connections(server);
        if (server.connections.size() >= kMaxNetConnections ||
            ::fcntl(fd, F_SETFL, 0) < 0 || ::fcntl(fd, F_SETFD, FD_CLOEXEC) < 0) {
            ::close(fd);
            continue;
        }
        try {
            auto entry = std::make_shared<NetConnEntry>();
            entry->fd = fd;
            entry->thread = std::thread([entry, &server]() {
                try {
                    serve_connection(entry->fd, server.rt_handle, server.key, server.stop);
                } catch (...) {
                    // No stream workers exist until serve_connection has installed its cleanup.
                }
                {
                    std::lock_guard lock(entry->fd_mu);
                    ::close(entry->fd);
                    entry->fd = -1;
                }
                entry->done.store(true, std::memory_order_release);
            });
            server.connections.push_back(std::move(entry));
        } catch (...) {
            ::close(fd);
        }
    }
}

static rffi_net_server_t* start_server(
    uint16_t port, uint64_t rt_handle, uint16_t* out_bound_port, const NetKey& key
) noexcept {
    const int fd = ::socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return nullptr;
    int one = 1;
    ::setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));

    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    address.sin_port = htons(port);
    socklen_t address_len = sizeof(address);
    if (::fcntl(fd, F_SETFL, O_NONBLOCK) < 0 || ::fcntl(fd, F_SETFD, FD_CLOEXEC) < 0 ||
        ::bind(fd, reinterpret_cast<sockaddr*>(&address), sizeof(address)) != 0 ||
        ::listen(fd, static_cast<int>(kMaxNetConnections)) != 0 ||
        ::getsockname(fd, reinterpret_cast<sockaddr*>(&address), &address_len) != 0) {
        ::close(fd);
        return nullptr;
    }

    try {
        auto server = std::make_unique<NetServer>();
        server->connections.reserve(kMaxNetConnections);
        server->listen_fd = fd;
        server->port = ntohs(address.sin_port);
        server->rt_handle = rt_handle;
        server->key = key;
        server->accept_thread = std::thread(accept_connections, std::ref(*server));
        if (out_bound_port) *out_bound_port = server->port;
        return reinterpret_cast<rffi_net_server_t*>(server.release());
    } catch (...) {
        ::close(fd);
        return nullptr;
    }
}

static rffi_net_client_t* connect_client(const char* host, uint16_t port, const NetKey& key) noexcept {
    const int fd = ::socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return nullptr;
    int one = 1;
    ::setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    configure_socket_nosigpipe(fd);

    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_port = htons(port);
    if (::fcntl(fd, F_SETFD, FD_CLOEXEC) < 0 ||
        ::inet_pton(AF_INET, host ? host : "127.0.0.1", &address.sin_addr) != 1 ||
        ::connect(fd, reinterpret_cast<sockaddr*>(&address), sizeof(address)) != 0 ||
        !dial_net_hello(fd, key)) {
        ::close(fd);
        return nullptr;
    }
    auto* client = new (std::nothrow) NetClient();
    if (!client) {
        ::close(fd);
        return nullptr;
    }
    client->fd = fd;
    return reinterpret_cast<rffi_net_client_t*>(client);
}

} // namespace reaktor::ffi

extern "C" {

int32_t rffi_stream_emit(rffi_stream_ctx_t* ctx, const uint8_t* data, uint32_t len, uint8_t flags) {
    if (!ctx) return 0;
    {
        std::unique_lock<std::mutex> lk(ctx->mu);
        ctx->cv.wait(lk, [&]() {
            if (ctx->cancelled || !ctx->credit_flow) return true;
            if (ctx->credits <= 0) return false;
            return !ctx->byte_credit_flow || ctx->byte_credits >= static_cast<int64_t>(len);
        });
        if (ctx->cancelled) return 0;
        if (ctx->credit_flow) {
            ctx->credits--;
            if (ctx->byte_credit_flow) {
                ctx->byte_credits = std::max<int64_t>(0, ctx->byte_credits - static_cast<int64_t>(len));
            }
        }
    }
    return reaktor::ffi::send_frame_locked(*ctx->tx_mu, ctx->fd, RFFI_KIND_ITEM, flags, ctx->call_id, RFFI_OK, data, len) ? 1 : 0;
}

int32_t rffi_stream_recv(rffi_stream_ctx_t* ctx, uint8_t** out_data, uint32_t* out_len) {
    if (!ctx || !out_data || !out_len) return -1;
    std::vector<uint8_t> item;
    {
        std::unique_lock<std::mutex> lk(ctx->mu);
        ctx->cv.wait(lk, [&]() { return ctx->cancelled || !ctx->inbound.empty() || ctx->inbound_eof; });
        if (ctx->cancelled) return -1;
        if (ctx->inbound.empty() && ctx->inbound_eof) return 0;
        item = std::move(ctx->inbound.front());
        ctx->inbound.pop_front();
        ctx->inbound_bytes -= item.size();
    }
    uint8_t* copy = nullptr;
    if (!item.empty()) {
        copy = new (std::nothrow) uint8_t[item.size()];
        if (!copy) return -1;
        std::memcpy(copy, item.data(), item.size());
    }
    *out_data = copy;
    *out_len = static_cast<uint32_t>(item.size());
    return 1;
}

void rffi_stream_free_buf(uint8_t* ptr) {
    delete[] ptr;
}

int32_t rffi_stream_answer(rffi_stream_ctx_t* ctx, uint32_t status, const uint8_t* data, uint32_t len) {
    if (!ctx) return 0;
    {
        std::lock_guard<std::mutex> lk(ctx->mu);
        if (ctx->cancelled) return 0;
        ctx->answered = true;
    }
    return reaktor::ffi::send_frame_locked(*ctx->tx_mu, ctx->fd, RFFI_KIND_ANSWER, 0, ctx->call_id, status, data, len) ? 1 : 0;
}

rffi_net_server_t* rffi_net_server_start(uint16_t port, uint64_t rt_handle, uint16_t* out_bound_port) {
    const auto* key = reaktor::ffi::local_net_key();
    return key ? reaktor::ffi::start_server(port, rt_handle, out_bound_port, *key) : nullptr;
}

rffi_net_server_t* rffi_net_server_start_authenticated(
    uint16_t port, uint64_t rt_handle, uint16_t* out_bound_port, const uint8_t* key, uint32_t key_len
) {
    if (!key || key_len != RFFI_NET_KEY_BYTES) return nullptr;
    reaktor::ffi::NetKey secret{};
    std::memcpy(secret.data(), key, secret.size());
    return reaktor::ffi::start_server(port, rt_handle, out_bound_port, secret);
}

uint32_t rffi_net_server_stop(rffi_net_server_t* srv_ptr) {
    using namespace reaktor::ffi;
    auto* srv = reinterpret_cast<NetServer*>(srv_ptr);
    if (!srv) return RFFI_OK;
    const auto deadline = std::chrono::steady_clock::now() + kCloseTimeout;
    srv->stop.store(true, std::memory_order_release);
    if (srv->listen_fd >= 0) {
        ::shutdown(srv->listen_fd, SHUT_RDWR);
        srv->accept_thread.join();
        ::close(srv->listen_fd);
        srv->listen_fd = -1;
    }
    // Keep workers and control frames alive until the grace window expires. Reserve time for cancellation and joins.
    const auto cutoff = deadline - kCloseTimeout / 5;
    while (!srv->connections.empty() && std::chrono::steady_clock::now() < cutoff) {
        reap_connections(*srv);
        if (!srv->connections.empty()) std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    for (const auto& entry : srv->connections) {
        std::lock_guard lock(entry->fd_mu);
        if (entry->fd >= 0) ::shutdown(entry->fd, SHUT_RDWR);
    }
    while (!srv->connections.empty()) {
        reap_connections(*srv);
        if (srv->connections.empty()) break;
        const auto now = std::chrono::steady_clock::now();
        if (now >= deadline) return RFFI_ERR_TIMEOUT;
        std::this_thread::sleep_until(std::min(now + std::chrono::milliseconds(1), deadline));
    }
    delete srv;
    return RFFI_OK;
}

rffi_net_client_t* rffi_net_client_connect(const char* host, uint16_t port) {
    const auto* key = reaktor::ffi::local_net_key();
    return key ? reaktor::ffi::connect_client(host, port, *key) : nullptr;
}

rffi_net_client_t* rffi_net_client_connect_authenticated(
    const char* host, uint16_t port, const uint8_t* key, uint32_t key_len
) {
    if (!key || key_len != RFFI_NET_KEY_BYTES) return nullptr;
    reaktor::ffi::NetKey secret{};
    std::memcpy(secret.data(), key, secret.size());
    return reaktor::ffi::connect_client(host, port, secret);
}

void rffi_net_client_close(rffi_net_client_t* cli_ptr) {
    auto* cli = reinterpret_cast<reaktor::ffi::NetClient*>(cli_ptr);
    if (!cli) return;
    if (cli->fd >= 0) ::close(cli->fd);
    delete cli;
}

static int32_t net_failure(uint32_t status) noexcept {
    if (status > INT32_MAX) return -static_cast<int32_t>(RFFI_ERR_CONTRACT_DRIFT);
    return -static_cast<int32_t>(status);
}

static bool cancel_and_sync_stream(reaktor::ffi::NetClient* cli, uint32_t stream_cid) noexcept {
    using namespace reaktor::ffi;
    if (!send_frame(cli->fd, RFFI_KIND_CANCEL, 0, stream_cid, 0, nullptr, 0)) {
        ::close(cli->fd);
        cli->fd = -1;
        return false;
    }
    const uint32_t ping_cid = cli->next_call_id++;
    if (!send_frame(cli->fd, RFFI_KIND_PING, 0, ping_cid, 0, nullptr, 0)) {
        ::close(cli->fd);
        cli->fd = -1;
        return false;
    }
    while (true) {
        rffi_frame_header_t rhdr{};
        if (!read_exact(cli->fd, reinterpret_cast<uint8_t*>(&rhdr), sizeof(rhdr)) ||
            !frame_magic_valid(rhdr.magic_ver_kind_flags) ||
            rhdr.payload_len > kMaxFramePayloadBytes ||
            (rhdr.payload_len > 0 && !drain_exact(cli->fd, rhdr.payload_len))) {
            ::close(cli->fd);
            cli->fd = -1;
            return false;
        }
        if (frame_kind(rhdr.magic_ver_kind_flags) == RFFI_KIND_PONG && rhdr.call_id == ping_cid) {
            return true;
        }
    }
}

int32_t rffi_net_call(
    rffi_net_client_t* cli_ptr,
    uint32_t op_id,
    const uint8_t* req_ptr,
    uint32_t req_len,
    uint8_t* resp_ptr,
    uint32_t resp_cap
) {
    using namespace reaktor::ffi;
    auto* cli = reinterpret_cast<NetClient*>(cli_ptr);
    if (!cli || cli->fd < 0) return -static_cast<int32_t>(RFFI_ERR_CLOSED);
    const uint32_t cid = cli->next_call_id++;
    if (!send_frame(cli->fd, RFFI_KIND_ASK, 0, cid, op_id, req_ptr, req_len)) {
        return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
    }
    rffi_frame_header_t rhdr{};
    while (true) {
        if (!read_exact(cli->fd, reinterpret_cast<uint8_t*>(&rhdr), sizeof(rhdr))) {
            return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
        }
        if (!frame_magic_valid(rhdr.magic_ver_kind_flags) || rhdr.payload_len > kMaxFramePayloadBytes) {
            ::close(cli->fd);
            cli->fd = -1;
            return -static_cast<int32_t>(RFFI_ERR_CONTRACT_DRIFT);
        }
        if (rhdr.call_id != cid) {
            if (rhdr.payload_len > 0 && !drain_exact(cli->fd, rhdr.payload_len)) {
                return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
            }
            continue;
        }
        break;
    }
    if (frame_kind(rhdr.magic_ver_kind_flags) != RFFI_KIND_ANSWER) {
        ::close(cli->fd);
        cli->fd = -1;
        return -static_cast<int32_t>(RFFI_ERR_CONTRACT_DRIFT);
    }
    if (rhdr.op_id_or_status != RFFI_OK) {
        if (rhdr.payload_len > 0 && !drain_exact(cli->fd, rhdr.payload_len)) {
            return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
        }
        return net_failure(rhdr.op_id_or_status);
    }
    if (rhdr.payload_len > resp_cap) {
        if (!drain_exact(cli->fd, rhdr.payload_len)) {
            return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
        }
        return -static_cast<int32_t>(RFFI_ERR_BUFFER_TOO_SMALL);
    }
    if (rhdr.payload_len > 0 && !read_exact(cli->fd, resp_ptr, rhdr.payload_len)) {
        return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
    }
    return static_cast<int32_t>(rhdr.payload_len);
}

int32_t rffi_net_server_stream(
    rffi_net_client_t* cli_ptr,
    uint32_t op_id,
    const uint8_t* req_ptr,
    uint32_t req_len,
    uint32_t initial_credits,
    rffi_on_item_fn on_item,
    void* user_ctx
) {
    using namespace reaktor::ffi;
    try {
        auto* cli = reinterpret_cast<NetClient*>(cli_ptr);
        if (!cli || cli->fd < 0 || !on_item) return -static_cast<int32_t>(RFFI_ERR_INVALID_ARG);
        const uint32_t cid = cli->next_call_id++;
        const uint8_t flags = (initial_credits > 0u) ? static_cast<uint8_t>(RFFI_FLAG_CREDIT_FLOW) : 0u;
        if (!send_frame(cli->fd, RFFI_KIND_OPEN, flags, cid, op_id, req_ptr, req_len)) {
            return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
        }
        if (initial_credits > 0u) {
            if (!send_frame(cli->fd, RFFI_KIND_CREDIT, 0, cid, initial_credits, nullptr, 0)) {
                return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
            }
        }
        const uint32_t low_water = (initial_credits > 1u) ? (initial_credits / 2u) : 1u;
        uint32_t consumed = 0u;
        int32_t count = 0;
        std::vector<uint8_t> buf;
        while (true) {
            rffi_frame_header_t rhdr{};
            if (!read_exact(cli->fd, reinterpret_cast<uint8_t*>(&rhdr), sizeof(rhdr))) {
                return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
            }
            if (!frame_magic_valid(rhdr.magic_ver_kind_flags) || rhdr.payload_len > kMaxFramePayloadBytes) {
                ::close(cli->fd);
                cli->fd = -1;
                return -static_cast<int32_t>(RFFI_ERR_CONTRACT_DRIFT);
            }
            if (rhdr.call_id != cid) {
                if (rhdr.payload_len > 0 && !drain_exact(cli->fd, rhdr.payload_len)) {
                    return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
                }
                continue;
            }
            if (!read_payload(cli->fd, rhdr.payload_len, buf)) {
                return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
            }
            const uint8_t k = frame_kind(rhdr.magic_ver_kind_flags);
            const uint8_t fl = frame_flags(rhdr.magic_ver_kind_flags);
            if (k == RFFI_KIND_ITEM) {
                ++count;
                int32_t keep_going = on_item(user_ctx, buf.empty() ? nullptr : buf.data(), rhdr.payload_len, fl);
                if (!keep_going) {
                    cancel_and_sync_stream(cli, cid);
                    return count;
                }
                if (initial_credits > 0u) {
                    ++consumed;
                    if (consumed >= low_water) {
                        send_frame(cli->fd, RFFI_KIND_CREDIT, 0, cid, consumed, nullptr, 0);
                        consumed = 0u;
                    }
                }
            } else if (k == RFFI_KIND_END) {
                if (rhdr.op_id_or_status != RFFI_OK) return net_failure(rhdr.op_id_or_status);
                return count;
            }
        }
    } catch (...) {
        return -static_cast<int32_t>(RFFI_ERR_REJECTED);
    }
}

int32_t rffi_net_client_stream(
    rffi_net_client_t* cli_ptr,
    uint32_t op_id,
    const uint8_t* const* items_ptr,
    const uint32_t* items_len,
    uint32_t item_count,
    uint8_t* resp_ptr,
    uint32_t resp_cap
) {
    using namespace reaktor::ffi;
    auto* cli = reinterpret_cast<NetClient*>(cli_ptr);
    if (!cli || cli->fd < 0) return -static_cast<int32_t>(RFFI_ERR_CLOSED);
    const uint32_t cid = cli->next_call_id++;
    if (!send_frame(cli->fd, RFFI_KIND_OPEN, static_cast<uint8_t>(RFFI_FLAG_CLIENT_STREAM), cid, op_id, nullptr, 0)) {
        return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
    }
    for (uint32_t i = 0; i < item_count; ++i) {
        if (!send_frame(cli->fd, RFFI_KIND_ITEM, 0, cid, RFFI_OK, items_ptr[i], items_len[i])) {
            return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
        }
    }
    if (!send_frame(cli->fd, RFFI_KIND_END, 0, cid, RFFI_OK, nullptr, 0)) {
        return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
    }
    rffi_frame_header_t rhdr{};
    while (true) {
        if (!read_exact(cli->fd, reinterpret_cast<uint8_t*>(&rhdr), sizeof(rhdr))) {
            return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
        }
        if (!frame_magic_valid(rhdr.magic_ver_kind_flags) || rhdr.payload_len > kMaxFramePayloadBytes) {
            ::close(cli->fd);
            cli->fd = -1;
            return -static_cast<int32_t>(RFFI_ERR_CONTRACT_DRIFT);
        }
        if (rhdr.call_id != cid) {
            if (rhdr.payload_len > 0 && !drain_exact(cli->fd, rhdr.payload_len)) {
                return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
            }
            continue;
        }
        break;
    }
    if (frame_kind(rhdr.magic_ver_kind_flags) != RFFI_KIND_ANSWER) {
        ::close(cli->fd);
        cli->fd = -1;
        return -static_cast<int32_t>(RFFI_ERR_CONTRACT_DRIFT);
    }
    if (rhdr.op_id_or_status != RFFI_OK) {
        if (rhdr.payload_len > 0 && !drain_exact(cli->fd, rhdr.payload_len)) {
            return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
        }
        return net_failure(rhdr.op_id_or_status);
    }
    if (rhdr.payload_len > resp_cap) {
        if (!drain_exact(cli->fd, rhdr.payload_len)) {
            return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
        }
        return -static_cast<int32_t>(RFFI_ERR_BUFFER_TOO_SMALL);
    }
    if (rhdr.payload_len > 0 && !read_exact(cli->fd, resp_ptr, rhdr.payload_len)) {
        return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
    }
    return static_cast<int32_t>(rhdr.payload_len);
}

int32_t rffi_net_bidi_stream(
    rffi_net_client_t* cli_ptr,
    uint32_t op_id,
    const uint8_t* const* items_ptr,
    const uint32_t* items_len,
    uint32_t item_count,
    uint32_t initial_credits,
    rffi_on_item_fn on_item,
    void* user_ctx
) {
    using namespace reaktor::ffi;
    try {
        auto* cli = reinterpret_cast<NetClient*>(cli_ptr);
        if (!cli || cli->fd < 0 || !on_item) return -static_cast<int32_t>(RFFI_ERR_INVALID_ARG);
        const uint32_t cid = cli->next_call_id++;
        const uint8_t flags = static_cast<uint8_t>(RFFI_FLAG_CLIENT_STREAM | (initial_credits > 0u ? RFFI_FLAG_CREDIT_FLOW : 0u));
        if (!send_frame(cli->fd, RFFI_KIND_OPEN, flags, cid, op_id, nullptr, 0)) {
            return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
        }
        if (initial_credits > 0u) {
            if (!send_frame(cli->fd, RFFI_KIND_CREDIT, 0, cid, initial_credits, nullptr, 0)) {
                return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
            }
        }
        for (uint32_t i = 0; i < item_count; ++i) {
            if (!send_frame(cli->fd, RFFI_KIND_ITEM, 0, cid, RFFI_OK, items_ptr[i], items_len[i])) {
                return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
            }
        }
        if (!send_frame(cli->fd, RFFI_KIND_END, 0, cid, RFFI_OK, nullptr, 0)) {
            return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
        }

        const uint32_t low_water = (initial_credits > 1u) ? (initial_credits / 2u) : 1u;
        uint32_t consumed = 0u;
        int32_t count = 0;
        std::vector<uint8_t> buf;
        while (true) {
            rffi_frame_header_t rhdr{};
            if (!read_exact(cli->fd, reinterpret_cast<uint8_t*>(&rhdr), sizeof(rhdr))) {
                return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
            }
            if (!frame_magic_valid(rhdr.magic_ver_kind_flags) || rhdr.payload_len > kMaxFramePayloadBytes) {
                ::close(cli->fd);
                cli->fd = -1;
                return -static_cast<int32_t>(RFFI_ERR_CONTRACT_DRIFT);
            }
            if (rhdr.call_id != cid) {
                if (rhdr.payload_len > 0 && !drain_exact(cli->fd, rhdr.payload_len)) {
                    return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
                }
                continue;
            }
            if (!read_payload(cli->fd, rhdr.payload_len, buf)) {
                return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
            }
            const uint8_t k = frame_kind(rhdr.magic_ver_kind_flags);
            const uint8_t fl = frame_flags(rhdr.magic_ver_kind_flags);
            if (k == RFFI_KIND_ITEM) {
                ++count;
                if (!on_item(user_ctx, buf.empty() ? nullptr : buf.data(), rhdr.payload_len, fl)) {
                    cancel_and_sync_stream(cli, cid);
                    return count;
                }
                if (initial_credits > 0u && ++consumed >= low_water) {
                    send_frame(cli->fd, RFFI_KIND_CREDIT, 0, cid, consumed, nullptr, 0);
                    consumed = 0u;
                }
            } else if (k == RFFI_KIND_END) {
                if (rhdr.op_id_or_status != RFFI_OK) return net_failure(rhdr.op_id_or_status);
                return count;
            }
        }
    } catch (...) {
        return -static_cast<int32_t>(RFFI_ERR_REJECTED);
    }
}

int32_t rffi_net_call_pipeline(
    rffi_net_client_t* cli_ptr,
    const uint32_t* op_ids,
    uint32_t hop_count,
    const uint8_t* first_req_ptr,
    uint32_t first_req_len,
    uint8_t* final_resp_ptr,
    uint32_t final_resp_cap
) {
    using namespace reaktor::ffi;
    try {
        auto* cli = reinterpret_cast<NetClient*>(cli_ptr);
        if (!cli || cli->fd < 0 || !op_ids || hop_count == 0u) return -static_cast<int32_t>(RFFI_ERR_INVALID_ARG);

        std::vector<rffi_frame_header_t> hdrs(hop_count);
        std::vector<rffi_promise_ref_t> refs(hop_count);
        std::vector<struct iovec> iovs;
        iovs.reserve(hop_count * 2u);

        uint32_t prev_cid = 0u;
        for (uint32_t i = 0; i < hop_count; ++i) {
            const uint32_t cid = cli->next_call_id++;
            if (i == 0) {
                hdrs[i].magic_ver_kind_flags = pack_frame_word0(RFFI_KIND_ASK, RFFI_FLAG_NONE);
                hdrs[i].call_id = cid;
                hdrs[i].op_id_or_status = op_ids[i];
                hdrs[i].payload_len = first_req_len;
                iovs.push_back(iovec{&hdrs[i], sizeof(rffi_frame_header_t)});
                if (first_req_ptr && first_req_len > 0) {
                    iovs.push_back(iovec{const_cast<uint8_t*>(first_req_ptr), first_req_len});
                }
            } else {
                refs[i].parent_call_id = prev_cid;
                refs[i].extract_offset = 0xFFFFu;
                refs[i].extract_len = 0u;
                hdrs[i].magic_ver_kind_flags = pack_frame_word0(RFFI_KIND_ASK, RFFI_FLAG_PIPELINED);
                hdrs[i].call_id = cid;
                hdrs[i].op_id_or_status = op_ids[i];
                hdrs[i].payload_len = sizeof(rffi_promise_ref_t);
                iovs.push_back(iovec{&hdrs[i], sizeof(rffi_frame_header_t)});
                iovs.push_back(iovec{&refs[i], sizeof(rffi_promise_ref_t)});
            }
            prev_cid = cid;
        }

        if (!write_all_iov(cli->fd, iovs.data(), static_cast<int>(iovs.size()))) {
            return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
        }

        int32_t final_res = -static_cast<int32_t>(RFFI_ERR_OUTCOME_UNKNOWN);
        for (uint32_t i = 0; i < hop_count; ++i) {
            const uint32_t expected_cid = hdrs[i].call_id;
            rffi_frame_header_t rhdr{};
            while (true) {
                if (!read_exact(cli->fd, reinterpret_cast<uint8_t*>(&rhdr), sizeof(rhdr))) {
                    return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
                }
                if (!frame_magic_valid(rhdr.magic_ver_kind_flags) || rhdr.payload_len > kMaxFramePayloadBytes) {
                    ::close(cli->fd);
                    cli->fd = -1;
                    return -static_cast<int32_t>(RFFI_ERR_CONTRACT_DRIFT);
                }
                if (rhdr.call_id != expected_cid) {
                    if (rhdr.payload_len > 0 && !drain_exact(cli->fd, rhdr.payload_len)) {
                        return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
                    }
                    continue;
                }
                break;
            }
            if (frame_kind(rhdr.magic_ver_kind_flags) != RFFI_KIND_ANSWER) {
                ::close(cli->fd);
                cli->fd = -1;
                return -static_cast<int32_t>(RFFI_ERR_CONTRACT_DRIFT);
            }
            const bool is_last = (i + 1u == hop_count);
            if (rhdr.op_id_or_status != RFFI_OK) {
                if (rhdr.payload_len > 0 && !drain_exact(cli->fd, rhdr.payload_len)) {
                    return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
                }
                if (is_last) final_res = net_failure(rhdr.op_id_or_status);
            } else if (is_last) {
                if (rhdr.payload_len > final_resp_cap) {
                    if (!drain_exact(cli->fd, rhdr.payload_len)) {
                        return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
                    }
                    return -static_cast<int32_t>(RFFI_ERR_BUFFER_TOO_SMALL);
                }
                if (rhdr.payload_len > 0 && !read_exact(cli->fd, final_resp_ptr, rhdr.payload_len)) {
                    return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
                }
                final_res = static_cast<int32_t>(rhdr.payload_len);
            } else if (rhdr.payload_len > 0) {
                if (!drain_exact(cli->fd, rhdr.payload_len)) {
                    return -static_cast<int32_t>(RFFI_ERR_DISCONNECTED);
                }
            }
        }
        return final_res;
    } catch (...) {
        return -static_cast<int32_t>(RFFI_ERR_REJECTED);
    }
}

} // extern "C"
