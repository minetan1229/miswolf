#ifndef MISWOLF_SPSC_RING_BUFFER_H
#define MISWOLF_SPSC_RING_BUFFER_H

#include <algorithm>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <type_traits>

namespace miswolf {

// Lock-free Single-Producer Single-Consumer ring buffer (C++17 acquire/release, TSan-clean).
template <typename T, size_t Capacity>
class SpscRingBuffer {
    static_assert((Capacity & (Capacity - 1)) == 0 && Capacity >= 2, "Capacity must be a power of 2");
    static_assert(std::is_trivially_copyable_v<T>, "T must be trivially copyable");
    static_assert(std::atomic<uint64_t>::is_always_lock_free,
                  "SpscRingBuffer requires lock-free 64-bit atomics for real-time safety");

public:
    static constexpr size_t kMask = Capacity - 1;

    SpscRingBuffer() noexcept = default;

    // Must only be called when both producer and consumer are quiescent (stopped/joined).
    void reset() noexcept {
        write_pos_.store(0, std::memory_order_relaxed);
        read_pos_.store(0, std::memory_order_relaxed);
    }

    size_t available_read() const noexcept {
        const uint64_t w = write_pos_.load(std::memory_order_acquire);
        const uint64_t r = read_pos_.load(std::memory_order_relaxed);
        return static_cast<size_t>(w - r);
    }

    size_t available_write() const noexcept {
        const uint64_t w = write_pos_.load(std::memory_order_relaxed);
        const uint64_t r = read_pos_.load(std::memory_order_acquire);
        return Capacity - static_cast<size_t>(w - r);
    }

    uint64_t write_cursor() const noexcept {
        return write_pos_.load(std::memory_order_relaxed);
    }

    size_t push(const T* src, size_t count) noexcept {
        if (src == nullptr || count == 0) {
            return 0;
        }
        const uint64_t w = write_pos_.load(std::memory_order_relaxed);
        const uint64_t r = read_pos_.load(std::memory_order_acquire);
        const size_t free_space = Capacity - static_cast<size_t>(w - r);
        const size_t to_write = std::min(count, free_space);
        if (to_write == 0) {
            return 0;
        }
        const size_t idx = static_cast<size_t>(w & kMask);
        const size_t first = std::min(to_write, Capacity - idx);
        std::memcpy(&buffer_[idx], src, first * sizeof(T));
        if (to_write > first) {
            std::memcpy(&buffer_[0], src + first, (to_write - first) * sizeof(T));
        }
        write_pos_.store(w + to_write, std::memory_order_release);
        return to_write;
    }

    size_t pop(T* dst, size_t count) noexcept {
        if (dst == nullptr || count == 0) {
            return 0;
        }
        const uint64_t w = write_pos_.load(std::memory_order_acquire);
        const uint64_t r = read_pos_.load(std::memory_order_relaxed);
        const size_t avail = static_cast<size_t>(w - r);
        const size_t to_read = std::min(count, avail);
        if (to_read == 0) {
            return 0;
        }
        const size_t idx = static_cast<size_t>(r & kMask);
        const size_t first = std::min(to_read, Capacity - idx);
        std::memcpy(dst, &buffer_[idx], first * sizeof(T));
        if (to_read > first) {
            std::memcpy(dst + first, &buffer_[0], (to_read - first) * sizeof(T));
        }
        read_pos_.store(r + to_read, std::memory_order_release);
        return to_read;
    }

private:
    alignas(64) std::atomic<uint64_t> write_pos_{0};
    alignas(64) std::atomic<uint64_t> read_pos_{0};
    alignas(64) T buffer_[Capacity]{};
};

}  // namespace miswolf

#endif  // MISWOLF_SPSC_RING_BUFFER_H
