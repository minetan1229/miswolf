#include "miswolf/frame_frontend.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace miswolf {

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr float kDfHz = static_cast<float>(kSampleRateHz) / static_cast<float>(kFrontendFftSize);  // 11.71875 Hz
constexpr float kMinValidMidi = 36.0f;
constexpr float kMaxValidMidi = 96.0f;
constexpr float kYinThreshold = 0.15f;

// Exact precomputed FFT bin bounds for 48,000 Hz / 4096-pt FFT (df = 11.71875 Hz).
constexpr size_t kBin80HzLo = 7u;      // 7 * 11.71875 = 82.03125 Hz >= 80 Hz
constexpr size_t kBin250HzHi = 21u;    // 21 * 11.71875 = 246.09375 Hz <= 250 Hz
constexpr size_t kBin250HzLo = 22u;    // 22 * 11.71875 = 257.8125 Hz >= 250 Hz
constexpr size_t kBin1000HzHi = 85u;   // 85 * 11.71875 = 996.09375 Hz <= 1000 Hz
constexpr size_t kBin2500HzLo = 214u;  // 214 * 11.71875 = 2507.8125 Hz >= 2500 Hz
constexpr size_t kBin4000HzHi = 341u;  // 341 * 11.71875 = 3996.09375 Hz <= 4000 Hz
constexpr size_t kBin8000HzHi = 682u;  // 682 * 11.71875 = 7992.1875 Hz <= 8000 Hz

// Compile-time precomputed linear regression constants for CPP over q in [23, 738].
constexpr size_t kCppQMin = 23u;
constexpr size_t kCppQMax = 738u;
constexpr size_t kCppCount = kCppQMax - kCppQMin + 1u;  // 716

constexpr double compute_sum_q() {
    double s = 0.0;
    for (size_t q = kCppQMin; q <= kCppQMax; ++q) {
        s += static_cast<double>(q);
    }
    return s;
}

constexpr double compute_sum_q2() {
    double s = 0.0;
    for (size_t q = kCppQMin; q <= kCppQMax; ++q) {
        s += static_cast<double>(q) * static_cast<double>(q);
    }
    return s;
}

constexpr double kCppSumQ = compute_sum_q();
constexpr double kCppSumQ2 = compute_sum_q2();
constexpr double kCppDenom = static_cast<double>(kCppCount) * kCppSumQ2 - kCppSumQ * kCppSumQ;

inline float sanitize_float(float v, float fallback = 0.0f) noexcept {
    return std::isfinite(v) ? v : fallback;
}

}  // namespace

float FrameFrontend::hz_to_midi(float hz) noexcept {
    if (!(hz > 0.0f) || !std::isfinite(hz)) {
        return 0.0f;
    }
    return 69.0f + 12.0f * std::log2(hz / 440.0f);
}

float FrameFrontend::midi_to_hz(float midi) noexcept {
    if (!std::isfinite(midi) || midi <= 0.0f) {
        return 0.0f;
    }
    return 440.0f * std::pow(2.0f, (midi - 69.0f) / 12.0f);
}

