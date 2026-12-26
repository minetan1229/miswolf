#ifndef MISWOLF_FRAME_FRONTEND_H
#define MISWOLF_FRAME_FRONTEND_H

#include <array>
#include <cstddef>
#include <cstdint>
#include <vector>

#include "miswolf/contracts_v2.h"
#include "miswolf/radix2_fft.h"

namespace miswolf {

constexpr size_t kFrontendFftSize = 4096u;
constexpr size_t kFrontendSpectrumBins = kFrontendFftSize / 2u + 1u;  // 2049
constexpr size_t kYinWindowSize = 1024u;
constexpr size_t kYinTauComputeMin = 1u;
constexpr size_t kYinTauComputeMax = 739u;
constexpr size_t kYinCmndMin = 22u;
constexpr size_t kYinCmndMax = 739u;
constexpr size_t kYinSearchMin = 23u;
constexpr size_t kYinSearchMax = 738u;
constexpr size_t kYinTopM = 8u;

struct YinCandidate {
    float f0_midi = 0.0f;
    float confidence = 0.0f;
};
static_assert(sizeof(YinCandidate) == 8, "YinCandidate must be 8 bytes");

struct FrameYinCandidates {
    std::array<YinCandidate, kYinTopM> candidates{};
    uint8_t count = 0;
    int8_t first_fundamental_idx = -1;  // Index into candidates of smallest tau with d'(tau) < 0.15
};

struct FrameFrontendOutput {
    std::array<float, kNumChannels> channels{};
    uint8_t flags = 0;
    uint32_t non_finite_count = 0;
    FrameYinCandidates yin{};
    float best_f0_midi = 0.0f;
    float best_f0_hz = 0.0f;
    float best_pitch_conf = 0.0f;
    float h1_h2_ref_f0_midi = 0.0f;   // Raw YIN F0 at which H1-H2 candidate was evaluated
    float band_energy_80_250 = 0.0f;  // Sum |M[k]|^2 over [80, 250] Hz (for DD-3 Tier-0 HPF check)
    float band_energy_250_1000 = 0.0f;  // Sum |M[k]|^2 over [250, 1000] Hz
};

struct RealtimePitchFrame {
    float raw_f0_midi = 0.0f;
    float smoothed_f0_midi = 0.0f;
    float vibrato_center_midi = 0.0f;
    float pitch_confidence = 0.0f;
    float rms_dbfs = -120.0f;
    uint8_t flags = 0;
    uint32_t non_finite_count = 0;
};

// Shared 48kHz (N=2048, H=480, N_fft=4096) frame frontend.
// No global/static mutable state; all buffers preallocated in init().
// process_frame() performs zero heap allocations.
class FrameFrontend {
public:
    FrameFrontend() = default;

    void init();
    void reset_state() noexcept;

    void process_frame(const float* samples_2048,
                       bool discontinuity,
                       bool compute_h1_h2_candidate,
                       FrameFrontendOutput* out) noexcept;

    float compute_hnr_db(const float* windowed_2048, float f0_hz) const noexcept;

    static float hz_to_midi(float hz) noexcept;
    static float midi_to_hz(float midi) noexcept;

private:
    float compute_cpp_db() noexcept;
    float compute_h1_h2_db(float f0_hz) const noexcept;
    void compute_yin_candidates(const float* clean_2048,
                                FrameYinCandidates* out_yin,
                                float* out_best_midi,
                                float* out_best_hz,
                                float* out_best_conf) noexcept;

    Radix2Fft fft_;
    std::vector<float> hann_window_;
    std::vector<double> hann_autocorr_norm_;  // r_w[tau] for tau in [0..738]

    // Preallocated scratch buffers (zero heap allocations in process_frame).
    std::vector<float> clean_buf_;       // 2048
    std::vector<float> windowed_buf_;    // 2048
    std::vector<float> fft_real_;        // 4096
    std::vector<float> fft_imag_;        // 4096
    std::vector<float> yin_a_real_;      // 4096
    std::vector<float> yin_a_imag_;      // 4096
    std::vector<float> yin_b_real_;      // 4096
    std::vector<float> yin_b_imag_;      // 4096
    std::vector<float> mag_spectrum_;    // 2049
    std::vector<float> prev_norm_mag_;   // 2049
    std::vector<double> yin_prefix_sq_;  // 2049
    std::vector<double> yin_diff_;       // 740
    std::vector<double> yin_cmnd_;       // 740
    bool initialized_ = false;
    bool has_prev_frame_ = false;
};

// Single-threaded real-time pitch tracker for Sing mode.
// Zero heap allocations and zero locks in process_frame() and process_frontend_output().
class RealtimePitchTracker {
public:
    RealtimePitchTracker() = default;

    void init(bool allocate_frontend = true);
    void reset() noexcept;

    // Standalone convenience entry point (runs internal FrameFrontend).
    void process_frame(const float* samples_2048,
                       bool discontinuity,
                       RealtimePitchFrame* out) noexcept;

    // Single-FFT seam for DspWorkerThread (DD-3 §1.3): consumes an already-computed FrameFrontendOutput.
    void process_frontend_output(const FrameFrontendOutput& fe,
                                 RealtimePitchFrame* out) noexcept;

private:
    static float median3(float a, float b, float c) noexcept;
    float compute_vibrato_center_median() const noexcept;

    FrameFrontend frontend_;
    FrameFrontendOutput frontend_out_{};

    // Causal 3-frame median filter ring buffer (delay 10ms).
    std::array<float, 3> median3_buf_{};
    uint32_t median3_count_ = 0;

    // Causal 25-frame (250ms) moving median ring buffer for vibrato centerline.
    static constexpr size_t kVibWindow = 25u;
    std::array<float, kVibWindow> vib_ring_{};
    size_t vib_head_ = 0;
    size_t vib_count_ = 0;
    bool initialized_ = false;
};

}  // namespace miswolf

#endif  // MISWOLF_FRAME_FRONTEND_H
