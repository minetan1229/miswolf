#ifndef MISWOLF_CALIBRATION_AND_GUARDS_H
#define MISWOLF_CALIBRATION_AND_GUARDS_H

#include <array>
#include <cstddef>
#include <cstdint>

#include "miswolf/contracts_v2.h"
#include "miswolf/frame_frontend.h"

namespace miswolf {

// Calibration phases matching DD-1 §4.3 (nativeRunCalibrationPhase).
enum class CalibrationPhase : int32_t {
    SILENCE_NOISE_FLOOR = 1,
    LATENCY_LOOPBACK = 2,
    CHEST_BASELINE = 3,
    FALSETTO_BASELINE = 4,
};

constexpr size_t kCalibrationNoiseFloorFrames = 100u;
constexpr size_t kCalibrationNoiseFloorSamples =
    (kCalibrationNoiseFloorFrames - 1u) * kHopSamples + kFrameSizeSamples;  // 49,568

constexpr size_t kCalibrationChirpSamples = 9600u;          // 200 ms @ 48 kHz
constexpr size_t kCalibrationChirpTaperSamples = 480u;      // 10 ms Hann taper each end
constexpr size_t kCalibrationLoopbackPreRollSamples = 4800u;  // 100 ms @ 48 kHz
constexpr size_t kCalibrationLoopbackWindowSamples = 57600u;  // 1.2 s @ 48 kHz
constexpr size_t kCalibrationLoopbackFftSize = 65536u;      // 2^16, strictly function-local
constexpr int32_t kCalibrationMaxAutoLagSamples = 24000;    // 500 ms @ 48 kHz
constexpr int32_t kCalibrationMinManualLagSamples = -48000;
constexpr int32_t kCalibrationMaxManualLagSamples = 48000;
constexpr float kCalibrationLeadingEdgeRatio = 0.70f;
constexpr float kCalibrationMinSnrDb = 12.0f;
constexpr int32_t kCalibrationSnrExcludeHalfSamples = 960;  // ±20 ms @ 48 kHz

constexpr size_t kCalibrationBaselineSamples = 144000u;     // 3.0 s @ 48 kHz
constexpr float kCalibrationMinBaselineVoicedMs = 500.0f;

constexpr float kDefaultChirpStartHz = 500.0f;
constexpr float kDefaultChirpEndHz = 4000.0f;
constexpr float kDefaultChirpAmplitude = 0.2511886f;  // -12 dBFS (DD-3 §6)

constexpr size_t kCalibrationMetricsCount = 11u;

// Matches DD-1 §4.3 outMetrics[0..10] verbatim.
struct CalibrationMetrics {
    float noise_floor_dbfs = 0.0f;            // [0]
    float floor_clamp_ratio = 0.0f;           // [1]
    float latency_offset_samples_f32 = 0.0f;  // [2]
    float f0_median_midi = 0.0f;              // [3]
    float hnr_median_db = 0.0f;               // [4]
    float cpp_median_db = 0.0f;               // [5]
    float h1_h2_median_db = 0.0f;             // [6] (0.0f for FALSETTO_BASELINE)
    float rms_median_dbfs = 0.0f;             // [7]
    float f0_p10_midi = 0.0f;                 // [8]
    float f0_p90_midi = 0.0f;                 // [9]
    float voiced_duration_ms = 0.0f;          // [10]

    void clear() noexcept { *this = CalibrationMetrics{}; }

    void to_array(float out[kCalibrationMetricsCount]) const noexcept {
        if (!out) {
            return;
        }
        out[0] = noise_floor_dbfs;
        out[1] = floor_clamp_ratio;
        out[2] = latency_offset_samples_f32;
        out[3] = f0_median_midi;
        out[4] = hnr_median_db;
        out[5] = cpp_median_db;
        out[6] = h1_h2_median_db;
        out[7] = rms_median_dbfs;
        out[8] = f0_p10_midi;
        out[9] = f0_p90_midi;
        out[10] = voiced_duration_ms;
    }
};

MwStatus analyze_phase1_noise_floor(const float* samples,
                                    size_t sample_count,
                                    CalibrationMetrics* out_metrics) noexcept;

MwStatus generate_phase2_chirp(float* out_samples,
                               size_t sample_count,
                               float start_hz = kDefaultChirpStartHz,
                               float end_hz = kDefaultChirpEndHz,
                               float amplitude = kDefaultChirpAmplitude,
                               size_t taper_samples = kCalibrationChirpTaperSamples) noexcept;

MwStatus analyze_phase2_latency_gcc_phat(const float* chirp_ref,
                                         size_t chirp_len,
                                         const float* recorded,
                                         size_t recorded_len,
                                         CalibrationMetrics* out_metrics,
                                         float* out_snr_db = nullptr,
                                         float bandpass_low_hz = 400.0f,
                                         float bandpass_high_hz = 4500.0f) noexcept;

MwStatus analyze_phase34_voice_baseline(const float* samples,
                                        size_t sample_count,
                                        CalibrationPhase phase,
                                        float noise_floor_dbfs,
                                        CalibrationMetrics* out_metrics) noexcept;

// Zero-allocation RT-safe metronome preview click synthesizer for MANUAL_LATENCY_PREVIEW.
class MetronomeSynth {
public:
    MetronomeSynth() noexcept = default;