void FrameFrontend::init() {
    fft_.init(kFrontendFftSize);

    hann_window_.resize(kFrameSizeSamples);
    for (size_t n = 0; n < kFrameSizeSamples; ++n) {
        hann_window_[n] = static_cast<float>(
            0.5 * (1.0 - std::cos(2.0 * kPi * static_cast<double>(n) / static_cast<double>(kFrameSizeSamples))));
    }

    // Precompute normalized Hann window autocorrelation r_w[tau] for Boersma 1993 HNR.
    hann_autocorr_norm_.resize(kYinSearchMax + 1u, 1.0);
    double r_w0 = 0.0;
    for (size_t n = 0; n < kFrameSizeSamples; ++n) {
        const double w = static_cast<double>(hann_window_[n]);
        r_w0 += w * w;
    }
    const double inv_rw0 = (r_w0 > 1e-12) ? (1.0 / r_w0) : 0.0;
    for (size_t tau = 0; tau <= kYinSearchMax; ++tau) {
        double acc = 0.0;
        const size_t limit = kFrameSizeSamples - tau;
        for (size_t n = 0; n < limit; ++n) {
            acc += static_cast<double>(hann_window_[n]) * static_cast<double>(hann_window_[n + tau]);
        }
        hann_autocorr_norm_[tau] = acc * inv_rw0;
    }

    clean_buf_.assign(kFrameSizeSamples, 0.0f);
    windowed_buf_.assign(kFrameSizeSamples, 0.0f);
    fft_real_.assign(kFrontendFftSize, 0.0f);
    fft_imag_.assign(kFrontendFftSize, 0.0f);
    yin_a_real_.assign(kFrontendFftSize, 0.0f);
    yin_a_imag_.assign(kFrontendFftSize, 0.0f);
    yin_b_real_.assign(kFrontendFftSize, 0.0f);
    yin_b_imag_.assign(kFrontendFftSize, 0.0f);
    mag_spectrum_.assign(kFrontendSpectrumBins, 0.0f);
    prev_norm_mag_.assign(kFrontendSpectrumBins, 0.0f);
    yin_prefix_sq_.assign(kFrameSizeSamples + 1u, 0.0);
    yin_diff_.assign(kYinTauComputeMax + 1u, 0.0);
    yin_cmnd_.assign(kYinTauComputeMax + 1u, 1.0);
    initialized_ = true;
    has_prev_frame_ = false;
}

void FrameFrontend::reset_state() noexcept {
    std::fill(prev_norm_mag_.begin(), prev_norm_mag_.end(), 0.0f);
    has_prev_frame_ = false;
}

float FrameFrontend::compute_hnr_db(const float* windowed_2048, float f0_hz) const noexcept {
    if (!initialized_ || !windowed_2048 || !(f0_hz > 0.0f) || !std::isfinite(f0_hz)) {
        return 0.0f;
    }
    const double tau_clamped = std::clamp(
        static_cast<double>(kSampleRateHz) / static_cast<double>(f0_hz),
        static_cast<double>(kYinSearchMin),
        static_cast<double>(kYinSearchMax));
    const size_t tau0 = static_cast<size_t>(std::lround(tau_clamped));

    double r0 = 0.0;
    for (size_t n = 0; n < kFrameSizeSamples; ++n) {
        const double v = static_cast<double>(windowed_2048[n]);
        r0 += v * v;
    }
    if (r0 <= 1e-12) {
        return 0.0f;
    }

    double r_tau = 0.0;
    const size_t limit = kFrameSizeSamples - tau0;
    for (size_t n = 0; n < limit; ++n) {
        r_tau += static_cast<double>(windowed_2048[n]) * static_cast<double>(windowed_2048[n + tau0]);
    }

    const double rw = std::max(hann_autocorr_norm_[tau0], 1e-6);
    const double r_corr = std::clamp((r_tau / r0) / rw, 0.0099, 0.9999);
    const double hnr = 10.0 * std::log10(r_corr / (1.0 - r_corr));
    return sanitize_float(static_cast<float>(std::clamp(hnr, -20.0, 40.0)), 0.0f);
}

