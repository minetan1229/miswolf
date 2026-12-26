#include "miswolf/frame_frontend.h"

#include <atomic>
#include <cmath>
#include <cstdlib>
#include <iostream>
#include <limits>
#include <new>
#include <vector>

namespace {

std::atomic<bool> g_count_allocs{false};
std::atomic<uint64_t> g_alloc_calls{0};

}  // namespace

extern "C" {
void* __real_malloc(size_t size);
void* __real_calloc(size_t nmemb, size_t size);
void* __real_realloc(void* ptr, size_t size);

void* __wrap_malloc(size_t size) {
    if (g_count_allocs.load(std::memory_order_relaxed)) {
        g_alloc_calls.fetch_add(1, std::memory_order_relaxed);
    }
    return __real_malloc(size);
}

void* __wrap_calloc(size_t nmemb, size_t size) {
    if (g_count_allocs.load(std::memory_order_relaxed)) {
        g_alloc_calls.fetch_add(1, std::memory_order_relaxed);
    }
    return __real_calloc(nmemb, size);
}

void* __wrap_realloc(void* ptr, size_t size) {
    if (g_count_allocs.load(std::memory_order_relaxed)) {
        g_alloc_calls.fetch_add(1, std::memory_order_relaxed);
    }
    return __real_realloc(ptr, size);
}
}

void* operator new(std::size_t size) {
    if (g_count_allocs.load(std::memory_order_relaxed)) {
        g_alloc_calls.fetch_add(1, std::memory_order_relaxed);
    }
    void* p = __real_malloc(size == 0 ? 1 : size);
    if (!p) {
        throw std::bad_alloc();
    }
    return p;
}

void* operator new[](std::size_t size) {
    return ::operator new(size);
}

void* operator new(std::size_t size, std::align_val_t al) {
    if (g_count_allocs.load(std::memory_order_relaxed)) {
        g_alloc_calls.fetch_add(1, std::memory_order_relaxed);
    }
    const std::size_t align = std::max<std::size_t>(static_cast<std::size_t>(al), sizeof(void*));
    void* p = nullptr;
    if (posix_memalign(&p, align, size == 0 ? align : size) != 0 || !p) {
        throw std::bad_alloc();
    }
    return p;
}

void* operator new[](std::size_t size, std::align_val_t al) {
    return ::operator new(size, al);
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

void operator delete(void* p, std::align_val_t) noexcept {
    std::free(p);
}

void operator delete[](void* p, std::align_val_t) noexcept {
    std::free(p);
}

void operator delete(void* p, std::size_t, std::align_val_t) noexcept {
    std::free(p);
}

void operator delete[](void* p, std::size_t, std::align_val_t) noexcept {
    std::free(p);
}

int main() {
    using namespace miswolf;
    FrameFrontend frontend;
    frontend.init();
    RealtimePitchTracker tracker;
    tracker.init();

    constexpr double kPi = 3.14159265358979323846;
    std::vector<float> voiced_frame(kFrameSizeSamples, 0.0f);
    std::vector<float> silent_frame(kFrameSizeSamples, 0.0f);
    std::vector<float> noisy_frame(kFrameSizeSamples, 0.0f);
    std::vector<float> nan_frame(kFrameSizeSamples, 0.0f);

    uint32_t rng = 0x12345678u;
    for (size_t n = 0; n < kFrameSizeSamples; ++n) {
        voiced_frame[n] = static_cast<float>(0.4 * std::sin(2.0 * kPi * 440.0 * static_cast<double>(n) / 48000.0));
        rng = rng * 1664525u + 1013904223u;
        noisy_frame[n] = (static_cast<float>(rng & 0xFFFFu) / 32768.0f - 1.0f) * 0.25f;
        nan_frame[n] = (n % 17u == 0u) ? std::numeric_limits<float>::quiet_NaN()
                                       : ((n % 31u == 0u) ? std::numeric_limits<float>::infinity() : voiced_frame[n]);
    }

    FrameFrontendOutput fe_out{};
    RealtimePitchFrame rt_out{};

    g_alloc_calls.store(0, std::memory_order_seq_cst);
    g_count_allocs.store(true, std::memory_order_seq_cst);

    for (int i = 0; i < 200; ++i) {
        tracker.process_frame(voiced_frame.data(), false, &rt_out);
    }
    for (int i = 0; i < 100; ++i) {
        frontend.process_frame(silent_frame.data(), false, true, &fe_out);
        tracker.process_frontend_output(fe_out, &rt_out);
        frontend.process_frame(noisy_frame.data(), false, true, &fe_out);
        tracker.process_frontend_output(fe_out, &rt_out);
        frontend.process_frame(nan_frame.data(), true, true, &fe_out);
        tracker.process_frontend_output(fe_out, &rt_out);
    }
    for (int i = 0; i < 20; ++i) {
        frontend.process_frame(voiced_frame.data(), false, true, &fe_out);
        tracker.process_frontend_output(fe_out, &rt_out);
    }

    g_count_allocs.store(false, std::memory_order_seq_cst);
    const uint64_t calls = g_alloc_calls.load(std::memory_order_seq_cst);
    if (calls != 0u) {
        std::cerr << "[FAIL] test_rt_zero_alloc: detected " << calls
                  << " heap allocations in FrameFrontend/RealtimePitchTracker RT paths\n";
        return 1;
    }
    if ((rt_out.flags & FLAG_VOICED) == 0u || std::fabs(rt_out.smoothed_f0_midi - 69.0f) > 0.1f) {
        std::cerr << "[FAIL] test_rt_zero_alloc: unexpected pitch output " << rt_out.smoothed_f0_midi << "\n";
        return 1;
    }
    std::cout << "[PASS] test_rt_zero_alloc (0 malloc/calloc/realloc/new over 520 mixed RT frames, f0_midi="
              << rt_out.smoothed_f0_midi << ")\n";
    return 0;
}