    MwStatus configure(float bpm, int32_t sample_rate_hz = static_cast<int32_t>(kSampleRateHz)) noexcept;
    void reset() noexcept;

    // Additive stereo interleaved Int16 render (zero heap allocations, noexcept).
    void render_add_stereo_i16(int16_t* stereo_lr, int32_t num_frames) noexcept;

    float bpm() const noexcept { return bpm_; }
    bool is_configured() const noexcept { return configured_; }

private:
    float bpm_ = 120.0f;
    int32_t sample_rate_hz_ = static_cast<int32_t>(kSampleRateHz);
    int64_t samples_per_beat_ = 24000;
    int64_t sample_in_beat_ = 0;
    int32_t beat_index_ = 0;
    int32_t click_samples_remaining_ = 0;
    int32_t click_total_samples_ = 576;  // 12 ms @ 48 kHz
    float click_phase_ = 0.0f;
    float click_phase_inc_ = 0.0f;
    float click_env_ = 0.0f;
    float click_env_decay_ = 0.992f;
    bool configured_ = false;
};

// Zero-allocation per-hop Tier-0 audio guard (DD-3 §7).
class Tier0AudioGuard {
public:
    static constexpr int16_t kRawClipThresholdI16 = 32440;  // ~0.99f * 32768
    static constexpr float kActiveFrameRmsThresholdDbfs = -40.0f;
    static constexpr uint64_t kMicSilentSamplesThreshold = 24000u;  // 500 ms @ 48 kHz
    static constexpr uint32_t kAgcMinVoicedFrames = 200u;
    static constexpr uint32_t kAgcMinPauses = 2u;
    static constexpr float kAgcMaxVoicedRmsSdDb = 1.5f;
    static constexpr float kAgcMinPauseFloorSpreadDb = 6.0f;
    static constexpr uint32_t kHpfMinLowF0Frames = 10u;
    static constexpr float kHpfMaxF0Hz = 200.0f;
    static constexpr float kHpfThresholdDb = -18.0f;
    static constexpr uint32_t kMinPauseFrames = 5u;

    Tier0AudioGuard() noexcept = default;

    void reset() noexcept;

    // Observe raw Int16 samples directly from capture (pre-resample) for clip + 500ms zero-silence.
    void observe_raw_samples(const int16_t* raw_samples, size_t count) noexcept;

    // Observe FrameFrontendOutput per 48kHz hop (zero alloc, zero extra FFT).
    void observe_frame(const FrameFrontendOutput& fe,
                       const int16_t* raw_hop_optional = nullptr,
                       size_t hop_len = 0u) noexcept;

    float raw_clip_ratio() const noexcept;
    float clip_ratio_voiced() const noexcept;
    bool agc_suspected() const noexcept;
    bool hpf_suspected() const noexcept;
    bool is_mic_silent() const noexcept { return mic_silent_; }

    MwStatus silent_error_code() const noexcept {
        return mic_silent_ ? MW_ERR_AUDIO_ZERO_SILENCE : MW_OK;
    }

    uint64_t observed_raw_samples() const noexcept { return observed_raw_samples_; }
    uint64_t consecutive_zero_samples() const noexcept { return consecutive_zero_samples_; }
    uint32_t voiced_frame_count() const noexcept { return voiced_frames_; }
    uint32_t non_finite_count() const noexcept { return non_finite_count_; }

    // Fills DD-1 §4.3 nativeStopAndFinalize outRatios[0..5].
    void fill_ratios(float out_ratios[6],
                     float fallback_noise_floor_dbfs,
                     float fallback_floor_clamp_ratio) const noexcept;

private:
    static constexpr size_t kNoiseFloorHistMax = 1024u;

    void finish_current_pause() noexcept;
    void record_noise_floor_sample(float rms_dbfs) noexcept;

    uint64_t raw_active_samples_ = 0;
    uint64_t raw_clipped_samples_ = 0;

    uint32_t voiced_frames_ = 0;
    uint32_t voiced_clipped_frames_ = 0;

    double voiced_rms_mean_ = 0.0;
    double voiced_rms_m2_ = 0.0;

    bool seen_voiced_ = false;
    bool in_pause_ = false;
    uint32_t pause_frames_ = 0;
    double pause_rms_sum_ = 0.0;
    uint32_t pause_count_ = 0;
    float min_pause_floor_db_ = 0.0f;
    float max_pause_floor_db_ = -120.0f;

    uint32_t low_f0_voiced_frames_ = 0;
    double hpf_e_80_250_sum_ = 0.0;
    double hpf_e_250_1000_sum_ = 0.0;

    uint64_t observed_raw_samples_ = 0;
    uint64_t consecutive_zero_samples_ = 0;
    bool mic_silent_ = false;
    uint32_t non_finite_count_ = 0;

    std::array<float, kNoiseFloorHistMax> unvoiced_rms_ring_{};
    size_t unvoiced_rms_head_ = 0;
    size_t unvoiced_rms_count_ = 0;
    uint32_t unvoiced_clamp_count_ = 0;
    uint32_t unvoiced_total_count_ = 0;
};

}  // namespace miswolf

#endif  // MISWOLF_CALIBRATION_AND_GUARDS_H