float FrameFrontend::compute_cpp_db() noexcept {
    // Log magnitude spectrum L[k] = 20 * log10(max(M[k], 1e-6f)), conjugate-symmetric.
    for (size_t k = 0; k < kFrontendSpectrumBins; ++k) {
        const float mag = std::max(mag_spectrum_[k], 1e-6f);
        fft_real_[k] = 20.0f * std::log10(mag);
        fft_imag_[k] = 0.0f;
    }
    for (size_t k = 1; k < kFrontendFftSize / 2u; ++k) {
        fft_real_[kFrontendFftSize - k] = fft_real_[k];
        fft_imag_[kFrontendFftSize - k] = 0.0f;
    }

    // 1/N_fft normalized IFFT yields real cepstrum c[q] in fft_real_[q].
    fft_.inverse_complex(fft_real_.data(), fft_imag_.data());

    double sum_c = 0.0;
    double sum_qc = 0.0;
    size_t q_peak = kCppQMin;
    double c_peak = static_cast<double>(fft_real_[kCppQMin]);

    for (size_t q = kCppQMin; q <= kCppQMax; ++q) {
        const double c = static_cast<double>(fft_real_[q]);
        sum_c += c;
        sum_qc += static_cast<double>(q) * c;
        if (c > c_peak) {
            c_peak = c;
            q_peak = q;
        }
    }

    const double slope = (static_cast<double>(kCppCount) * sum_qc - kCppSumQ * sum_c) / kCppDenom;
    const double intercept = (sum_c - slope * kCppSumQ) / static_cast<double>(kCppCount);
    const double c_hat = slope * static_cast<double>(q_peak) + intercept;
    return sanitize_float(static_cast<float>(std::clamp(c_peak - c_hat, 0.0, 30.0)), 0.0f);
}

float FrameFrontend::compute_h1_h2_db(float f0_hz) const noexcept {
    if (f0_hz < 150.0f || f0_hz > 350.0f) {
        return 0.0f;
    }

    auto interp_peak_db = [this](float target_hz) noexcept -> float {
        const int k0 = static_cast<int>(std::lround(target_hz / kDfHz));
        if (k0 < 1 || k0 >= static_cast<int>(kFrontendSpectrumBins) - 1) {
            return -120.0f;
        }
        const double lm = 20.0 * std::log10(std::max(static_cast<double>(mag_spectrum_[static_cast<size_t>(k0 - 1)]), 1e-6));
        const double l0 = 20.0 * std::log10(std::max(static_cast<double>(mag_spectrum_[static_cast<size_t>(k0)]), 1e-6));
        const double lp = 20.0 * std::log10(std::max(static_cast<double>(mag_spectrum_[static_cast<size_t>(k0 + 1)]), 1e-6));
        const double denom = lm - 2.0 * l0 + lp;
        if (denom < -1e-12) {
            const double delta = std::clamp(0.5 * (lm - lp) / denom, -0.5, 0.5);
            return static_cast<float>(l0 + 0.5 * (lp - lm) * delta + 0.5 * denom * delta * delta);
        }
        return static_cast<float>(l0);
    };

    const float h1 = interp_peak_db(f0_hz);
    const float h2 = interp_peak_db(2.0f * f0_hz);
    return sanitize_float(std::clamp(h1 - h2, -30.0f, 30.0f), 0.0f);
}

