#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <iostream>
#include <new>
#include <vector>

#include "miswolf/audio_backend.h"
#include "miswolf/audio_engine_session.h"
#include "miswolf/calibration_and_guards.h"
#include "miswolf/playback_mixer.h"

namespace {
std::atomic<bool> g_forbid_alloc{false};
std::atomic<uint64_t> g_alloc_violations{0};
}  // namespace

extern "C" {
void* __real_malloc(size_t size);
void* __real_calloc(size_t nmemb, size_t size);
void* __real_realloc(void* ptr, size_t size);

void* __wrap_malloc(size_t size) {
    if (g_forbid_alloc.load(std::memory_order_relaxed)) {
        g_alloc_violations.fetch_add(1u, std::memory_order_relaxed);
    }
    return __real_malloc(size);
}

void* __wrap_calloc(size_t nmemb, size_t size) {
    if (g_forbid_alloc.load(std::memory_order_relaxed)) {
        g_alloc_violations.fetch_add(1u, std::memory_order_relaxed);
    }
    return __real_calloc(nmemb, size);
}

void* __wrap_realloc(void* ptr, size_t size) {
    if (g_forbid_alloc.load(std::memory_order_relaxed)) {
        g_alloc_violations.fetch_add(1u, std::memory_order_relaxed);
    }
    return __real_realloc(ptr, size);
}
}  // extern "C"

void* operator new(size_t size) {
    if (g_forbid_alloc.load(std::memory_order_relaxed)) {
        g_alloc_violations.fetch_add(1u, std::memory_order_relaxed);
    }
    void* p = __real_malloc(size > 0 ? size : 1);
    if (!p) {
        throw std::bad_alloc();
    }
    return p;
}

void operator delete(void* p) noexcept {
    std::free(p);
}

void operator delete(void* p, size_t) noexcept {
    std::free(p);
}

int main() {
    miswolf::PlaybackMixer mixer;
    std::vector<int16_t> track(16384u, 4000);
    mixer.open_track_memory(miswolf::PlaybackMixer::kRef, track);
    mixer.open_track_memory(miswolf::PlaybackMixer::kUser, track);
    mixer.open_track_memory(miswolf::PlaybackMixer::kInst, track);
    mixer.request_seek(0);
    mixer.service_io();

    miswolf::MetronomeSynth metro;
    metro.configure(120.0f, 48000);

    miswolf::AudioSpscRingBuffer spsc;
    miswolf::Tier0AudioGuard guard;
    miswolf::RealtimeTripleBuffer tb;

    std::vector<int16_t> out_lr(480 * 2, 0);
    std::vector<int16_t> in_mono(480, 1000);
    std::vector<int16_t> pop_mono(480, 0);
    miswolf::FrameFrontendOutput fe{};
    fe.flags = miswolf::FLAG_VOICED;
    fe.channels[miswolf::MW_CH_RMS_DBFS] = -20.0f;
    fe.best_f0_hz = 160.0f;
    fe.band_energy_80_250 = 0.5f;
    fe.band_energy_250_1000 = 1.0f;

    miswolf::RealtimeFrameSnapshot snap{};
    snap.dsp_frame_seq = 1;
    miswolf::RealtimeFrameSnapshot out_snap{};

    // Enter strict zero-alloc RT region
    g_alloc_violations.store(0u, std::memory_order_release);
    g_forbid_alloc.store(true, std::memory_order_release);

    for (int i = 0; i < 200; ++i) {
        if (i == 50) {
            mixer.set_track_gains(0.5f, 0.8f, 0.7f);
            mixer.set_lr_split(true);
        }
        mixer.render_stereo_i16(out_lr.data(), 480);
        metro.render_add_stereo_i16(out_lr.data(), 480);
        spsc.push_samples(in_mono.data(), in_mono.size());
        spsc.pop_samples(pop_mono.data(), pop_mono.size());
        guard.observe_raw_samples(in_mono.data(), in_mono.size());
        guard.observe_frame(fe, nullptr, 480);
        snap.dsp_frame_seq = i + 1;
        tb.write(snap);
        tb.read(&out_snap);
    }

    g_forbid_alloc.store(false, std::memory_order_release);
    const uint64_t violations = g_alloc_violations.load(std::memory_order_acquire);
    if (violations != 0u) {
        std::cerr << "FAIL: RT zero-alloc violation count = " << violations << "\n";
        return 1;
    }
    std::cout << "PASS: test_ae_rt_zero_alloc (0 allocations across 200 RT iterations)\n";
    return 0;
}
