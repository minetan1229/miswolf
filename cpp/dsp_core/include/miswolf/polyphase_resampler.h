#ifndef MISWOLF_POLYPHASE_RESAMPLER_H
#define MISWOLF_POLYPHASE_RESAMPLER_H

#include <array>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <vector>
#include "miswolf/radix2_fft.h"

namespace miswolf {

// DD-2 §7: Rational polyphase FIR resampler (44.1kHz <-> 48kHz, 97 taps/phase, Kaiser beta=8.6).
// 97 taps/phase (~60.6 KiB / ~55.7 KiB) achieves both >85 dB passband SNR at 18 kHz
// and >=85 dB stopband attenuation at 22,050 Hz in both directions.
class PolyphaseResampler {
public:
    enum class Direction {
        k44100To48000,  // L = 160, M = 147
        k48000To44100,  // L = 147, M = 160
    };

    static constexpr uint32_t kTapsPerPhase = 97u;
    static constexpr size_t kRingSize = 256u;
    static constexpr size_t kRingMask = kRingSize - 1u;
    static_assert(kRingSize > kTapsPerPhase, "kRingSize must exceed kTapsPerPhase");
    static_assert((kRingSize & (kRingSize - 1u)) == 0u, "kRingSize must be a power of two");

    PolyphaseResampler() = default;
    explicit PolyphaseResampler(Direction dir);

    void init(Direction dir);
    void reset() noexcept;

    // Streaming chunk resampling with zero-delay group delay alignment.
    // Internal ring buffer performs zero heap allocations; callers requiring strict RT zero-alloc
    // must pre-reserve `out` capacity before calling process() / flush().
    size_t process(const float* in, size_t in_count, std::vector<float>& out);

    // Idempotent tail flush at end of stream (matching exact rational output length).
    size_t flush(std::vector<float>& out);

private:
    size_t process_internal(const float* in, size_t in_count, std::vector<float>& out, bool count_input);

    uint32_t up_ = 160u;    // L
    uint32_t down_ = 147u;  // M
    uint32_t phase_ = 0u;
    uint64_t total_in_ = 0u;
    uint64_t total_out_ = 0u;
    uint32_t delay_samples_ = 0u;
    bool flushed_ = false;
    std::vector<float> coeffs_;  // [up_ * kTapsPerPhase]

    // Mirrored power-of-two ring buffer (2 * kRingSize = 512 floats, 2 KiB L1-resident).
    // Eliminates per-chunk heap allocation and O(N) memmove while preserving bit-exact FIR accumulation.
    std::array<float, kRingSize * 2u> history_ring_{};
    size_t ring_read_ = 0u;
    size_t ring_write_ = 0u;
    size_t ring_buffered_ = 0u;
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
    static constexpr size_t kDelayBlockSamples = 512u;
    static constexpr int kMaxDelayLag = 64;
    static constexpr size_t kLagrangeMargin = 4u;
    static constexpr size_t kHistoryMargin = static_cast<size_t>(kMaxDelayLag) + kLagrangeMargin;
    static constexpr size_t kLookaheadSamples = kOlaSamples + kHistoryMargin;

    VocalSubtractor();
    void reset() noexcept;

    // Subtract vocal from full mix (both 48kHz mono, equal length) into inst_out with -1 dBFS limiter.
    void process_full(const float* mix, const float* vocal, size_t total_samples, std::vector<float>& inst_out);

    // Streaming chunk subtraction producing bit-identical output to process_full without full-song inst_out buffer.
    // sink(chunk_data, chunk_len) returns false to abort early (e.g. cancellation or I/O error).
    bool process_streaming(const float* mix,
                           const float* vocal,
                           size_t total_samples,
                           const std::function<bool(const float*, size_t)>& sink);

    // Stateful incremental streaming API for bounded-memory file-to-file subtraction.
    // Produces bit-identical output to process_full while keeping only ~1s + lookahead in RAM.
    void begin_stream() noexcept;
    bool push_stream(const float* mix,
                     const float* vocal,
                     size_t count,
                     const std::function<bool(const float*, size_t)>& sink);
    bool finish_stream(const std::function<bool(const float*, size_t)>& sink);

private:
    float estimate_fractional_delay(const float* mix, const float* vocal, size_t len) noexcept;
    bool process_single_chunk(const float* mix_chunk,
                              const float* vocal_buf,
                              size_t vocal_buf_len,
                              size_t vocal_base,
                              size_t chunk_len,
                              size_t ext_len,
                              bool has_more,
                              const std::function<bool(const float*, size_t)>& sink);

    Radix2Fft fft_8192_;
    std::vector<float> mr_, mi_, vr_, vi_;
    std::vector<float> hann_ola_;
    // Reusable scratch buffers eliminating per-chunk / per-call heap allocations.
    std::vector<float> prev_tail_;
    std::vector<float> cur_;
    std::vector<float> chunk_out_;
    std::vector<float> shifted_vocal_;
    std::vector<float> stream_mix_buf_;
    std::vector<float> stream_vocal_buf_;
    size_t stream_vocal_hist_len_ = 0u;
    bool has_prev_tail_ = false;
    float ema_alpha_ = 1.0f;
    bool ema_initialized_ = false;
};

}  // namespace miswolf

#endif  // MISWOLF_POLYPHASE_RESAMPLER_H