void FrameFrontend::compute_yin_candidates(const float* clean_2048,
                                           FrameYinCandidates* out_yin,
                                           float* out_best_midi,
                                           float* out_best_hz,
                                           float* out_best_conf) noexcept {
    *out_yin = FrameYinCandidates{};
    *out_best_midi = 0.0f;
    *out_best_hz = 0.0f;
    *out_best_conf = 0.0f;

    // Prefix sum of squares over B = x[0..1762] for O(1) drift-free e_tau lookup.
    const size_t b_len = kYinWindowSize + kYinTauComputeMax;  // 1763 <= 2048
    yin_prefix_sq_[0] = 0.0;
    for (size_t j = 0; j < b_len; ++j) {
        const double v = static_cast<double>(clean_2048[j]);
        yin_prefix_sq_[j + 1u] = yin_prefix_sq_[j] + v * v;
    }
    const double e0 = yin_prefix_sq_[kYinWindowSize];
    if (e0 <= 1e-12) {
        return;
    }

    // FFT cross-correlation: r(tau) = IFFT(conj(FFT(A)) * FFT(B))[tau]
    std::memcpy(yin_a_real_.data(), clean_2048, kYinWindowSize * sizeof(float));
    std::fill(yin_a_real_.begin() + static_cast<ptrdiff_t>(kYinWindowSize), yin_a_real_.end(), 0.0f);
    std::fill(yin_a_imag_.begin(), yin_a_imag_.end(), 0.0f);

    std::memcpy(yin_b_real_.data(), clean_2048, b_len * sizeof(float));
    std::fill(yin_b_real_.begin() + static_cast<ptrdiff_t>(b_len), yin_b_real_.end(), 0.0f);
    std::fill(yin_b_imag_.begin(), yin_b_imag_.end(), 0.0f);

    fft_.forward_complex(yin_a_real_.data(), yin_a_imag_.data());
    fft_.forward_complex(yin_b_real_.data(), yin_b_imag_.data());

    for (size_t k = 0; k < kFrontendFftSize; ++k) {
        const float ar = yin_a_real_[k];
        const float ai = yin_a_imag_[k];
        const float br = yin_b_real_[k];
        const float bi = yin_b_imag_[k];
        yin_a_real_[k] = ar * br + ai * bi;
        yin_a_imag_[k] = ar * bi - ai * br;
    }
    fft_.inverse_complex(yin_a_real_.data(), yin_a_imag_.data());

    // Compute d(tau) and CMND d'(tau) for tau in [1..739].
    double running_sum = 0.0;
    yin_diff_[0] = 0.0;
    yin_cmnd_[0] = 1.0;

    for (size_t tau = kYinTauComputeMin; tau <= kYinTauComputeMax; ++tau) {
        const double e_tau = std::max(0.0, yin_prefix_sq_[tau + kYinWindowSize] - yin_prefix_sq_[tau]);
        const double r_tau = static_cast<double>(yin_a_real_[tau]);
        const double d = std::max(0.0, e0 + e_tau - 2.0 * r_tau);
        yin_diff_[tau] = d;
        running_sum += d;

        if (tau >= kYinCmndMin) {
            if (running_sum <= 1e-12) {
                yin_cmnd_[tau] = 1.0;
            } else {
                yin_cmnd_[tau] = d * static_cast<double>(tau) / running_sum;
            }
        }
    }

    // Collect local minima in tau in [23..738].
    struct RawMin {
        size_t tau;
        float f0_midi;
        float f0_hz;
        float conf;
        float cmnd;
    };
    std::array<RawMin, 64> minima{};
    size_t num_minima = 0;

    auto eval_tau = [this](size_t tau, RawMin* out_m) noexcept -> bool {
        const double ym = yin_cmnd_[tau - 1u];
        const double y0 = yin_cmnd_[tau];
        const double yp = yin_cmnd_[tau + 1u];
        const double denom = ym - 2.0 * y0 + yp;
        double delta = 0.0;
        double y_hat = y0;
        if (denom > 1e-12) {
            delta = std::clamp(0.5 * (ym - yp) / denom, -0.5, 0.5);
            y_hat = y0 + 0.5 * (yp - ym) * delta + 0.5 * denom * delta * delta;
        }
        const double tau_hat = std::max(static_cast<double>(tau) + delta, 1.0);
        const float hz = static_cast<float>(static_cast<double>(kSampleRateHz) / tau_hat);
        const float midi = hz_to_midi(hz);
        if (midi < kMinValidMidi || midi > kMaxValidMidi) {
            return false;
        }
        const float conf = static_cast<float>(std::clamp(1.0 - std::max(0.0, y_hat), 0.0, 1.0));
        out_m->tau = tau;
        out_m->f0_midi = midi;
        out_m->f0_hz = hz;
        out_m->conf = conf;
        out_m->cmnd = static_cast<float>(y0);
        return true;
    };

    int first_below_thresh_raw_idx = -1;
    for (size_t tau = kYinSearchMin; tau <= kYinSearchMax; ++tau) {
        if (yin_cmnd_[tau] <= yin_cmnd_[tau - 1u] && yin_cmnd_[tau] < yin_cmnd_[tau + 1u]) {
            RawMin m{};
            if (eval_tau(tau, &m)) {
                const bool is_first_fundamental = (first_below_thresh_raw_idx < 0 && m.cmnd < kYinThreshold);
                if (num_minima < minima.size()) {
                    if (is_first_fundamental) {
                        first_below_thresh_raw_idx = static_cast<int>(num_minima);
                    }
                    minima[num_minima++] = m;
                } else {
                    size_t worst = 0;
                    for (size_t i = 1; i < minima.size(); ++i) {
                        if (static_cast<int>(i) == first_below_thresh_raw_idx) continue;
                        if (static_cast<int>(worst) == first_below_thresh_raw_idx ||
                            minima[i].conf < minima[worst].conf) {
                            worst = i;
                        }
                    }
                    if (is_first_fundamental) {
                        minima[worst] = m;
                        first_below_thresh_raw_idx = static_cast<int>(worst);
                    } else if (static_cast<int>(worst) != first_below_thresh_raw_idx && m.conf > minima[worst].conf) {
                        minima[worst] = m;
                    }
                }
            }
        }
    }

    if (num_minima == 0) {
        size_t best_tau = kYinSearchMin;
        double best_v = yin_cmnd_[kYinSearchMin];
        for (size_t tau = kYinSearchMin + 1u; tau <= kYinSearchMax; ++tau) {
            if (yin_cmnd_[tau] < best_v) {
                best_v = yin_cmnd_[tau];
                best_tau = tau;
            }
        }
        RawMin m{};
        if (eval_tau(best_tau, &m)) {
            minima[0] = m;
            num_minima = 1;
            if (m.cmnd < kYinThreshold) {
                first_below_thresh_raw_idx = 0;
            }
        }
    }

    if (num_minima == 0) {
        return;
    }

    size_t best_raw_idx = 0;
    if (first_below_thresh_raw_idx >= 0) {
        best_raw_idx = static_cast<size_t>(first_below_thresh_raw_idx);
    } else {
        for (size_t i = 1; i < num_minima; ++i) {
            if (minima[i].conf > minima[best_raw_idx].conf) {
                best_raw_idx = i;
            }
        }
    }
    *out_best_midi = minima[best_raw_idx].f0_midi;
    *out_best_hz = minima[best_raw_idx].f0_hz;
    *out_best_conf = minima[best_raw_idx].conf;

    const size_t fundamental_tau = (first_below_thresh_raw_idx >= 0)
        ? minima[static_cast<size_t>(first_below_thresh_raw_idx)].tau
        : 0u;
    const RawMin fundamental_saved = (first_below_thresh_raw_idx >= 0)
        ? minima[static_cast<size_t>(first_below_thresh_raw_idx)]
        : RawMin{};

    for (size_t i = 1; i < num_minima; ++i) {
        const RawMin key = minima[i];
        size_t j = i;
        while (j > 0 && minima[j - 1u].conf < key.conf) {
            minima[j] = minima[j - 1u];
            --j;
        }
        minima[j] = key;
    }

    const size_t keep = std::min(num_minima, kYinTopM);
    out_yin->count = static_cast<uint8_t>(keep);
    out_yin->first_fundamental_idx = -1;

    for (size_t i = 0; i < keep; ++i) {
        out_yin->candidates[i].f0_midi = minima[i].f0_midi;
        out_yin->candidates[i].confidence = minima[i].conf;
        if (fundamental_tau != 0u && minima[i].tau == fundamental_tau) {
            out_yin->first_fundamental_idx = static_cast<int8_t>(i);
        }
    }

    if (fundamental_tau != 0u && out_yin->first_fundamental_idx < 0 && keep > 0) {
        const size_t slot = keep - 1u;
        out_yin->candidates[slot].f0_midi = fundamental_saved.f0_midi;
        out_yin->candidates[slot].confidence = fundamental_saved.conf;
        out_yin->first_fundamental_idx = static_cast<int8_t>(slot);
    }
}

