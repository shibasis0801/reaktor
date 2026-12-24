#pragma once

#include "RffiNetHello.hpp"

#include <reaktor/ffi/RffiAbi.h>
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

namespace reaktor::ffi {

inline constexpr size_t kMaxNetConnections = 16;
inline constexpr size_t kMaxNetStreams = 16;
inline constexpr uint32_t kMaxFramePayloadBytes = 32u * 1024u * 1024u;
inline constexpr uint32_t kMaxStreamInputBytes = 2u * 1024u * 1024u;
inline constexpr size_t kMaxStreamQueueItems = 64;

struct NetConnEntry {
    std::mutex        fd_mu;
    int               fd = -1;
    std::atomic<bool> done{false};
    std::thread       thread;
};

struct NetServer {
    int               listen_fd = -1;
    uint16_t          port = 0;
    uint64_t          rt_handle = 0;
    NetKey            key{};
    std::atomic<bool> stop{false};
    std::thread       accept_thread;
    std::vector<std::shared_ptr<NetConnEntry>> connections;
};

struct NetRxBuffer {
    static constexpr size_t kCap = 65536;
    uint8_t data[kCap];
    size_t  pos = 0;
    size_t  end = 0;

    size_t avail() const noexcept { return end - pos; }
    void reset() noexcept { pos = 0; end = 0; }
};

struct NetClient {
    int               fd = -1;
    uint32_t          next_call_id = 1u;
    uint32_t          credit_items = 64u;
    uint32_t          credit_bytes = 256u * 1024u;
    NetRxBuffer       rx{};
};

} // namespace reaktor::ffi
