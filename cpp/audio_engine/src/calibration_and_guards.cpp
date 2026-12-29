#include "miswolf/calibration_and_guards.h"

#include <algorithm>
#include <cmath>
#include <limits>
#include <vector>

#include "miswolf/radix2_fft.h"

namespace miswolf {

namespace {

constexpr double kCalibPi = 3.14159265358979323846;
constexpr float kNoiseFloorMinClampDbfs = -120.0f;
constexpr float kNoiseFloorMaxClampDbfs = 0.0f;
constexpr float kNoiseFloorClampRatioThreshDbfs = -119.5f;
constexpr float kEpsilonPower = 1e-12f;

float percentile_sorted(const std::vector<float>& sorted, double p) noexcept {
    if (sorted.empty()) {
        return 0.0f;
    }
    if (sorted.size() == 1u) {
        return sorted[0];
    }
    const double idx = std::clamp(p, 0.0, 1.0) * static_cast<double>(sorted.size() - 1u);
    const size_t lo = static_cast<size_t>(std::floor(idx));
    const size_t hi = std::min(lo + 1u, sorted.size() - 1u);
    const double frac = idx - static_cast<double>(lo);
    return static_cast<float>(static_cast<double>(sorted[lo]) * (1.0 - frac) +
                              static_cast<double>(sorted[hi]) * frac);
}

float median_copy(std::vector<float> values) noexcept {
    if (values.empty()) {
        return 0.0f;
    }
    std::sort(values.begin(), values.end());
    return percentile_sorted(values, 0.5);
}

}  // namespace

MwStatus analyze_phase1_noise_floor(const float* samples,
                                    size_t sample_count,
                                    CalibrationMetrics* out_metrics) noexcept {
    if (samples == nullptr || out_metrics == nullptr || sample_count < kFrameSizeSamples) {
        return MW_ERR_INVALID_ARG;
    }
    out_metrics->clear();

    const size_t max_frames = (sample_count - kFrameSizeSamples) / kHopSamples + 1u;
    const size_t num_frames = std::min(max_frames, kCalibrationNoiseFloorFrames);
    if (num_frames == 0u) {
        return MW_ERR_INVALID_ARG;
    }

    std::vector<float> frame_dbfs;
    frame_dbfs.reserve(num_frames);
    uint32_t clamped_frames = 0u;

    for (size_t f = 0; f < num_frames; ++f) {
        const size_t offset = f * kHopSamples;
        double sum_sq = 0.0;
        for (size_t i = 0; i < kFrameSizeSamples; ++i) {
            const float x = samples[offset + i];
            const double v = std::isfinite(x) ? static_cast<double>(x) : 0.0;
            sum_sq += v * v;
        }
        const double rms = std::sqrt(sum_sq / static_cast<double>(kFrameSizeSamples));
        float dbfs = (rms > 1e-6) ? static_cast<float>(20.0 * std::log10(rms)) : -120.0f;
        dbfs = std::clamp(dbfs, kNoiseFloorMinClampDbfs, kNoiseFloorMaxClampDbfs);
        if (dbfs <= kNoiseFloorClampRatioThreshDbfs) {
            ++clamped_frames;
        }
        frame_dbfs.push_back(dbfs);
    }

    std::sort(frame_dbfs.begin(), frame_dbfs.end());
    out_metrics->noise_floor_dbfs = percentile_sorted(frame_dbfs, 0.3);
    out_metrics->floor_clamp_ratio =
        static_cast<float>(clamped_frames) / static_cast<float>(num_frames);
    return MW_OK;
}

MwStatus generate_phase2_chirp(float* out_samples,
                               size_t sample_count,
                               float start_hz,
                               float end_hz,
                               float amplitude,
                               size_t taper_samples) noexcept {
    if (out_samples == nullptr || sample_count == 0u ||
        !std::isfinite(start_hz) || !std::isfinite(end_hz) ||
        !std::isfinite(amplitude) || start_hz <= 0.0f || end_hz <= start_hz ||
        amplitude <= 0.0f || amplitude > 1.0f) {
        return MW_ERR_INVALID_ARG;
    }

    const double fs = static_cast<double>(kSampleRateHz);
    const double duration = static_cast<double>(sample_count) / fs;
    const double f0 = static_cast<double>(start_hz);
    const double f1 = static_cast<double>(end_hz);
    const double k = std::log(f1 / f0) / duration;
    const size_t safe_taper = std::min(taper_samples, sample_count / 2u);

    for (size_t n = 0; n < sample_count; ++n) {
        const double t = static_cast<double>(n) / fs;
        const double phase = 2.0 * kCalibPi * f0 * (std::exp(k * t) - 1.0) / k;
        double env = 1.0;
        if (safe_taper > 0u) {
            if (n < safe_taper) {
                env = 0.5 * (1.0 - std::cos(kCalibPi * static_cast<double>(n) /
                                            static_cast<double>(safe_taper)));
            } else if (n >= sample_count - safe_taper) {
                const size_t tail_idx = sample_count - 1u - n;
                env = 0.5 * (1.0 - std::cos(kCalibPi * static_cast<double>(tail_idx) /
                                            static_cast<double>(safe_taper)));
            }
        }
        out_samples[n] = static_cast<float>(static_cast<double>(amplitude) * env * std::sin(phase));
    }
    return MW_OK;
}

MwStatus analyze_phase2_latency_gcc_phat(const float* chirp_ref,
                                         size_t chirp_len,
                                         const float* recorded,
                                         size_t recorded_len,
                                         CalibrationMetrics* out_metrics,
                                         float* out_snr_db,
                                         float bandpass_low_hz,
                                         float bandpass_high_hz) noexcept {
    if (chirp_ref == nullptr || recorded == nullptr || out_metrics == nullptr ||
        chirp_len == 0u || recorded_len == 0u ||
        chirp_len > kCalibrationLoopbackFftSize || recorded_len > kCalibrationLoopbackFftSize ||
        !std::isfinite(bandpass_low_hz) || !std::isfinite(bandpass_high_hz) ||
        bandpass_low_hz < 0.0f || bandpass_high_hz <= bandpass_low_hz) {
        return MW_ERR_INVALID_ARG;
    }
    out_metrics->clear();
    if (out_snr_db != nullptr) {
        *out_snr_db = 0.0f;
    }

    // Strictly function-local 65,536-pt Radix2Fft (keeps resident RAM <= 2 MiB).
    constexpr size_t kN = kCalibrationLoopbackFftSize;
    Radix2Fft fft;
    fft.init(kN);

    std::vector<float> x_re(kN, 0.0f);
    std::vector<float> x_im(kN, 0.0f);
    std::vector<float> y_re(kN, 0.0f);
    std::vector<float> y_im(kN, 0.0f);

    for (size_t i = 0; i < chirp_len; ++i) {
        x_re[i] = std::isfinite(chirp_ref[i]) ? chirp_ref[i] : 0.0f;
    }
    for (size_t i = 0; i < recorded_len; ++i) {
        y_re[i] = std::isfinite(recorded[i]) ? recorded[i] : 0.0f;
    }

    fft.forward_complex(x_re.data(), x_im.data());
    fft.forward_complex(y_re.data(), y_im.data());

    const double bin_hz = static_cast<double>(kSampleRateHz) / static_cast<double>(kN);
    const size_t min_bin = static_cast<size_t>(std::ceil(static_cast<double>(bandpass_low_hz) / bin_hz));
    const size_t max_bin = std::min<size_t>(
        kN / 2u,
        static_cast<size_t>(std::floor(static_cast<double>(bandpass_high_hz) / bin_hz)));

    std::vector<float> g_re(kN, 0.0f);
    std::vector<float> g_im(kN, 0.0f);

    for (size_t k = min_bin; k <= max_bin; ++k) {
        // Y[k] * conj(X[k])
        const double cr = static_cast<double>(y_re[k]) * static_cast<double>(x_re[k]) +
                          static_cast<double>(y_im[k]) * static_cast<double>(x_im[k]);
        const double ci = static_cast<double>(y_im[k]) * static_cast<double>(x_re[k]) -
                          static_cast<double>(y_re[k]) * static_cast<double>(x_im[k]);
        const double mag = std::hypot(cr, ci);
        if (mag > 1e-12) {
            const float pr = static_cast<float>(cr / mag);
            const float pi = static_cast<float>(ci / mag);
            g_re[k] = pr;
            g_im[k] = pi;
            if (k > 0u && k < kN / 2u) {
                g_re[kN - k] = pr;
                g_im[kN - k] = -pi;
            }
        }
    }

    fft.inverse_complex(g_re.data(), g_im.data());

    const int32_t max_lag = std::min<int32_t>(
        kCalibrationMaxAutoLagSamples,
        static_cast<int32_t>(recorded_len > 0u ? recorded_len - 1u : 0u));

    int32_t peak_lag = 0;
    float peak_val = -1.0f;
    for (int32_t lag = 0; lag <= max_lag; ++lag) {
        const float v = std::fabs(g_re[static_cast<size_t>(lag)]);
        if (v > peak_val) {
            peak_val = v;
            peak_lag = lag;
        }
    }

    double noise_sq_sum = 0.0;
    size_t noise_count = 0u;
    for (int32_t lag = 0; lag <= max_lag; ++lag) {
        if (std::abs(lag - peak_lag) <= kCalibrationSnrExcludeHalfSamples) {
            continue;
        }
        const double v = static_cast<double>(g_re[static_cast<size_t>(lag)]);
        noise_sq_sum += v * v;
        ++noise_count;
    }

    const double noise_rms =
        (noise_count > 0u) ? std::sqrt(noise_sq_sum / static_cast<double>(noise_count)) : 0.0;
    const float snr_db = (peak_val > 1e-9f)
                             ? static_cast<float>(20.0 * std::log10(static_cast<double>(peak_val) /
                                                                    (noise_rms + 1e-12)))
                             : -120.0f;
    if (out_snr_db != nullptr) {
        *out_snr_db = snr_db;
    }
    if (!std::isfinite(snr_db) || snr_db < kCalibrationMinSnrDb) {
        return MW_ERR_CALIBRATION_LOW_SNR;
    }

    // Leading-edge refinement: earliest lag within [peak_lag - 960, peak_lag] >= 0.70 * peak_val.
    const int32_t edge_start = std::max<int32_t>(0, peak_lag - kCalibrationSnrExcludeHalfSamples);
    const float edge_thresh = kCalibrationLeadingEdgeRatio * peak_val;
    int32_t leading_lag = peak_lag;
    for (int32_t lag = edge_start; lag <= peak_lag; ++lag) {
        if (std::fabs(g_re[static_cast<size_t>(lag)]) >= edge_thresh) {
            leading_lag = lag;
            break;
        }
    }

    out_metrics->latency_offset_samples_f32 = static_cast<float>(leading_lag);
    return MW_OK;
}

MwStatus analyze_phase34_voice_baseline(const float* samples,
                                        size_t sample_count,
                                        CalibrationPhase phase,
                                        float noise_floor_dbfs,
                                        CalibrationMetrics* out_metrics) noexcept {
    if (samples == nullptr || out_metrics == nullptr || sample_count < kFrameSizeSamples ||
        (phase != CalibrationPhase::CHEST_BASELINE && phase != CalibrationPhase::FALSETTO_BASELINE) ||
        !std::isfinite(noise_floor_dbfs)) {
        return MW_ERR_INVALID_ARG;
    }
    out_metrics->clear();

    FrameFrontend frontend;
    frontend.init();
    FrameFrontendOutput fe_out{};

    const size_t num_frames = (sample_count - kFrameSizeSamples) / kHopSamples + 1u;
    const float energy_gate_dbfs = noise_floor_dbfs + 6.0f;
    const bool compute_h1_h2 = (phase == CalibrationPhase::CHEST_BASELINE);

    std::vector<float> f0_vals;
    std::vector<float> hnr_vals;
    std::vector<float> cpp_vals;
    std::vector<float> h1_h2_vals;
    std::vector<float> rms_vals;
    f0_vals.reserve(num_frames);
    hnr_vals.reserve(num_frames);
    cpp_vals.reserve(num_frames);
    h1_h2_vals.reserve(num_frames);
    rms_vals.reserve(num_frames);

    for (size_t f = 0; f < num_frames; ++f) {
        frontend.process_frame(samples + f * kHopSamples, false, compute_h1_h2, &fe_out);
        const float rms_dbfs = fe_out.channels[MW_CH_RMS_DBFS];
        const bool voiced = (fe_out.best_pitch_conf >= 0.65f) &&
                            (rms_dbfs > energy_gate_dbfs) &&
                            (fe_out.best_f0_midi > 0.0f);
        if (!voiced) {
            continue;
        }
        f0_vals.push_back(fe_out.best_f0_midi);
        hnr_vals.push_back(fe_out.channels[MW_CH_HNR_DB]);
        cpp_vals.push_back(fe_out.channels[MW_CH_CPP_DB]);
        if (compute_h1_h2 && ((fe_out.flags & FLAG_H1_H2_VALID) != 0u)) {
            h1_h2_vals.push_back(fe_out.channels[MW_CH_H1_H2_DB]);
        }
        rms_vals.push_back(rms_dbfs);
    }

    const float voiced_ms = static_cast<float>(f0_vals.size()) * 10.0f;
    out_metrics->voiced_duration_ms = voiced_ms;
    out_metrics->noise_floor_dbfs = noise_floor_dbfs;

    if (voiced_ms < kCalibrationMinBaselineVoicedMs) {
        out_metrics->clear();
        out_metrics->noise_floor_dbfs = noise_floor_dbfs;
        out_metrics->voiced_duration_ms = voiced_ms;
        return MW_ERR_CALIBRATION_LOW_SNR;
    }

    std::sort(f0_vals.begin(), f0_vals.end());
    out_metrics->f0_median_midi = percentile_sorted(f0_vals, 0.5);
    out_metrics->f0_p10_midi = percentile_sorted(f0_vals, 0.1);
    out_metrics->f0_p90_midi = percentile_sorted(f0_vals, 0.9);
    out_metrics->hnr_median_db = median_copy(std::move(hnr_vals));
    out_metrics->cpp_median_db = median_copy(std::move(cpp_vals));
    out_metrics->h1_h2_median_db =
        (compute_h1_h2 && !h1_h2_vals.empty()) ? median_copy(std::move(h1_h2_vals)) : 0.0f;
    out_metrics->rms_median_dbfs = median_copy(std::move(rms_vals));
    return MW_OK;
}

MwStatus MetronomeSynth::configure(float bpm, int32_t sample_rate_hz) noexcept {
    if (!std::isfinite(bpm) || bpm < 40.0f || bpm > 240.0f || sample_rate_hz <= 0) {
        return MW_ERR_INVALID_ARG;
    }
    bpm_ = bpm;
    sample_rate_hz_ = sample_rate_hz;
    samples_per_beat_ = std::max<int64_t>(
        1, static_cast<int64_t>(std::llround(static_cast<double>(sample_rate_hz) * 60.0 /
                                             static_cast<double>(bpm))));
    click_total_samples_ = std::max<int32_t>(1, (sample_rate_hz * 12) / 1000);  // 12 ms
    click_env_decay_ = static_cast<float>(std::exp(-5.0 / static_cast<double>(click_total_samples_)));
    reset();
    configured_ = true;
    return MW_OK;
}

void MetronomeSynth::reset() noexcept {
    sample_in_beat_ = 0;
    beat_index_ = 0;
    click_samples_remaining_ = 0;
    click_phase_ = 0.0f;
    click_phase_inc_ = 0.0f;
    click_env_ = 0.0f;
}

void MetronomeSynth::render_add_stereo_i16(int16_t* stereo_lr, int32_t num_frames) noexcept {
    if (!configured_ || stereo_lr == nullptr || num_frames <= 0) {
        return;
    }
    constexpr float kTwoPi = static_cast<float>(2.0 * kCalibPi);
    constexpr float kClickPeakScale = 0.35f * 32767.0f;

    for (int32_t i = 0; i < num_frames; ++i) {
        if (sample_in_beat_ == 0) {
            const float freq_hz = (beat_index_ % 4 == 0) ? 1000.0f : 800.0f;
            click_phase_ = 0.0f;
            click_phase_inc_ = kTwoPi * freq_hz / static_cast<float>(sample_rate_hz_);
            click_env_ = (beat_index_ % 4 == 0) ? 1.0f : 0.72f;
            click_samples_remaining_ = click_total_samples_;
            beat_index_ = (beat_index_ + 1) % 4;
        }

        int32_t click_i16 = 0;
        if (click_samples_remaining_ > 0) {
            const float val = std::sin(click_phase_) * click_env_ * kClickPeakScale;
            click_i16 = static_cast<int32_t>(std::lrintf(val));
            click_phase_ += click_phase_inc_;
            if (click_phase_ >= kTwoPi) {
                click_phase_ -= kTwoPi;
            }
            click_env_ *= click_env_decay_;
            --click_samples_remaining_;
        }

        if (click_i16 != 0) {
            const int32_t l = std::clamp<int32_t>(static_cast<int32_t>(stereo_lr[2 * i]) + click_i16,
                                                  -32768, 32767);
            const int32_t r = std::clamp<int32_t>(static_cast<int32_t>(stereo_lr[2 * i + 1]) + click_i16,
                                                  -32768, 32767);
            stereo_lr[2 * i] = static_cast<int16_t>(l);
            stereo_lr[2 * i + 1] = static_cast<int16_t>(r);
        }

        ++sample_in_beat_;
        if (sample_in_beat_ >= samples_per_beat_) {
            sample_in_beat_ = 0;
        }
    }
}

void Tier0AudioGuard::reset() noexcept {
    raw_active_samples_ = 0;
    raw_clipped_samples_ = 0;
    voiced_frames_ = 0;
    voiced_clipped_frames_ = 0;
    voiced_rms_mean_ = 0.0;
    voiced_rms_m2_ = 0.0;
    seen_voiced_ = false;
    in_pause_ = false;
    pause_frames_ = 0;
    pause_rms_sum_ = 0.0;
    pause_count_ = 0;
    min_pause_floor_db_ = 0.0f;
    max_pause_floor_db_ = -120.0f;
    low_f0_voiced_frames_ = 0;
    hpf_e_80_250_sum_ = 0.0;
    hpf_e_250_1000_sum_ = 0.0;
    observed_raw_samples_ = 0;
    consecutive_zero_samples_ = 0;
    mic_silent_ = false;
    non_finite_count_ = 0;
    unvoiced_rms_ring_.fill(-120.0f);
    unvoiced_rms_head_ = 0;
    unvoiced_rms_count_ = 0;
    unvoiced_clamp_count_ = 0;
    unvoiced_total_count_ = 0;
}

void Tier0AudioGuard::observe_raw_samples(const int16_t* raw_samples, size_t count) noexcept {
    if (raw_samples == nullptr || count == 0u) {
        return;
    }
    double sum_sq = 0.0;
    uint64_t chunk_clipped = 0u;
    constexpr double kInv32768 = 1.0 / 32768.0;
    for (size_t i = 0; i < count; ++i) {
        const int32_t s = static_cast<int32_t>(raw_samples[i]);
        const int32_t abs_s = (s < 0) ? -s : s;
        ++observed_raw_samples_;
        if (s == 0) {
            ++consecutive_zero_samples_;
            if (consecutive_zero_samples_ >= kMicSilentSamplesThreshold) {
                mic_silent_ = true;
            }
        } else {
            consecutive_zero_samples_ = 0u;
        }
        const double norm = static_cast<double>(s) * kInv32768;
        sum_sq += norm * norm;
        if (abs_s >= static_cast<int32_t>(kRawClipThresholdI16)) {
            ++chunk_clipped;
        }
    }
    const double rms = std::sqrt(sum_sq / static_cast<double>(count));
    const float chunk_dbfs = (rms > 1e-6) ? static_cast<float>(20.0 * std::log10(rms)) : -120.0f;
    if (chunk_dbfs >= kActiveFrameRmsThresholdDbfs) {
        raw_active_samples_ += count;
        raw_clipped_samples_ += chunk_clipped;
    }
}

void Tier0AudioGuard::finish_current_pause() noexcept {
    if (!in_pause_) {
        return;
    }
    if (pause_frames_ >= kMinPauseFrames) {
        const float pause_mean = static_cast<float>(pause_rms_sum_ / static_cast<double>(pause_frames_));
        if (pause_count_ == 0u) {
            min_pause_floor_db_ = pause_mean;
            max_pause_floor_db_ = pause_mean;
        } else {
            min_pause_floor_db_ = std::min(min_pause_floor_db_, pause_mean);
            max_pause_floor_db_ = std::max(max_pause_floor_db_, pause_mean);
        }
        ++pause_count_;
    }
    in_pause_ = false;
    pause_frames_ = 0;
    pause_rms_sum_ = 0.0;
}

void Tier0AudioGuard::record_noise_floor_sample(float rms_dbfs) noexcept {
    const float clamped = std::clamp(rms_dbfs, kNoiseFloorMinClampDbfs, kNoiseFloorMaxClampDbfs);
    unvoiced_rms_ring_[unvoiced_rms_head_] = clamped;
    unvoiced_rms_head_ = (unvoiced_rms_head_ + 1u) % kNoiseFloorHistMax;
    if (unvoiced_rms_count_ < kNoiseFloorHistMax) {
        ++unvoiced_rms_count_;
    }
    ++unvoiced_total_count_;
    if (clamped <= kNoiseFloorClampRatioThreshDbfs) {
        ++unvoiced_clamp_count_;
    }
}

void Tier0AudioGuard::observe_frame(const FrameFrontendOutput& fe,
                                    const int16_t* raw_hop_optional,
                                    size_t hop_len) noexcept {
    non_finite_count_ += fe.non_finite_count;

    const float rms_dbfs = fe.channels[MW_CH_RMS_DBFS];

    if (raw_hop_optional != nullptr && hop_len > 0u) {
        observe_raw_samples(raw_hop_optional, hop_len);
    }

    const bool voiced = ((fe.flags & FLAG_VOICED) != 0u);
    const bool clipped = ((fe.flags & FLAG_CLIPPED) != 0u);

    if (voiced) {
        finish_current_pause();
        seen_voiced_ = true;
        ++voiced_frames_;
        if (clipped) {
            ++voiced_clipped_frames_;
        }
        if (std::isfinite(rms_dbfs)) {
            const double delta = static_cast<double>(rms_dbfs) - voiced_rms_mean_;
            voiced_rms_mean_ += delta / static_cast<double>(voiced_frames_);
            const double delta2 = static_cast<double>(rms_dbfs) - voiced_rms_mean_;
            voiced_rms_m2_ += delta * delta2;
        }
        if (fe.best_f0_hz > 0.0f && fe.best_f0_hz < kHpfMaxF0Hz) {
            ++low_f0_voiced_frames_;
            if (std::isfinite(fe.band_energy_80_250) && fe.band_energy_80_250 >= 0.0f) {
                hpf_e_80_250_sum_ += static_cast<double>(fe.band_energy_80_250);
            }
            if (std::isfinite(fe.band_energy_250_1000) && fe.band_energy_250_1000 >= 0.0f) {
                hpf_e_250_1000_sum_ += static_cast<double>(fe.band_energy_250_1000);
            }
        }
    } else {
        if (std::isfinite(rms_dbfs)) {
            record_noise_floor_sample(rms_dbfs);
            if (seen_voiced_) {
                in_pause_ = true;
                ++pause_frames_;
                pause_rms_sum_ += static_cast<double>(rms_dbfs);
            }
        }
    }
}

float Tier0AudioGuard::raw_clip_ratio() const noexcept {
    if (raw_active_samples_ == 0u) {
        return 0.0f;
    }
    const double ratio =
        static_cast<double>(raw_clipped_samples_) / static_cast<double>(raw_active_samples_);
    return static_cast<float>(std::clamp(ratio, 0.0, 1.0));
}

float Tier0AudioGuard::clip_ratio_voiced() const noexcept {
    if (voiced_frames_ == 0u) {
        return 0.0f;
    }
    const double ratio =
        static_cast<double>(voiced_clipped_frames_) / static_cast<double>(voiced_frames_);
    return static_cast<float>(std::clamp(ratio, 0.0, 1.0));
}

bool Tier0AudioGuard::agc_suspected() const noexcept {
    if (voiced_frames_ < kAgcMinVoicedFrames) {
        return false;
    }
    uint32_t total_pauses = pause_count_;
    float min_p = min_pause_floor_db_;
    float max_p = max_pause_floor_db_;
    if (in_pause_ && pause_frames_ >= kMinPauseFrames) {
        const float cur_mean = static_cast<float>(pause_rms_sum_ / static_cast<double>(pause_frames_));
        if (total_pauses == 0u) {
            min_p = cur_mean;
            max_p = cur_mean;
        } else {
            min_p = std::min(min_p, cur_mean);
            max_p = std::max(max_p, cur_mean);
        }
        ++total_pauses;
    }
    if (total_pauses < kAgcMinPauses) {
        return false;
    }
    const double variance =
        (voiced_frames_ > 1u) ? (voiced_rms_m2_ / static_cast<double>(voiced_frames_ - 1u)) : 0.0;
    const float voiced_sd = static_cast<float>(std::sqrt(std::max(0.0, variance)));
    const float pause_spread = max_p - min_p;
    return (voiced_sd < kAgcMaxVoicedRmsSdDb) && (pause_spread > kAgcMinPauseFloorSpreadDb);
}

bool Tier0AudioGuard::hpf_suspected() const noexcept {
    if (low_f0_voiced_frames_ < kHpfMinLowF0Frames) {
        return false;
    }
    if (hpf_e_250_1000_sum_ <= static_cast<double>(kEpsilonPower)) {
        return false;
    }
    const double ratio_db =
        10.0 * std::log10((hpf_e_80_250_sum_ + static_cast<double>(kEpsilonPower)) /
                          (hpf_e_250_1000_sum_ + static_cast<double>(kEpsilonPower)));
    return ratio_db < static_cast<double>(kHpfThresholdDb);
}

void Tier0AudioGuard::fill_ratios(float out_ratios[6],
                                  float fallback_noise_floor_dbfs,
                                  float fallback_floor_clamp_ratio) const noexcept {
    if (out_ratios == nullptr) {
        return;
    }
    out_ratios[0] = raw_clip_ratio();
    out_ratios[1] = clip_ratio_voiced();
    out_ratios[2] = agc_suspected() ? 1.0f : 0.0f;
    out_ratios[3] = hpf_suspected() ? 1.0f : 0.0f;

    if (unvoiced_rms_count_ >= 10u) {
        std::array<float, kNoiseFloorHistMax> copy{};
        for (size_t i = 0; i < unvoiced_rms_count_; ++i) {
            copy[i] = unvoiced_rms_ring_[i];
        }
        std::sort(copy.begin(), copy.begin() + static_cast<std::ptrdiff_t>(unvoiced_rms_count_));
        const size_t p30_idx = ((unvoiced_rms_count_ - 1u) * 3u) / 10u;
        out_ratios[4] = copy[p30_idx];
        out_ratios[5] = (unvoiced_total_count_ > 0u)
                            ? (static_cast<float>(unvoiced_clamp_count_) /
                               static_cast<float>(unvoiced_total_count_))
                            : fallback_floor_clamp_ratio;
    } else {
        out_ratios[4] = fallback_noise_floor_dbfs;
        out_ratios[5] = fallback_floor_clamp_ratio;
    }
}

}  // namespace miswolf