void FrameFrontend::process_frame(const float* samples_2048,
                                  bool discontinuity,
                                  bool compute_h1_h2_candidate,
                                  FrameFrontendOutput* out) noexcept {
    if (!out) {
        return;
    }
    *out = FrameFrontendOutput{};
    if (!samples_2048 || !initialized_) {
        return;
    }

    // 1. Entry sanitization (Sticky NaN prevention) + RMS + clipping check.
    double sum_sq = 0.0;
    bool clipped = false;
    uint32_t non_finite = 0;

    for (size_t n = 0; n < kFrameSizeSamples; ++n) {
        float x = samples_2048[n];
        if (!std::isfinite(x)) {
            x = 0.0f;
            ++non_finite;
        }
        clean_buf_[n] = x;
        if (std::fabs(x) >= 0.99f) {
            clipped = true;
        }
        sum_sq += static_cast<double>(x) * static_cast<double>(x);
        windowed_buf_[n] = x * hann_window_[n];
    }

    out->non_finite_count = non_finite;
    if (clipped) {
        out->flags |= FLAG_CLIPPED;
    }
    if (discontinuity) {
        out->flags |= FLAG_DISCONTINUITY;
    }

    const double rms = std::sqrt(sum_sq / static_cast<double>(kFrameSizeSamples));
    const float rms_dbfs = sanitize_float(
        std::clamp(20.0f * std::log10(std::max(static_cast<float>(rms), 1e-6f)), -120.0f, 0.0f),
        -120.0f);
    out->channels[MW_CH_RMS_DBFS] = rms_dbfs;

    // 2. Hann-windowed 4096-pt forward FFT.
    std::memcpy(fft_real_.data(), windowed_buf_.data(), kFrameSizeSamples * sizeof(float));
    std::fill(fft_real_.begin() + static_cast<ptrdiff_t>(kFrameSizeSamples), fft_real_.end(), 0.0f);
    std::fill(fft_imag_.begin(), fft_imag_.end(), 0.0f);
    fft_.forward_complex(fft_real_.data(), fft_imag_.data());

    // Magnitude spectrum M_t[k] for k = 0..2048 + spectral features (branchless bin ranges, no std::hypot).
    double norm_sq = 0.0;
    double centroid_num = 0.0;
    double centroid_den = 0.0;
    double e_core = 0.0;
    double e_band = 0.0;
    double e_80_250 = 0.0;
    double e_250_1000 = 0.0;

    {
        const double re0 = static_cast<double>(fft_real_[0]);
        const double im0 = static_cast<double>(fft_imag_[0]);
        mag_spectrum_[0] = static_cast<float>(std::sqrt(re0 * re0 + im0 * im0));
    }

    for (size_t k = 1; k < kFrontendSpectrumBins; ++k) {
        const double re = static_cast<double>(fft_real_[k]);
        const double im = static_cast<double>(fft_imag_[k]);
        const double md2 = re * re + im * im;
        const double md = std::sqrt(md2);
        mag_spectrum_[k] = static_cast<float>(md);
        norm_sq += md2;

        centroid_num += static_cast<double>(k) * md;
        centroid_den += md;

        if (k >= kBin80HzLo && k <= kBin8000HzHi) {
            e_band += md2;
            if (k <= kBin250HzHi) {
                e_80_250 += md2;
            } else if (k >= kBin250HzLo && k <= kBin1000HzHi) {
                e_250_1000 += md2;
            } else if (k >= kBin2500HzLo && k <= kBin4000HzHi) {
                e_core += md2;
            }
        }
    }

    out->band_energy_80_250 = sanitize_float(static_cast<float>(e_80_250), 0.0f);
    out->band_energy_250_1000 = sanitize_float(static_cast<float>(e_250_1000), 0.0f);

    // Spectral flux (ch 6).
    const float norm_t = std::max(static_cast<float>(std::sqrt(norm_sq)), 1e-6f);
    const float inv_norm_t = 1.0f / norm_t;
    double flux_sq = 0.0;
    for (size_t k = 1; k < kFrontendSpectrumBins; ++k) {
        const float m_hat = mag_spectrum_[k] * inv_norm_t;
        if (has_prev_frame_) {
            const float diff = m_hat - prev_norm_mag_[k];
            if (diff > 0.0f) {
                flux_sq += static_cast<double>(diff) * static_cast<double>(diff);
            }
        }
        prev_norm_mag_[k] = m_hat;
    }
    const float flux = has_prev_frame_
        ? sanitize_float(std::clamp(static_cast<float>(std::sqrt(flux_sq)), 0.0f, 1e6f), 0.0f)
        : 0.0f;
    has_prev_frame_ = true;
    out->channels[MW_CH_SPECTRAL_FLUX] = flux;

    // Singer core ratio dB (ch 7): [2500, 4000] / [80, 8000].
    const double core_ratio = 10.0 * std::log10(std::max(e_core, 1e-12) / std::max(e_band, 1e-12));
    out->channels[MW_CH_SINGER_CORE_DB] = sanitize_float(
        static_cast<float>(std::clamp(core_ratio, -40.0, 20.0)), 0.0f);

    // Spectral centroid Hz (ch 8).
    const float centroid_hz = sanitize_float(
        static_cast<float>((centroid_num * static_cast<double>(kDfHz)) / std::max(centroid_den, 1e-12)), 0.0f);
    out->channels[MW_CH_CENTROID_HZ] = centroid_hz;

    // 3. YIN FFT cross-correlation & Top-M candidates.
    compute_yin_candidates(clean_buf_.data(),
                           &out->yin,
                           &out->best_f0_midi,
                           &out->best_f0_hz,
                           &out->best_pitch_conf);

    out->channels[MW_CH_F0_MIDI] = sanitize_float(out->best_f0_midi, 0.0f);
    out->channels[MW_CH_PITCH_CONF] = sanitize_float(out->best_pitch_conf, 0.0f);

    // 4. Conditional CPP (ch 5): only for voiced candidates (rms >= -65 dBFS && pitch_conf >= 0.50).
    if (rms_dbfs >= -65.0f && out->best_pitch_conf >= 0.50f) {
        out->channels[MW_CH_CPP_DB] = compute_cpp_db();
    } else {
        out->channels[MW_CH_CPP_DB] = 0.0f;
    }

    // 5. Boersma 1993 windowed time-domain HNR (ch 4).
    if (out->best_f0_hz > 0.0f && rms_dbfs >= -65.0f) {
        out->channels[MW_CH_HNR_DB] = compute_hnr_db(windowed_buf_.data(), out->best_f0_hz);
    } else {
        out->channels[MW_CH_HNR_DB] = 0.0f;
    }

    // 6. H1-H2 candidate (ch 9, validated in offline finalizer for source_type == 3).
    if (compute_h1_h2_candidate && out->best_f0_hz >= 150.0f && out->best_f0_hz <= 350.0f) {
        out->channels[MW_CH_H1_H2_DB] = compute_h1_h2_db(out->best_f0_hz);
        out->h1_h2_ref_f0_midi = sanitize_float(out->best_f0_midi, 0.0f);
    } else {
        out->channels[MW_CH_H1_H2_DB] = 0.0f;
        out->h1_h2_ref_f0_midi = 0.0f;
    }

    // Final output sanitization guard.
    for (float& ch : out->channels) {
        ch = sanitize_float(ch, 0.0f);
    }
}

