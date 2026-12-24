#include "RffiShmRing.hpp"
#include <algorithm>
#include "RffiRegistry.hpp"
#include "RffiStructVerify.hpp"

#include <cerrno>
#include <cstdlib>
#include <memory>
#include <signal.h>
#include <vector>
#if defined(__ANDROID__)
#include <dlfcn.h>
#endif
#include <chrono>
#include <cstring>
#include <fcntl.h>
#include <sched.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>

#if defined(__APPLE__)
extern "C" {
int __ulock_wait(uint32_t operation, void* addr, uint64_t value, uint32_t timeout_us);
int __ulock_wake(uint32_t operation, void* addr, uint64_t wake_value);
}
static constexpr uint32_t kUlockCompareAndWaitShared = 0x00000003u; /* UL_COMPARE_AND_WAIT_SHARED */
static constexpr uint32_t kUlockWakeAll              = 0x00000100u; /* ULF_WAKE_ALL */
#elif defined(__linux__)
#include <linux/futex.h>
#include <sys/syscall.h>
#endif

namespace reaktor::ffi {

static constexpr uint32_t kWaitBit = 0x80000000u;
static constexpr uint32_t kMaxDoorbellWaitUs = 2000u;

using Clock = std::chrono::steady_clock;

static inline void cpu_relax() noexcept {
#if defined(__aarch64__) || defined(_M_ARM64)
    asm volatile("yield" ::: "memory");
#elif defined(__x86_64__) || defined(_M_X64)
    asm volatile("pause" ::: "memory");
#else
    std::atomic_signal_fence(std::memory_order_seq_cst);
#endif
}

void shm_doorbell_wake(std::atomic<uint32_t>& doorbell) noexcept {
    /* v2 Zero-Write Hot Path: pair seq_cst fence with consumer's armed WAIT_BIT + tail re-check.
     * In 99.99% of hot calls kWaitBit == 0 -> ZERO atomic writes, ZERO cache-line invalidations! */
    std::atomic_thread_fence(std::memory_order_seq_cst);
    uint32_t cur = doorbell.load(std::memory_order_relaxed);
    if (__builtin_expect((cur & kWaitBit) == 0u, 1)) return;
    while ((cur & kWaitBit) != 0u) {
        const uint32_t next_seq = (cur + 1u) & ~kWaitBit;
        if (doorbell.compare_exchange_weak(cur, next_seq, std::memory_order_release, std::memory_order_relaxed)) {
#if defined(__APPLE__)
            __ulock_wake(kUlockCompareAndWaitShared | kUlockWakeAll, &doorbell, 0);
#elif defined(__linux__)
            syscall(SYS_futex, reinterpret_cast<uint32_t*>(&doorbell), FUTEX_WAKE, INT32_MAX, nullptr, nullptr, 0);
#endif
            return;
        }
    }
}

void shm_doorbell_wait(std::atomic<uint32_t>& doorbell, uint32_t observed, uint32_t timeout_us) noexcept {
#if defined(__APPLE__)
    __ulock_wait(kUlockCompareAndWaitShared, &doorbell, observed, timeout_us);
#elif defined(__linux__)
    struct timespec ts;
    ts.tv_sec = timeout_us / 1000000u;
    ts.tv_nsec = (timeout_us % 1000000u) * 1000u;
    syscall(SYS_futex, reinterpret_cast<uint32_t*>(&doorbell), FUTEX_WAIT, observed, timeout_us ? &ts : nullptr, nullptr, 0);
#else
    (void)doorbell; (void)observed;
    std::this_thread::sleep_for(std::chrono::microseconds(timeout_us ? timeout_us : 50));
#endif
}

static constexpr uint64_t kControlEnd = sizeof(ShmHeaderV2) + 2 * sizeof(ShmRingControl);

static uint64_t align_128(uint64_t value) noexcept { return (value + 127u) & ~127ull; }

static bool arena_contains(uint32_t half, uint64_t off, uint64_t len) noexcept {
    return len <= half && off <= half - len;
}

bool ShmLayout::valid(uint64_t mapped_bytes) const noexcept {
    if (ring_entries < 16 || ring_entries > 65536 || (ring_entries & (ring_entries - 1)) != 0 ||
        arena_half_bytes > RFFI_MAX_CALL_BYTES / 2u ||
        ring_mask != ring_entries - 1 || arena_half_bytes < 32768u || mapped_bytes != total_shm_bytes) return false;
    if ((ring_req_off | ring_resp_off | req_arena_off | resp_arena_off | arena_half_bytes) & 127u) return false;
    const uint64_t ring_bytes = static_cast<uint64_t>(ring_entries) * sizeof(RffiShmDescriptor);
    return ring_req_off == kControlEnd &&
        ring_req_off + ring_bytes == ring_resp_off &&
        ring_resp_off + ring_bytes == req_arena_off &&
        static_cast<uint64_t>(req_arena_off) + arena_half_bytes == resp_arena_off &&
        static_cast<uint64_t>(resp_arena_off) + arena_half_bytes == total_shm_bytes;
}

static ShmLayout read_layout(const ShmHeaderV2& header) noexcept {
    return {header.ring_entries, header.ring_mask, header.ring_req_off, header.ring_resp_off,
            header.req_arena_off, header.resp_arena_off, header.arena_half_bytes, header.total_shm_bytes};
}

// The generation is part of the descriptor and is never narrowed into the arena address.
static uint64_t ticket(uint64_t position, uint32_t offset) noexcept {
    return ((position + 1) << 32) | offset;
}

static bool valid_slice(const ShmChannel* ch, const RffiShmDescriptor& d, uint64_t position) noexcept {
    const auto offset = static_cast<uint32_t>(d.payload_off);
    return d.call_id && position < UINT32_MAX && d.payload_off == ticket(position, offset) &&
           (offset & 7u) == 0 && arena_contains(ch->layout.arena_half_bytes, offset, d.payload_len);
}

static uint64_t utc_ns() noexcept {
    using namespace std::chrono;
    return duration_cast<nanoseconds>(system_clock::now().time_since_epoch()).count();
}

static Clock::time_point deadline_of(uint64_t budget) noexcept {
    return Clock::now() + std::chrono::nanoseconds(std::min<uint64_t>(budget, INT64_MAX / 4));
}

static bool entropy(void* dst, size_t bytes) noexcept {
    int fd = ::open("/dev/urandom", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    const auto n = ::read(fd, dst, bytes);
    ::close(fd);
    return n == static_cast<ssize_t>(bytes);
}

// Only a dead process can lose a role without explicitly releasing it. A server retires the
// request before dispatch, so a replacement never replays a call that could have mutated state.
static bool claim(ShmChannel* ch, std::atomic<uint64_t>& role) noexcept {
    const auto* h = ch->hdr();
    if (h->ready.load(std::memory_order_acquire) != 1 || h->magic != kShmMagic || h->version != kShmVersion ||
        std::memcmp(ch->identity, h->identity, sizeof(ch->identity)) != 0 ||
        (ch->owner >> 32) != static_cast<uint32_t>(::getpid())) return false;
    auto old = role.load(std::memory_order_acquire);
    if (old == ch->owner) return true;
    const auto pid = static_cast<pid_t>(old >> 32);
    if (old && (pid <= 0 || ::kill(pid, 0) == 0 || errno != ESRCH)) return false;
    return role.compare_exchange_strong(old, ch->owner, std::memory_order_acq_rel);
}

template<class Ready>
static bool await(std::atomic<uint32_t>& bell, Clock::time_point deadline, uint32_t spins, Ready ready) noexcept {
    spins = std::min(spins, 8192u);
    while (!ready()) {
        const auto now = Clock::now();
        if (now >= deadline) return false;
        if (spins) {
            --spins;
            cpu_relax();
            continue;
        }
        const auto armed = bell.fetch_or(kWaitBit, std::memory_order_seq_cst) | kWaitBit;
        if (ready()) return true;
        const auto left = std::chrono::duration_cast<std::chrono::microseconds>(deadline - now).count();
        shm_doorbell_wait(bell, armed, static_cast<uint32_t>(std::clamp<int64_t>(left, 1, kMaxDoorbellWaitUs)));
    }
    return true;
}

static void retire(ShmRingControl* ctrl) noexcept {
    ctrl->head.store(ctrl->head.load(std::memory_order_relaxed) + 1, std::memory_order_release);
    shm_doorbell_wake(ctrl->space);
}

static bool space(const ShmChannel* ch, ShmRingControl* ctrl, uint32_t len, uint32_t& offset) noexcept {
    const auto tail = ctrl->tail.load(std::memory_order_relaxed);
    const auto head = ctrl->head.load(std::memory_order_acquire);
    if (tail >= UINT32_MAX || tail - head >= ch->layout.ring_entries) return false;
    const uint64_t start = tail == head ? 0 : ctrl->arena_cursor.load(std::memory_order_relaxed);
    if ((start & 7u) || !arena_contains(ch->layout.arena_half_bytes, start, len)) return false;
    offset = static_cast<uint32_t>(start);
    return true;
}

static void publish(ShmChannel* ch, ShmRingControl* ctrl, RffiShmDescriptor* ring, RffiShmDescriptor d) noexcept {
    const auto tail = ctrl->tail.load(std::memory_order_relaxed);
    const auto end = (d.payload_off + d.payload_len + 7u) & ~7ull;
    ctrl->arena_cursor.store(end, std::memory_order_relaxed);
    d.payload_off = ticket(tail, static_cast<uint32_t>(d.payload_off));
    ring[tail & ch->layout.ring_mask] = d;
    ctrl->tail.store(tail + 1, std::memory_order_release);
    shm_doorbell_wake(ctrl->doorbell);
}

// The caller owns the client role through the copy or explicit release. An answer with a
// different expired deadline belongs to a retired call, even after a client process restart.
static int32_t exchange(ShmChannel* ch, uint32_t op, uint32_t offset, uint32_t length, uint32_t spins,
                        Clock::time_point deadline, RffiShmDescriptor& answer) noexcept {
    const auto left = std::chrono::duration_cast<std::chrono::nanoseconds>(deadline - Clock::now()).count();
    if (left <= 0) return -int32_t(RFFI_ERR_DEADLINE_PRE_SEND);
    const auto expires = utc_ns() + static_cast<uint64_t>(left);
    auto call = ch->hdr()->next_call_id.fetch_add(1, std::memory_order_relaxed);
    if (!call) call = ch->hdr()->next_call_id.fetch_add(1, std::memory_order_relaxed);
    publish(ch, ch->req_ctrl(), ch->req_ring(), {call, op, RFFI_KIND_ASK, length, offset, expires});
    auto* ctrl = ch->resp_ctrl();
    while (Clock::now() < deadline) {
        const auto head = ctrl->head.load(std::memory_order_relaxed);
        if (!await(ctrl->doorbell, deadline, spins, [&] { return ctrl->tail.load(std::memory_order_acquire) > head; })) break;
        answer = ch->resp_ring()[head & ch->layout.ring_mask];
        const bool valid = valid_slice(ch, answer, head) && answer.flags_kind == RFFI_KIND_ANSWER &&
            answer.op_id_or_status <= INT32_MAX && answer.deadline_ns != 0;
        if (!valid || answer.call_id != call || answer.deadline_ns != expires) {
            retire(ctrl);
            if (valid && (answer.deadline_ns <= utc_ns() || int32_t(call - answer.call_id) > 0)) continue;
            return -int32_t(RFFI_ERR_CONTRACT_DRIFT);
        }
        if (Clock::now() >= deadline || answer.op_id_or_status != RFFI_OK) {
            retire(ctrl);
            return Clock::now() >= deadline ? -int32_t(RFFI_ERR_TIMEOUT) : -int32_t(answer.op_id_or_status);
        }
        answer.payload_off = static_cast<uint32_t>(answer.payload_off);
        return static_cast<int32_t>(answer.payload_len);
    }
    return -int32_t(RFFI_ERR_TIMEOUT);
}

// The descriptor stays private until the header and both rings have been initialized.
static int anonymous_region(const char* label, size_t size) {
#if defined(__ANDROID__)
    void* library = ::dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
    if (!library) return -1;
    using Create = int (*)(const char*, size_t);
    auto create = reinterpret_cast<Create>(::dlsym(library, "ASharedMemory_create"));
    int fd = create ? create(label, size) : -1;
    ::dlclose(library);
    return fd;
#else
#if defined(__linux__) && defined(SYS_memfd_create)
    int fd = static_cast<int>(::syscall(SYS_memfd_create, label, 3u /* MFD_CLOEXEC | MFD_ALLOW_SEALING */));
#else
    (void)label;
    const auto* temp = std::getenv("TMPDIR");
    std::string pattern = std::string(temp && *temp ? temp : "/tmp") + "/rffi-XXXXXX";
    int fd = ::mkstemp(pattern.data());
    if (fd >= 0 && ::unlink(pattern.c_str()) != 0) {
        ::close(fd);
        return -1;
    }
#endif
    if (fd >= 0 && (::fcntl(fd, F_SETFD, FD_CLOEXEC) < 0 || ::fchmod(fd, S_IRUSR | S_IWUSR) != 0 ||
                    ::ftruncate(fd, static_cast<off_t>(size)) != 0)) {
        ::close(fd);
        return -1;
    }
#if defined(__linux__) && defined(F_ADD_SEALS)
    if (fd >= 0 && ::fcntl(fd, F_ADD_SEALS, F_SEAL_GROW | F_SEAL_SHRINK | F_SEAL_SEAL) < 0) {
        ::close(fd);
        return -1;
    }
#endif
    return fd;
#endif
}

static size_t region_size(int fd, bool descriptor) noexcept {
#if defined(__ANDROID__)
    if (descriptor) {
        void* library = ::dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
        if (!library) return 0;
        using Size = size_t (*)(int);
        auto size = reinterpret_cast<Size>(::dlsym(library, "ASharedMemory_getSize"));
        const auto bytes = size ? size(fd) : 0;
        ::dlclose(library);
        if (bytes && bytes != SIZE_MAX) return bytes;
    }
#endif
    struct stat st{};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size < 0 ||
        static_cast<uint64_t>(st.st_size) > UINT32_MAX) return 0;
    if (st.st_uid != ::geteuid() || (st.st_mode & (S_IRWXG | S_IRWXO)) != 0) return 0;
    if (st.st_nlink != (descriptor ? 0u : 1u)) return 0;
    return static_cast<size_t>(st.st_size);
}

static ShmChannel* open_shm_file(const char* name, bool create, uint32_t ring_entries, uint32_t arena_bytes,
                                 bool descriptor = false, int original = -1) noexcept try {
    if (!name || !name[0]) return nullptr;
    auto owner = std::make_unique<ShmChannel>();
    uint32_t nonce = 0;
    if (!entropy(&nonce, sizeof(nonce))) return nullptr;
    owner->owner = (uint64_t(::getpid()) << 32) | nonce;
    if (create && !entropy(owner->identity, sizeof(owner->identity))) return nullptr;
    std::string path = descriptor ? "" : name;
    if (!descriptor && (path.find('/') == std::string::npos || (path[0] == '/' && path.find('/', 1) == std::string::npos))) {
        std::string clean = (path[0] == '/') ? path.substr(1) : path;
        path = "/tmp/rffi_shm_" + clean + ".bin";
    }

    int fd = -1;
    size_t total_size = 0;

    if (create) {
        if (ring_entries < 16u || ring_entries > 65536u || (ring_entries & (ring_entries - 1u)) != 0u ||
            arena_bytes < 65536u || arena_bytes > 64u * 1024u * 1024u) return nullptr;
        const uint64_t half = align_128(arena_bytes / 2u);
        const uint64_t ring_bytes = static_cast<uint64_t>(ring_entries) * sizeof(RffiShmDescriptor);
        const uint64_t req_ring_off = align_128(kControlEnd);
        const uint64_t resp_ring_off = align_128(req_ring_off + ring_bytes);
        const uint64_t req_arena_off = align_128(resp_ring_off + ring_bytes);
        const uint64_t resp_arena_off = align_128(req_arena_off + half);
        if (resp_arena_off + half > UINT32_MAX) return nullptr;
        total_size = static_cast<size_t>(resp_arena_off + half);

        /* A new private file only: an existing file or a planted symlink at this path is refused, never reused. */
        fd = descriptor ? anonymous_region(name, total_size)
                        : ::open(path.c_str(), O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, S_IRUSR | S_IWUSR);
        if (fd < 0) return nullptr;
        void* mem = MAP_FAILED;
        if (descriptor || ::ftruncate(fd, static_cast<off_t>(total_size)) == 0) {
            mem = ::mmap(nullptr, total_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        }
        if (mem == MAP_FAILED) {
            ::close(fd);
            if (!descriptor) ::unlink(path.c_str());
            return nullptr;
        }
        auto* base = static_cast<uint8_t*>(mem);
        std::memset(base, 0, req_arena_off); /* zero header + rings (avoid faulting entire multi-MB arena eagerly) */

        auto* h = new (base) ShmHeaderV2{};
        new (base + kReqControl) ShmRingControl{};
        new (base + kRespControl) ShmRingControl{};
        std::memcpy(h->identity, owner->identity, sizeof(h->identity));
        h->magic = kShmMagic;
        h->version = kShmVersion;
        h->ring_entries = ring_entries;
        h->ring_mask = ring_entries - 1u;
        h->ring_req_off = req_ring_off;
        h->ring_resp_off = resp_ring_off;
        h->req_arena_off = req_arena_off;
        h->resp_arena_off = resp_arena_off;
        h->arena_half_bytes = half;
        h->total_shm_bytes = static_cast<uint32_t>(total_size);
        h->next_call_id.store(1u, std::memory_order_relaxed);
        h->ready.store(1u, std::memory_order_release);

        auto* ch = owner.release();
        ch->path = std::move(path);
        ch->fd = fd;
        ch->base = base;
        ch->mapped_size = total_size;
        ch->is_creator = true;
        ch->layout = read_layout(*h);
        return ch;
    } else {
        fd = descriptor ? ::fcntl(original, F_DUPFD_CLOEXEC, 0) : ::open(path.c_str(), O_RDWR | O_NOFOLLOW | O_CLOEXEC);
        if (fd < 0) return nullptr;
        total_size = region_size(fd, descriptor);
        if (total_size < kControlEnd || total_size > 64u * 1024u * 1024u + 131072u * sizeof(RffiShmDescriptor) + align_128(kControlEnd)) {
            ::close(fd);
            return nullptr;
        }
        void* mem = ::mmap(nullptr, total_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        if (mem == MAP_FAILED) {
            ::close(fd);
            return nullptr;
        }
        auto* base = static_cast<uint8_t*>(mem);
        auto* h = reinterpret_cast<ShmHeaderV2*>(base);
        const auto ready = h->ready.load(std::memory_order_acquire);
        const ShmLayout layout = read_layout(*h);
        std::memcpy(owner->identity, h->identity, sizeof(h->identity));
        if (ready != 1 || !(owner->identity[0] | owner->identity[1]) || h->magic != kShmMagic || h->version != kShmVersion || !layout.valid(total_size)) {
            ::munmap(mem, total_size);
            ::close(fd);
            return nullptr;
        }
        auto* ch = owner.release();
        ch->path = std::move(path);
        ch->fd = fd;
        ch->base = base;
        ch->mapped_size = total_size;
        ch->is_creator = false;
        ch->layout = layout;
        return ch;
    }
} catch (...) {
    return nullptr;
}

static bool private_peer(int socket) noexcept {
#if defined(__APPLE__)
    uid_t uid;
    gid_t gid;
    return ::getpeereid(socket, &uid, &gid) == 0 && uid == ::geteuid();
#elif defined(__linux__)
    struct ucred cred{};
    socklen_t size = sizeof(cred);
    return ::getsockopt(socket, SOL_SOCKET, SO_PEERCRED, &cred, &size) == 0 && size == sizeof(cred) &&
           cred.uid == ::geteuid();
#else
    return false;
#endif
}

int shm_send_fd_unix(int unix_sock_fd, int fd_to_send) noexcept {
    if (!private_peer(unix_sock_fd)) return -1;
    struct msghdr msg{};
    char buf[1] = {'R'};
    struct iovec io{buf, 1};
    union {
        char cmsgbuf[CMSG_SPACE(sizeof(int))];
        struct cmsghdr align;
    } u{};
    msg.msg_iov = &io;
    msg.msg_iovlen = 1;
    msg.msg_control = u.cmsgbuf;
    msg.msg_controllen = sizeof(u.cmsgbuf);
    struct cmsghdr* cmsg = CMSG_FIRSTHDR(&msg);
    cmsg->cmsg_level = SOL_SOCKET;
    cmsg->cmsg_type = SCM_RIGHTS;
    cmsg->cmsg_len = CMSG_LEN(sizeof(int));
    std::memcpy(CMSG_DATA(cmsg), &fd_to_send, sizeof(int));
    return (::sendmsg(unix_sock_fd, &msg, 0) == 1) ? 0 : -1;
}

int shm_recv_fd_unix(int unix_sock_fd) noexcept {
    if (!private_peer(unix_sock_fd)) return -1;
    struct msghdr msg{};
    char buf[1] = {0};
    struct iovec io{buf, 1};
    union {
        char cmsgbuf[CMSG_SPACE(sizeof(int) * 8)];
        struct cmsghdr align;
    } u{};
    msg.msg_iov = &io;
    msg.msg_iovlen = 1;
    msg.msg_control = u.cmsgbuf;
    msg.msg_controllen = sizeof(u.cmsgbuf);
#ifdef MSG_CMSG_CLOEXEC
    constexpr int flags = MSG_CMSG_CLOEXEC;
#else
    constexpr int flags = 0;
#endif
    const ssize_t bytes = ::recvmsg(unix_sock_fd, &msg, flags);
    if (bytes < 0) return -1;
    const size_t control_bytes = std::min<size_t>(msg.msg_controllen, sizeof(u.cmsgbuf));
    msg.msg_controllen = static_cast<socklen_t>(control_bytes);
    bool valid = bytes == 1 && buf[0] == 'R' && !(msg.msg_flags & (MSG_CTRUNC | MSG_TRUNC));
    int fd = -1;
    for (auto* cmsg = CMSG_FIRSTHDR(&msg); cmsg; ) {
        const size_t offset_in_control = static_cast<size_t>(reinterpret_cast<char*>(cmsg) - u.cmsgbuf);
        const size_t remaining = control_bytes - offset_in_control;
        if (remaining < sizeof(struct cmsghdr)) {
            valid = false;
            break;
        }
        const size_t cmsg_len = static_cast<size_t>(cmsg->cmsg_len);
        if (cmsg->cmsg_level != SOL_SOCKET || cmsg->cmsg_type != SCM_RIGHTS || cmsg_len < CMSG_LEN(0)) {
            valid = false;
        } else if (remaining < CMSG_LEN(0)) {
            valid = false;
            break;
        } else {
            const size_t declared = cmsg_len - CMSG_LEN(0);
            const size_t length = std::min(declared, remaining - CMSG_LEN(0));
            if (declared != sizeof(int) || length != declared) valid = false;
            for (size_t offset = 0; offset + sizeof(int) <= length; offset += sizeof(int)) {
                int received = -1;
                std::memcpy(&received, CMSG_DATA(cmsg) + offset, sizeof(received));
                if (fd < 0) {
                    fd = received;
                } else {
                    ::close(received);
                    valid = false;
                }
            }
        }
        if (cmsg_len < CMSG_LEN(0)) {
            valid = false;
            break;
        }
        const size_t step = CMSG_SPACE(cmsg_len - CMSG_LEN(0));
        if (step < sizeof(struct cmsghdr) || step > remaining || remaining - step < sizeof(struct cmsghdr)) {
            break;
        }
        cmsg = CMSG_NXTHDR(&msg, cmsg);
    }
    if (fd < 0) return -1;
    if (!valid || ::fcntl(fd, F_SETFD, FD_CLOEXEC) < 0) {
        ::close(fd);
        return -1;
    }
    return fd;
}

} // namespace reaktor::ffi

extern "C" {

rffi_shm_channel_t* rffi_shm_create(const char* name, uint32_t ring_entries_pow2, uint32_t arena_bytes) {
    return reinterpret_cast<rffi_shm_channel_t*>(reaktor::ffi::open_shm_file(name, true, ring_entries_pow2, arena_bytes));
}

rffi_shm_channel_t* rffi_shm_attach(const char* name) {
    return reinterpret_cast<rffi_shm_channel_t*>(reaktor::ffi::open_shm_file(name, false, 0, 0));
}

rffi_shm_channel_t* rffi_shm_create_fd(const char* label, uint32_t entries, uint32_t bytes, int* out_fd) {
    if (out_fd) *out_fd = -1;
    auto* channel = reaktor::ffi::open_shm_file(label, true, entries, bytes, true);
    if (channel && out_fd) *out_fd = channel->fd;
    return reinterpret_cast<rffi_shm_channel_t*>(channel);
}

rffi_shm_channel_t* rffi_shm_attach_fd(int fd) {
    if (fd < 0) return nullptr;
    return reinterpret_cast<rffi_shm_channel_t*>(reaktor::ffi::open_shm_file("fd", false, 0, 0, true, fd));
}

int rffi_shm_identity(const rffi_shm_channel_t* channel, uint8_t identity[16]) {
    auto* ch = reinterpret_cast<const reaktor::ffi::ShmChannel*>(channel);
    if (!ch || !identity) return -1;
    std::memcpy(identity, ch->identity, 16);
    return 0;
}

rffi_shm_channel_t* rffi_shm_attach_fd_verified(int fd, const uint8_t identity[16]) {
    if (!identity) return nullptr;
    auto* channel = rffi_shm_attach_fd(fd);
    uint8_t actual[16];
    if (rffi_shm_identity(channel, actual) || std::memcmp(actual, identity, 16)) {
        rffi_shm_close(channel, 0);
        return nullptr;
    }
    return channel;
}

int rffi_shm_get_fd(const rffi_shm_channel_t* channel) {
    auto* ch = reinterpret_cast<const reaktor::ffi::ShmChannel*>(channel);
    return ch ? ch->fd : -1;
}

uint8_t* rffi_shm_base_ptr(const rffi_shm_channel_t* channel, size_t* out_size) {
    auto* ch = reinterpret_cast<const reaktor::ffi::ShmChannel*>(channel);
    if (out_size) *out_size = ch ? ch->mapped_size : 0;
    return ch ? ch->base : nullptr;
}

int rffi_shm_send_fd(int socket, int fd) { return reaktor::ffi::shm_send_fd_unix(socket, fd); }
int rffi_shm_recv_fd(int socket) { return reaktor::ffi::shm_recv_fd_unix(socket); }

void rffi_shm_set_timeout_ms(rffi_shm_channel_t* ch_ptr, uint32_t timeout_ms) {
    auto* ch = reinterpret_cast<reaktor::ffi::ShmChannel*>(ch_ptr);
    if (!ch) return;
    ch->timeout_ns = timeout_ms ? static_cast<uint64_t>(timeout_ms) * 1'000'000ull : reaktor::ffi::kShmDefaultTimeoutNs;
}

void rffi_shm_close(rffi_shm_channel_t* ch_ptr, int unlink_file) {
    auto* ch = reinterpret_cast<reaktor::ffi::ShmChannel*>(ch_ptr);
    if (!ch) return;
    const bool owner = (ch->owner >> 32) == static_cast<uint32_t>(::getpid());
    if (ch->base && owner) {
        if (ch->borrowed) reaktor::ffi::retire(ch->resp_ctrl());
        auto client = ch->owner, server = ch->owner;
        ch->hdr()->client_owner.compare_exchange_strong(client, 0);
        ch->hdr()->server_owner.compare_exchange_strong(server, 0);
    }
    if (ch->base) ::munmap(ch->base, ch->mapped_size);
    if (owner && unlink_file && ch->is_creator && !ch->path.empty()) {
        struct stat opened{}, current{};
        if (::fstat(ch->fd, &opened) == 0 && ::lstat(ch->path.c_str(), &current) == 0 &&
            opened.st_dev == current.st_dev && opened.st_ino == current.st_ino) ::unlink(ch->path.c_str());
    }
    if (ch->fd >= 0) ::close(ch->fd);
    delete ch;
}

int32_t rffi_shm_call(rffi_shm_channel_t* ptr, uint32_t op, const uint8_t* req, uint32_t len,
                      uint8_t* resp, uint32_t cap, uint32_t spins) {
    auto* ch = reinterpret_cast<reaktor::ffi::ShmChannel*>(ptr);
    return rffi_shm_call_timeout(ptr, op, req, len, resp, cap, spins, ch ? ch->timeout_ns.load() : 0);
}

int32_t rffi_shm_call_timeout(rffi_shm_channel_t* ptr, uint32_t op, const uint8_t* req, uint32_t len,
                              uint8_t* resp, uint32_t cap, uint32_t spins, uint64_t timeout_ns) {
    using namespace reaktor::ffi;
    auto* ch = reinterpret_cast<ShmChannel*>(ptr);
    if (!ch || !ch->base || len > RFFI_MAX_CALL_BYTES || cap > RFFI_MAX_CALL_BYTES ||
        (len && !req) || (cap && !resp)) return -int32_t(RFFI_ERR_INVALID_ARG);
    if (len > ch->layout.arena_half_bytes) return -int32_t(RFFI_ERR_BUFFER_TOO_SMALL);
    const auto deadline = deadline_of(timeout_ns);
    std::unique_lock lock(ch->client_mu, std::defer_lock);
    if (!timeout_ns || !lock.try_lock_until(deadline)) return -int32_t(RFFI_ERR_DEADLINE_PRE_SEND);
    if (ch->loan || ch->borrowed || !claim(ch, ch->hdr()->client_owner)) return -int32_t(RFFI_ERR_BACKPRESSURED);
    uint32_t offset = 0;
    auto* ctrl = ch->req_ctrl();
    if (ctrl->tail.load() >= UINT32_MAX) return -int32_t(RFFI_ERR_CLOSED);
    if (!await(ctrl->space, deadline, spins, [&] { return space(ch, ctrl, len, offset); })) {
        return -int32_t(RFFI_ERR_DEADLINE_PRE_SEND);
    }
    if (len) std::memcpy(ch->req_arena() + offset, req, len);
    RffiShmDescriptor answer{};
    const auto result = exchange(ch, op, offset, len, spins, deadline, answer);
    if (result < 0) return result;
    if (answer.payload_len && answer.payload_len <= cap) {
        std::memcpy(resp, ch->resp_arena() + answer.payload_off, answer.payload_len);
    }
    retire(ch->resp_ctrl());
    return answer.payload_len <= cap ? result : -int32_t(RFFI_ERR_BUFFER_TOO_SMALL);
}

int32_t rffi_shm_serve_once(rffi_shm_channel_t* ptr, uint64_t runtime, uint32_t spins, uint32_t sleep_us) {
    using namespace reaktor::ffi;
    auto* ch = reinterpret_cast<ShmChannel*>(ptr);
    if (!ch || !ch->base) return -int32_t(RFFI_ERR_INVALID_ARG);
    std::unique_lock lock(ch->server_mu, std::try_to_lock);
    if (!lock.owns_lock() || !claim(ch, ch->hdr()->server_owner)) return -int32_t(RFFI_ERR_BACKPRESSURED);
    auto* input = ch->req_ctrl();
    auto* output = ch->resp_ctrl();
    const auto head = input->head.load(std::memory_order_relaxed);
    const auto until = Clock::now() + std::chrono::microseconds(sleep_us);
    if (!await(input->doorbell, until, spins, [&] { return input->tail.load(std::memory_order_acquire) > head; })) {
        return 0;
    }
    const auto req = ch->req_ring()[head & ch->layout.ring_mask];
    const bool valid = valid_slice(ch, req, head) && req.flags_kind == RFFI_KIND_ASK && req.deadline_ns != 0;
    const auto now = utc_ns();
    auto& copy = ch->request_copy;
    uint32_t status = RFFI_ERR_CONTRACT_DRIFT;
    if (valid && req.deadline_ns > now) {
        try {
            copy.resize(req.payload_len);
            if (req.payload_len) std::memcpy(copy.data(), ch->req_arena() + uint32_t(req.payload_off), copy.size());
            status = RFFI_OK;
        } catch (...) {
            status = RFFI_ERR_UNAVAILABLE;
        }
    }
    retire(input);
    if (valid && req.deadline_ns <= now) return 1;
    const auto budget = ch->timeout_ns.load();
    const auto deadline = deadline_of(valid ? std::min(budget, req.deadline_ns - now) : budget);
    const auto capacity = status == RFFI_OK ? ch->layout.arena_half_bytes : 0u;
    uint32_t offset = 0;
    if (output->tail.load() >= UINT32_MAX) return -int32_t(RFFI_ERR_CLOSED);
    if (!await(output->space, deadline, spins, [&] { return space(ch, output, capacity, offset); })) {
        return -int32_t(RFFI_ERR_TIMEOUT);
    }
    uint32_t written = 0;
    if (status == RFFI_OK) {
        if (utc_ns() >= req.deadline_ns) return 1;
        status = rffi_call_sync(runtime, req.op_id_or_status, copy.empty() ? nullptr : copy.data(),
                                req.payload_len, ch->resp_arena() + offset, capacity, &written);
        if (written > capacity) status = RFFI_ERR_BUFFER_TOO_SMALL;
        if (utc_ns() >= req.deadline_ns) return 1;
    }
    publish(ch, output, ch->resp_ring(), {req.call_id, status, RFFI_KIND_ANSWER,
            status == RFFI_OK ? written : 0u, offset, req.deadline_ns});
    return 1;
}

uint8_t* rffi_shm_loan_req(rffi_shm_channel_t* ptr, uint32_t len, uint64_t* token) {
    using namespace reaktor::ffi;
    if (token) *token = 0;
    auto* ch = reinterpret_cast<ShmChannel*>(ptr);
    if (!ch || !ch->base || !token || len > ch->layout.arena_half_bytes) return nullptr;
    std::lock_guard lock(ch->client_mu);
    uint32_t offset = 0;
    if (ch->loan || ch->borrowed || !claim(ch, ch->hdr()->client_owner) ||
        !space(ch, ch->req_ctrl(), len, offset)) return nullptr;
    auto& generation = ch->hdr()->next_loan;
    if (generation.load() >= UINT32_MAX) return nullptr;
    *token = ch->loan = ticket(generation.fetch_add(1), offset);
    ch->loan_size = len;
    return ch->req_arena() + offset;
}

int32_t rffi_shm_submit_borrow(rffi_shm_channel_t* ptr, uint32_t op, uint64_t token, uint32_t len,
                               const uint8_t** data, uint32_t* size, uint32_t spins) {
    using namespace reaktor::ffi;
    if (data) *data = nullptr;
    if (size) *size = 0;
    auto* ch = reinterpret_cast<ShmChannel*>(ptr);
    if (!ch || !ch->base || !data || !size || !token) return -int32_t(RFFI_ERR_INVALID_ARG);
    std::lock_guard lock(ch->client_mu);
    if (ch->loan != token || ch->loan_size != len) return -int32_t(RFFI_ERR_INVALID_ARG);
    ch->loan = 0;
    if (!claim(ch, ch->hdr()->client_owner)) return -int32_t(RFFI_ERR_CLOSED);
    RffiShmDescriptor answer{};
    const auto result = exchange(ch, op, uint32_t(token), len, spins, deadline_of(ch->timeout_ns.load()), answer);
    if (result < 0) return result;
    ch->borrowed = token;
    *data = ch->resp_arena() + answer.payload_off;
    *size = answer.payload_len;
    return result;
}

int32_t rffi_shm_release(rffi_shm_channel_t* ptr, uint64_t token) {
    using namespace reaktor::ffi;
    auto* ch = reinterpret_cast<ShmChannel*>(ptr);
    if (!ch || !token) return -int32_t(RFFI_ERR_INVALID_ARG);
    std::lock_guard lock(ch->client_mu);
    if ((ch->owner >> 32) != static_cast<uint32_t>(::getpid())) return -int32_t(RFFI_ERR_CLOSED);
    if (ch->loan == token) {
        ch->loan = 0;
    } else if (ch->borrowed == token) {
        retire(ch->resp_ctrl());
        ch->borrowed = 0;
    } else {
        return -int32_t(RFFI_ERR_INVALID_ARG);
    }
    return 0;
}

void rffi_shm_wake_doorbell(void* addr) {
    if (addr) reaktor::ffi::shm_doorbell_wake(*static_cast<std::atomic<uint32_t>*>(addr));
}

void rffi_shm_wait_doorbell(void* addr, uint32_t observed, uint32_t timeout_us) {
    if (addr && timeout_us) reaktor::ffi::shm_doorbell_wait(*static_cast<std::atomic<uint32_t>*>(addr), observed, timeout_us);
}

} // extern "C"
