#pragma once

#include <reaktor/ffi/RffiAbi.h>
#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>
#include <cstddef>

namespace reaktor::ffi {

constexpr uint32_t kShmMagic   = 0x32485352u; /* "RSH2", little endian */
constexpr uint32_t kShmVersion = 2u;
constexpr uint64_t kShmDefaultTimeoutNs = 30'000'000'000ull; /* every wait on the peer ends by this deadline */

/* 32-byte lock-free Tier-2 descriptor (fits 4 per 128 B Apple Silicon cache line) */
struct alignas(32) RffiShmDescriptor {
    uint32_t call_id;
    uint32_t op_id_or_status;
    uint32_t flags_kind;
    uint32_t payload_len;
    uint64_t payload_off;
    uint64_t deadline_ns;
};
static_assert(sizeof(RffiShmDescriptor) == 32, "RffiShmDescriptor must be 32 bytes");

// SPSC publication and retirement use different cache lines. The producer owns the cursor
// until all earlier descriptors have been retired. A borrowed answer keeps its head pinned.
struct alignas(64) ShmRingControl {
    alignas(64) std::atomic<uint64_t> tail{0};
    std::atomic<uint64_t> arena_cursor{0};
    alignas(64) std::atomic<uint64_t> head{0};
    alignas(64) std::atomic<uint32_t> doorbell{0};
    alignas(64) std::atomic<uint32_t> space{0};
};
static_assert(sizeof(ShmRingControl) == 256 && offsetof(ShmRingControl, head) == 64);
static_assert(offsetof(ShmRingControl, doorbell) == 128 && offsetof(ShmRingControl, space) == 192);
static_assert(std::atomic<uint64_t>::is_always_lock_free && std::atomic<uint32_t>::is_always_lock_free);

struct alignas(64) ShmHeaderV2 {
    uint32_t magic;
    uint32_t version;
    uint32_t ring_entries;
    uint32_t ring_mask;
    uint32_t ring_req_off;
    uint32_t ring_resp_off;
    uint32_t req_arena_off;
    uint32_t resp_arena_off;
    uint32_t arena_half_bytes;
    uint32_t total_shm_bytes;
    std::atomic<uint32_t> ready;
    std::atomic<uint32_t> next_call_id;
    uint64_t identity[2];
    alignas(64) std::atomic<uint64_t> client_owner;
    alignas(64) std::atomic<uint64_t> server_owner;
    alignas(64) std::atomic<uint64_t> next_loan;
};
static_assert(sizeof(ShmHeaderV2) == 256 && offsetof(ShmHeaderV2, identity) == 48);
static_assert(offsetof(ShmHeaderV2, client_owner) == 64 && offsetof(ShmHeaderV2, server_owner) == 128);
static_assert(offsetof(ShmHeaderV2, next_loan) == 192);
constexpr size_t kReqControl = sizeof(ShmHeaderV2);
constexpr size_t kRespControl = kReqControl + sizeof(ShmRingControl);

struct ShmLayout {
    uint32_t ring_entries;
    uint32_t ring_mask;
    uint32_t ring_req_off;
    uint32_t ring_resp_off;
    uint32_t req_arena_off;
    uint32_t resp_arena_off;
    uint32_t arena_half_bytes;
    uint32_t total_shm_bytes;

    bool valid(uint64_t mapped_bytes) const noexcept;
};

struct ShmChannel {
    std::string path;
    int         fd = -1;
    uint8_t*    base = nullptr;
    size_t      mapped_size = 0;
    bool        is_creator = false;
    ShmLayout   layout{};
    std::atomic<uint64_t> timeout_ns{kShmDefaultTimeoutNs};
    uint64_t identity[2]{};
    uint64_t owner = 0;
    std::timed_mutex client_mu;
    std::mutex server_mu;
    std::vector<uint8_t> request_copy;
    uint64_t loan = 0;
    uint32_t loan_size = 0;
    uint64_t borrowed = 0;

    ShmHeaderV2* hdr() const noexcept { return reinterpret_cast<ShmHeaderV2*>(base); }
    ShmRingControl* req_ctrl() const noexcept { return reinterpret_cast<ShmRingControl*>(base + kReqControl); }
    ShmRingControl* resp_ctrl() const noexcept { return reinterpret_cast<ShmRingControl*>(base + kRespControl); }
    RffiShmDescriptor* req_ring()  const noexcept { return reinterpret_cast<RffiShmDescriptor*>(base + layout.ring_req_off); }
    RffiShmDescriptor* resp_ring() const noexcept { return reinterpret_cast<RffiShmDescriptor*>(base + layout.ring_resp_off); }
    uint8_t*           req_arena() const noexcept { return base + layout.req_arena_off; }
    uint8_t*           resp_arena()const noexcept { return base + layout.resp_arena_off; }
};

/* Cross-process adaptive wait helper (spin -> yield -> OS os_sync_wait_on_address / futex) */
void shm_doorbell_wake(std::atomic<uint32_t>& doorbell) noexcept;
void shm_doorbell_wait(std::atomic<uint32_t>& doorbell, uint32_t observed, uint32_t timeout_us) noexcept;

/* AF_UNIX SCM_RIGHTS fd passing helpers for unlinked shared-memory handoff */
int shm_send_fd_unix(int unix_sock_fd, int fd_to_send) noexcept;
int shm_recv_fd_unix(int unix_sock_fd) noexcept;

} // namespace reaktor::ffi