void RealtimePitchTracker::init(bool allocate_frontend) {
    if (allocate_frontend) {
        frontend_.init();
    }
    initialized_ = true;
    reset();
}

void RealtimePitchTracker::reset() noexcept {
    frontend_.reset_state();
    median3_buf_.fill(0.0f);
    median3_count_ = 0;
    vib_ring_.fill(0.0f);
    vib_head_ = 0;
    vib_count_ = 0;
}

float RealtimePitchTracker::median3(float a, float b, float c) noexcept {
    if (a > b) std::swap(a, b);
    if (b > c) std::swap(b, c);
    if (a > b) std::swap(a, b);
    return b;
}

float RealtimePitchTracker::compute_vibrato_center_median() const noexcept {
    if (vib_count_ == 0) {
        return 0.0f;
    }
    std::array<float, kVibWindow> sorted{};
    for (size_t i = 0; i < vib_count_; ++i) {
        sorted[i] = vib_ring_[i];
    }
    for (size_t i = 1; i < vib_count_; ++i) {
        const float key = sorted[i];
        size_t j = i;
        while (j > 0 && sorted[j - 1u] > key) {
            sorted[j] = sorted[j - 1u];
            --j;
        }
        sorted[j] = key;
    }
    if ((vib_count_ & 1u) != 0u) {
        return sorted[vib_count_ / 2u];
    }
    return 0.5f * (sorted[vib_count_ / 2u - 1u] + sorted[vib_count_ / 2u]);
}

