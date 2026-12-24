#pragma once

#include "reaktor_struct/spec.hpp"

#include <algorithm>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <stdexcept>
#include <memory>
#if defined(__APPLE__)
#include <os/lock.h>
#else
#include <mutex>
#endif
#include <vector>

namespace reaktor::struct_v4 {

class SharedBlock {
public:
    explicit SharedBlock(std::vector<uint8_t> initial_bytes);

    size_t size() const noexcept { return bytes_.size(); }
    const uint8_t* raw_bytes() const noexcept { return bytes_.data(); }

    template <typename Fn>
    void write_section(uint64_t offset, uint64_t len, Fn&& fn) {
        WriterLockGuard lk(writer_mu_);
        const auto [s0, s1] = stripe_range(offset, len);
        StripeWriteGuard guard(*this, s0, s1);
        fn(bytes_.data());
    }

    template <typename Fn>
    auto read_section(uint64_t offset, uint64_t len, Fn&& fn) const {
        const auto [s0, s1] = stripe_range(offset, len);
        for (;;) {
            if (s0 == s1) {
                uint64_t v1 = stripe_seq(s0).load(std::memory_order_acquire);
                if (v1 & 1ULL) {
                    seqlock_cpu_relax();
                    continue;
                }
                auto res = fn(bytes_.data());
                std::atomic_thread_fence(std::memory_order_acquire);
                uint64_t v2 = stripe_seq(s0).load(std::memory_order_acquire);
                if (v1 == v2) return res;
                seqlock_cpu_relax();
            } else {
                std::vector<uint64_t> before(s1 - s0 + 1);
                bool dirty = false;
                for (size_t s = s0; s <= s1; ++s) {
                    uint64_t v = stripe_seq(s).load(std::memory_order_acquire);
                    if (v & 1ULL) { dirty = true; break; }
                    before[s - s0] = v;
                }
                if (dirty) {
                    seqlock_cpu_relax();
                    continue;
                }
                auto res = fn(bytes_.data());
                std::atomic_thread_fence(std::memory_order_acquire);
                bool ok = true;
                for (size_t s = s0; s <= s1; ++s) {
                    if (stripe_seq(s).load(std::memory_order_acquire) != before[s - s0]) {
                        ok = false; break;
                    }
                }
                if (ok) return res;
                seqlock_cpu_relax();
            }
        }
    }

    static uint64_t atomic_load_u64(const uint8_t* ptr) noexcept {
        // Section versions protect the complete value. Wire offsets need not be word-aligned.
        uint64_t value;
        atomic_load_bytes(ptr, reinterpret_cast<uint8_t*>(&value), sizeof(value));
        return value;
    }
    static void atomic_store_u64(uint8_t* ptr, uint64_t v) noexcept {
        atomic_store_bytes(ptr, reinterpret_cast<const uint8_t*>(&v), sizeof(v));
    }
    static void atomic_load_bytes(const uint8_t* ptr, uint8_t* dst, size_t len) noexcept {
        uint8_t* p = const_cast<uint8_t*>(ptr);
        for (size_t i = 0; i < len; ++i) {
            dst[i] = std::atomic_ref<uint8_t>(p[i]).load(std::memory_order_relaxed);
        }
    }
    static void atomic_store_bytes(uint8_t* ptr, const uint8_t* src, size_t len) noexcept {
        for (size_t i = 0; i < len; ++i) {
            std::atomic_ref<uint8_t>(ptr[i]).store(src[i], std::memory_order_relaxed);
        }
    }

private:
    struct alignas(128) StripeSlot {
        std::atomic<uint64_t> seq{0};
    };
    struct StripeWriteGuard {
        SharedBlock& owner;
        size_t s0;
        size_t s1;

        StripeWriteGuard(SharedBlock& block, size_t first, size_t last) noexcept
            : owner(block), s0(first), s1(last) {
            for (size_t s = s0; s <= s1; ++s) {
                uint64_t v = owner.stripe_seq(s).load(std::memory_order_relaxed);
                owner.stripe_seq(s).store(v + 1, std::memory_order_release);
            }
            std::atomic_thread_fence(std::memory_order_release);
        }

        ~StripeWriteGuard() noexcept {
            std::atomic_thread_fence(std::memory_order_release);
            for (size_t s = s0; s <= s1; ++s) {
                uint64_t v = owner.stripe_seq(s).load(std::memory_order_relaxed);
                owner.stripe_seq(s).store(v + 1, std::memory_order_release);
            }
        }

        StripeWriteGuard(const StripeWriteGuard&) = delete;
        StripeWriteGuard& operator=(const StripeWriteGuard&) = delete;
    };

    std::pair<size_t, size_t> stripe_range(uint64_t offset, uint64_t len) const {
        if (offset > bytes_.size() || len > bytes_.size() - offset) throw std::out_of_range("SharedBlock range");
        const auto first = std::min<size_t>(offset / spec::SEQLOCK_STRIPE_BYTES, stripe_count_ - 1);
        const auto last = len ? static_cast<size_t>((offset + len - 1) / spec::SEQLOCK_STRIPE_BYTES) : first;
        return {first, last};
    }

    std::atomic<uint64_t>& stripe_seq(size_t idx) noexcept { return stripes_[idx].seq; }
    const std::atomic<uint64_t>& stripe_seq(size_t idx) const noexcept { return stripes_[idx].seq; }

    static inline void seqlock_cpu_relax() noexcept {
#if defined(__aarch64__) || defined(_M_ARM64)
        asm volatile("yield" ::: "memory");
#elif defined(__x86_64__) || defined(_M_X64)
        asm volatile("pause" ::: "memory");
#else
        std::atomic_signal_fence(std::memory_order_seq_cst);
#endif
    }

#if defined(__APPLE__)
    struct WriterLockGuard {
        os_unfair_lock& lock_;
        explicit WriterLockGuard(os_unfair_lock& lock) noexcept : lock_(lock) { os_unfair_lock_lock(&lock_); }
        ~WriterLockGuard() noexcept { os_unfair_lock_unlock(&lock_); }
        WriterLockGuard(const WriterLockGuard&) = delete;
        WriterLockGuard& operator=(const WriterLockGuard&) = delete;
    };
    mutable os_unfair_lock writer_mu_ = OS_UNFAIR_LOCK_INIT;
#else
    using WriterLockGuard = std::lock_guard<std::mutex>;
    mutable std::mutex writer_mu_;
#endif

    std::vector<uint8_t> bytes_;
    size_t stripe_count_ = 1;
    std::unique_ptr<StripeSlot[]> stripes_;
};

} // namespace reaktor::struct_v4
