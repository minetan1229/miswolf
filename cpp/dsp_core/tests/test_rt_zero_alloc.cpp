#include "miswolf/frame_frontend.h"

#include <atomic>
#include <cmath>
#include <cstdlib>
#include <iostream>
#include <new>
#include <vector>

namespace {

std::atomic<bool> g_count_allocs{false};
std::atomic<uint64_t> g_alloc_calls{0};

}  // namespace

void* operator new(std::size_t size) {
    if (g_count_allocs.load(std::memory_order_relaxed)) {
        g_alloc_calls.fetch_add(1, std::memory_order_relaxed);
    }
    void* p = std::malloc(size == 0 ? 1 : size);
    if (!p) {
        throw std::bad_alloc();
    }
    return p;
}

void* operator new[](std::size_t size) {
    return ::operator new(size);
}

void operator delete(void* p) noexcept {
    std::free(p);
}

void operator delete[](void* p) noexcept {
    std::free(p);
}

void operator delete(void* p, std::size_t) noexcept {
    std::free(p);
}

void operator delete[](void* p, std::size_t) noexcept {
    std::free(p);
}

int main() {
    using namespace miswolf;
    RealtimePitchTracker tracker;
    tracker.init();

    std::vector<float> frame(kFrameSizeSamples, 0.0f);
    constexpr double kPi = 3.14159265358979323846;
    for (size_t n = 0; n < kFrameSizeSamples; ++n) {
        frame[n] = static_cast<float>(0.4 * std::sin(2.0 * kPi * 440.0 * static_cast<double>(n) / 48000.0));
    }

    RealtimePitchFrame out{};
    g_alloc_calls.store(0, std::memory_order_seq_cst);
    g_count_allocs.store(true, std::memory_order_seq_cst);

    for (int i = 0; i < 500; ++i) {
        tracker.process_frame(frame.data(), false, &out);
    }

    g_count_allocs.store(false, std::memory_order_seq_cst);
    const uint64_t calls = g_alloc_calls.load(std::memory_order_seq_cst);
    if (calls != 0u) {
        std::cerr << "[FAIL] test_rt_zero_alloc: detected " << calls
                  << " heap allocations in RealtimePitchTracker::process_frame()\n";
        return 1;
    }
    if ((out.flags & FLAG_VOICED) == 0u || std::fabs(out.smoothed_f0_midi - 69.0f) > 0.1f) {
        std::cerr << "[FAIL] test_rt_zero_alloc: unexpected pitch output " << out.smoothed_f0_midi << "\n";
        return 1;
    }
    std::cout << "[PASS] test_rt_zero_alloc (0 allocations over 500 RT frames, f0_midi="
              << out.smoothed_f0_midi << ")\n";
    return 0;
}