void RealtimePitchTracker::process_frontend_output(const FrameFrontendOutput& fe,
                                                   RealtimePitchFrame* out) noexcept {
    if (!out) {
        return;
    }
    *out = RealtimePitchFrame{};

    const float rms_dbfs = fe.channels[MW_CH_RMS_DBFS];
    const float conf = fe.best_pitch_conf;
    const float raw_midi = fe.best_f0_midi;
    const bool discontinuity = (fe.flags & FLAG_DISCONTINUITY) != 0u;

    out->rms_dbfs = rms_dbfs;
    out->pitch_confidence = conf;
    out->non_finite_count = fe.non_finite_count;
    out->flags = fe.flags;

    const bool voiced = (rms_dbfs >= -55.0f) && (conf >= 0.65f) &&
                        (raw_midi >= kMinValidMidi) && (raw_midi <= kMaxValidMidi) &&
                        !discontinuity;

    if (!voiced) {
        median3_count_ = 0;
        out->raw_f0_midi = 0.0f;
        out->smoothed_f0_midi = 0.0f;
        out->vibrato_center_midi = 0.0f;
        return;
    }

    out->flags |= FLAG_VOICED;
    out->raw_f0_midi = raw_midi;

    // Causal 3-frame median filter.
    if (median3_count_ == 0) {
        median3_buf_[0] = raw_midi;
        median3_count_ = 1;
        out->smoothed_f0_midi = raw_midi;
    } else if (median3_count_ == 1) {
        median3_buf_[1] = raw_midi;
        median3_count_ = 2;
        out->smoothed_f0_midi = 0.5f * (median3_buf_[0] + median3_buf_[1]);
    } else if (median3_count_ == 2) {
        median3_buf_[2] = raw_midi;
        median3_count_ = 3;
        out->smoothed_f0_midi = median3(median3_buf_[0], median3_buf_[1], median3_buf_[2]);
    } else {
        median3_buf_[0] = median3_buf_[1];
        median3_buf_[1] = median3_buf_[2];
        median3_buf_[2] = raw_midi;
        out->smoothed_f0_midi = median3(median3_buf_[0], median3_buf_[1], median3_buf_[2]);
    }

    // Causal 25-frame moving median for vibrato centerline.
    vib_ring_[vib_head_] = out->smoothed_f0_midi;
    vib_head_ = (vib_head_ + 1u) % kVibWindow;
    if (vib_count_ < kVibWindow) {
        ++vib_count_;
    }
    out->vibrato_center_midi = compute_vibrato_center_median();
}

void RealtimePitchTracker::process_frame(const float* samples_2048,
                                         bool discontinuity,
                                         RealtimePitchFrame* out) noexcept {
    if (!out) {
        return;
    }
    *out = RealtimePitchFrame{};
    if (!samples_2048 || !initialized_) {
        return;
    }

    frontend_.process_frame(samples_2048, discontinuity, false, &frontend_out_);
    process_frontend_output(frontend_out_, out);
}

}  // namespace miswolf
