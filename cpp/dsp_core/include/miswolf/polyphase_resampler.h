#ifndef MISWOLF_POLYPHASE_RESAMPLER_H
#define MISWOLF_POLYPHASE_RESAMPLER_H

#include <cstddef>
#include <cstdint>
#include <vector>
#include "miswolf/radix2_fft.h"

namespace miswolf {

// DD-2 §7: Rational polyphase FIR resampler (44.1kHz <-> 48kHz, 65 taps/phase, Kaiser beta=8.6).
class PolyphaseResampler {
public:
    enum class Direction {
        k44100To48000,  // L = 160, M = 147
        k48000To44100,  // L = 147, M = 160
    };

    static constexpr uint32_t kTapsPerPhase = 65u;

    PolyphaseResampler() = default;
    explicit PolyphaseResampler(Direction dir);

    void init(Direction dir);
    void reset() noexcept;

    // Streaming chunk resampling with zero-delay group delay alignment.
    size_t process(const float* in, size_t in_count, std::vector<float>& out);

    // Flush tail samples at end of stream (matching exact rational output length).
    size_t flush(std::vector<float>& out);

private:
    uint32_t up_ = 160u;    // L
    uint32_t down_ = 147u;  // M
    uint32_t phase_ = 0u;
    uint64_t total_in_ = 0u;
    uint64_t total_out_ = 0u;
    uint32_t delay_samples_ = 0u;
    bool delay_primed_ = false;
    std::vector<float> coeffs_;   // [up_ * kTapsPerPhase]
    std::vector<float> history_;  // sliding input buffer
};

// DD-2 §7: Online stereo correlation accumulator & phase-safe mono downmix SSOT.
struct StereoCorrelationStats {
    double sum_ll = 0.0;
    double sum_rr = 0.0;
    double sum_lr = 0.0;

    void accumulate_interleaved(const float* stereo_lr, size_t num_frames) noexcept;
    double correlation() const noexcept;
    bool use_dominant_channel() const noexcept { return correlation() < -0.25; }
    bool left_dominant() const noexcept { return sum_ll >= sum_rr; }
};

void downmix_stereo_to_mono(const float* stereo_lr,
                            size_t num_frames,
                            const StereoCorrelationStats& stats,
                            float* mono_out) noexcept;

// DD-2 §7: Piecewise soft-knee limiter (-1 dBFS = 0.89125f, T_knee = 0.80f).
float soft_knee_limiter_minus1dbfs(float x) noexcept;

// DD-2 §7: umxhq fractional-delay phase-aligned vocal subtraction with 1024-sample Hann OLA.
class VocalSubtractor {
public:
    static constexpr size_t kChunkSamples = 48000u;
    static constexpr size_t kHaloSamples = 64u;
    static constexpr size_t kOlaSamples = 1024u;
    static constexpr int kMaxDelayLag = 64;

    VocalSubtractor();
    void reset() noexcept;

    // Subtract vocal from full mix (both 48kHz mono, equal length) into inst_out with -1 dBFS limiter.
    void process_full(const float* mix, const float* vocal, size_t total_samples, std::vector<float>& inst_out);

private:
    float estimate_fractional_delay(const float* mix, const float* vocal, size_t len) noexcept;

    Radix2Fft fft_8192_;
    std::vector<float> mr_, mi_, vr_, vi_;
    std::vector<float> hann_ola_;
    float ema_alpha_ = 1.0f;
    bool ema_initialized_ = false;
};

}  // namespace miswolf

#endif  // MISWOLF_POLYPHASE_RESAMPLER_H
