#include "miswolf/polyphase_resampler.h"

#include <algorithm>
#include <array>
#include <cmath>

namespace miswolf {
namespace {

constexpr double kPi = 3.1415926535897932384626433832795;

double bessel_i0(double x) noexcept {
    double sum = 1.0;
    double term = 1.0;
    const double half_x = 0.5 * x;
    for (int k = 1; k <= 30; ++k) {
        term *= (half_x / static_cast<double>(k)) * (half_x / static_cast<double>(k));
        sum += term;
        if (term < 1e-15 * sum) {
            break;
        }
    }
    return sum;
}

inline float sanitize_sample(float x) noexcept {
    return std::isfinite(x) ? x : 0.0f;
}

inline float lagrange3(const float* x, size_t n, double pos) noexcept {
    const int64_t i1 = static_cast<int64_t>(std::floor(pos));
    const double mu = pos - static_cast<double>(i1);
    auto sample = [&](int64_t idx) -> double {
        if (idx < 0 || idx >= static_cast<int64_t>(n)) {
            return 0.0;
        }
        return static_cast<double>(sanitize_sample(x[idx]));
    };
    const double y0 = sample(i1 - 1);
    const double y1 = sample(i1);
    const double y2 = sample(i1 + 1);
    const double y3 = sample(i1 + 2);
    const double c0 = (-mu * (mu - 1.0) * (mu - 2.0)) / 6.0;
    const double c1 = ((mu + 1.0) * (mu - 1.0) * (mu - 2.0)) / 2.0;
    const double c2 = (-(mu + 1.0) * mu * (mu - 2.0)) / 2.0;
    const double c3 = ((mu + 1.0) * mu * (mu - 1.0)) / 6.0;
    return static_cast<float>(c0 * y0 + c1 * y1 + c2 * y2 + c3 * y3);
}

}  // namespace

PolyphaseResampler::PolyphaseResampler(Direction dir) {
    init(dir);
}

void PolyphaseResampler::init(Direction dir) {
    if (dir == Direction::k44100To48000) {
        up_ = 160u;
        down_ = 147u;
    } else {
        up_ = 147u;
        down_ = 160u;
    }

    const uint32_t total_taps = up_ * kTapsPerPhase;
    const uint32_t half_taps = (kTapsPerPhase - 1u) / 2u;  // 48
    const double center = static_cast<double>(half_taps * up_);  // Exact integer multiple of up_ -> zero phase offset
    const double fc = 0.895 * std::min(0.5 / static_cast<double>(up_), 0.5 / static_cast<double>(down_));
    constexpr double kBeta = 8.6;
    const double inv_i0_beta = 1.0 / bessel_i0(kBeta);

    // Symmetric prototype lowpass filter centered at exact k = 48 * up_ (96*up_ + 1 active taps), DC gain = up_.
    std::vector<double> proto(total_taps, 0.0);
    double sum = 0.0;
    const uint32_t active_end = 2u * half_taps * up_;
    for (uint32_t k = 0; k <= active_end; ++k) {
        const double m = static_cast<double>(k) - center;
        const double sinc = (std::abs(m) < 1e-12) ? (2.0 * fc) : (std::sin(2.0 * kPi * fc * m) / (kPi * m));
        const double norm = m / center;
        const double arg = std::max(0.0, 1.0 - norm * norm);
        const double win = bessel_i0(kBeta * std::sqrt(arg)) * inv_i0_beta;
        proto[k] = sinc * win;
        sum += proto[k];
    }
    const double gain_scale = static_cast<double>(up_) / std::max(sum, 1e-12);
    for (double& v : proto) {
        v *= gain_scale;
    }

    // Store polyphase branches: phase p uses proto[p + j * up_].
    coeffs_.assign(total_taps, 0.0f);
    for (uint32_t p = 0; p < up_; ++p) {
        for (uint32_t j = 0; j < kTapsPerPhase; ++j) {
            coeffs_[static_cast<size_t>(p) * kTapsPerPhase + j] =
                static_cast<float>(proto[static_cast<size_t>(p) + static_cast<size_t>(j) * up_]);
        }
    }

    // Group delay in input samples = (kTapsPerPhase - 1) / 2 = 48.
    delay_samples_ = (kTapsPerPhase - 1u) / 2u;
    reset();
}

void PolyphaseResampler::reset() noexcept {
    phase_ = 0u;
    total_in_ = 0u;
    total_out_ = 0u;
    flushed_ = false;
    history_ring_.fill(0.0f);
    ring_read_ = 0u;
    ring_write_ = delay_samples_;
    ring_buffered_ = delay_samples_;
}

size_t PolyphaseResampler::process_internal(const float* in, size_t in_count, std::vector<float>& out, bool count_input) {
    if (in == nullptr || in_count == 0 || coeffs_.empty()) {
        return 0;
    }
    const size_t prev_out_size = out.size();
    if (count_input) {
        total_in_ += in_count;
    }

    // Overflow-safe pre-reserve via quotient/remainder decomposition to avoid repeated reallocations.
    const size_t up = static_cast<size_t>(up_);
    const size_t down = static_cast<size_t>(down_);
    const size_t q = in_count / down;
    const size_t r = in_count % down;
    const size_t avail = out.max_size() - out.size();
    if (q <= avail / up) {
        const size_t base_est = q * up;
        const size_t rem_est = (r * up + down - 1u) / down;
        size_t est_out = avail;
        if (rem_est <= avail - base_est) {
            const size_t sum = base_est + rem_est;
            est_out = (avail - sum >= 2u) ? (sum + 2u) : avail;
        }
        if (out.capacity() - out.size() < est_out) {
            out.reserve(out.size() + est_out);
        }
    }

    const float* const coeffs_data = coeffs_.data();
    for (size_t i = 0; i < in_count; ++i) {
        const float sample = sanitize_sample(in[i]);
        const size_t w = ring_write_ & kRingMask;
        history_ring_[w] = sample;
        history_ring_[w + kRingSize] = sample;
        ring_write_ = (w + 1u) & kRingMask;
        ++ring_buffered_;

        while (ring_buffered_ >= kTapsPerPhase) {
            const float* const branch = coeffs_data + static_cast<size_t>(phase_) * kTapsPerPhase;
            // Mirrored ring guarantees [ring_read_, ring_read_ + kTapsPerPhase - 1] is strictly contiguous.
            const float* const base = &history_ring_[ring_read_ + kTapsPerPhase - 1u];
            double acc = 0.0;
            for (uint32_t j = 0; j < kTapsPerPhase; ++j) {
                acc += static_cast<double>(branch[j]) * static_cast<double>(base[-static_cast<ptrdiff_t>(j)]);
            }
            out.push_back(static_cast<float>(acc));
            ++total_out_;

            const uint32_t next_phase = phase_ + down_;
            const uint32_t step_in = next_phase / up_;
            phase_ = next_phase % up_;
            ring_read_ = (ring_read_ + step_in) & kRingMask;
            ring_buffered_ -= step_in;
        }
    }

    return out.size() - prev_out_size;
}

size_t PolyphaseResampler::process(const float* in, size_t in_count, std::vector<float>& out) {
    if (flushed_) {
        return 0;
    }
    return process_internal(in, in_count, out, true);
}

size_t PolyphaseResampler::flush(std::vector<float>& out) {
    if (flushed_) {
        return 0;
    }
    flushed_ = true;
    const uint64_t expected_total = (total_in_ * static_cast<uint64_t>(up_)) / static_cast<uint64_t>(down_);
    if (total_out_ >= expected_total) {
        return 0;
    }
    const size_t prev_size = out.size();
    std::array<float, kTapsPerPhase + 8u> zeros{};
    process_internal(zeros.data(), zeros.size(), out, false);
    if (total_out_ > expected_total) {
        const size_t excess = static_cast<size_t>(total_out_ - expected_total);
        if (out.size() >= excess) {
            out.resize(out.size() - excess);
        }
        total_out_ = expected_total;
    }
    return out.size() - prev_size;
}

void StereoCorrelationStats::accumulate_interleaved(const float* stereo_lr, size_t num_frames) noexcept {
    if (stereo_lr == nullptr) {
        return;
    }
    for (size_t i = 0; i < num_frames; ++i) {
        const double l = static_cast<double>(sanitize_sample(stereo_lr[2 * i]));
        const double r = static_cast<double>(sanitize_sample(stereo_lr[2 * i + 1]));
        sum_ll += l * l;
        sum_rr += r * r;
        sum_lr += l * r;
    }
}

double StereoCorrelationStats::correlation() const noexcept {
    if (sum_ll <= 1e-12 || sum_rr <= 1e-12) {
        return 1.0;
    }
    const double denom = std::sqrt(sum_ll * sum_rr);
    if (denom <= 1e-12) {
        return 1.0;
    }
    return std::clamp(sum_lr / denom, -1.0, 1.0);
}

void downmix_stereo_to_mono(const float* stereo_lr,
                            size_t num_frames,
                            const StereoCorrelationStats& stats,
                            float* mono_out) noexcept {
    if (stereo_lr == nullptr || mono_out == nullptr) {
        return;
    }
    if (!stats.use_dominant_channel()) {
        for (size_t i = 0; i < num_frames; ++i) {
            const float l = sanitize_sample(stereo_lr[2 * i]);
            const float r = sanitize_sample(stereo_lr[2 * i + 1]);
            mono_out[i] = 0.5f * (l + r);
        }
    } else if (stats.left_dominant()) {
        for (size_t i = 0; i < num_frames; ++i) {
            mono_out[i] = sanitize_sample(stereo_lr[2 * i]);
        }
    } else {
        for (size_t i = 0; i < num_frames; ++i) {
            mono_out[i] = sanitize_sample(stereo_lr[2 * i + 1]);
        }
    }
}

float soft_knee_limiter_minus1dbfs(float x) noexcept {
    if (!std::isfinite(x)) {
        return 0.0f;
    }
    constexpr float kLimit = 0.89125f;
    constexpr float kKnee = 0.80f;
    constexpr float kHeadroom = kLimit - kKnee;
    const float ax = std::fabs(x);
    if (ax <= kKnee) {
        return x;
    }
    const float shaped = std::min(kKnee + kHeadroom * std::tanh((ax - kKnee) / kHeadroom),
                                  std::nextafter(kLimit, 0.0f));
    return (x >= 0.0f) ? shaped : -shaped;
}

VocalSubtractor::VocalSubtractor() : fft_8192_(8192u) {
    mr_.resize(8192u, 0.0f);
    mi_.resize(8192u, 0.0f);
    vr_.resize(8192u, 0.0f);
    vi_.resize(8192u, 0.0f);
    hann_ola_.resize(kOlaSamples, 0.0f);
    for (size_t i = 0; i < kOlaSamples; ++i) {
        hann_ola_[i] = static_cast<float>(0.5 * (1.0 - std::cos(kPi * static_cast<double>(i) / static_cast<double>(kOlaSamples))));
    }
    prev_tail_.resize(kOlaSamples, 0.0f);
    cur_.resize(kChunkSamples + kOlaSamples, 0.0f);
    chunk_out_.resize(kChunkSamples, 0.0f);
    shifted_vocal_.resize(kChunkSamples + kOlaSamples, 0.0f);
}

void VocalSubtractor::reset() noexcept {
    ema_alpha_ = 1.0f;
    ema_initialized_ = false;
    has_prev_tail_ = false;
    std::fill(prev_tail_.begin(), prev_tail_.end(), 0.0f);
    stream_mix_buf_.clear();
    stream_vocal_buf_.clear();
    stream_vocal_hist_len_ = 0u;
}

float VocalSubtractor::estimate_fractional_delay(const float* mix, const float* vocal, size_t len) noexcept {
    const size_t n = std::min<size_t>(len, 4096u);
    if (n < 128u) {
        return 0.0f;
    }

    // O(L) block-energy selection of the 4,096-sample window inside [0, len) with maximum
    // vocal energy (512-sample blocks summed over 8 blocks = 4,096 samples, zero cancellation,
    // zero heap allocation and no length cap via 8-block circular ring).
    size_t best_offset = 0u;
    double best_voc_energy = -1.0;
    constexpr size_t kBlock = kDelayBlockSamples;
    constexpr size_t kBlocksPerWin = 8u;  // 8 * 512 = 4096
    if (len <= n || n < kBlock * kBlocksPerWin) {
        double e = 0.0;
        for (size_t i = 0u; i < n; ++i) {
            const double vs = static_cast<double>(sanitize_sample(vocal[i]));
            e += vs * vs;
        }
        best_voc_energy = e;
        best_offset = 0u;
    } else {
        const size_t num_full_blocks = len / kBlock;
        std::array<double, kBlocksPerWin> win_blocks{};
        for (size_t b = 0u; b < num_full_blocks; ++b) {
            double e = 0.0;
            const size_t base = b * kBlock;
            for (size_t i = 0u; i < kBlock; ++i) {
                const double vs = static_cast<double>(sanitize_sample(vocal[base + i]));
                e += vs * vs;
            }
            win_blocks[b % kBlocksPerWin] = e;
            if (b + 1u >= kBlocksPerWin) {
                const size_t start_block = b + 1u - kBlocksPerWin;
                double win_e = 0.0;
                for (size_t k = 0u; k < kBlocksPerWin; ++k) {
                    win_e += win_blocks[(start_block + k) % kBlocksPerWin];
                }
                if (win_e > best_voc_energy) {
                    best_voc_energy = win_e;
                    best_offset = start_block * kBlock;
                }
            }
        }
        const size_t max_offset = len - n;
        if (max_offset % kBlock != 0u) {
            double tail_e = 0.0;
            for (size_t i = 0u; i < n; ++i) {
                const double vs = static_cast<double>(sanitize_sample(vocal[max_offset + i]));
                tail_e += vs * vs;
            }
            if (tail_e > best_voc_energy) {
                best_voc_energy = tail_e;
                best_offset = max_offset;
            }
        }
    }
    if (best_voc_energy < 1e-8) {
        return 0.0f;
    }

    std::fill(mr_.begin(), mr_.end(), 0.0f);
    std::fill(mi_.begin(), mi_.end(), 0.0f);
    std::fill(vr_.begin(), vr_.end(), 0.0f);
    std::fill(vi_.begin(), vi_.end(), 0.0f);

    double mix_energy = 0.0;
    for (size_t i = 0; i < n; ++i) {
        const float ms = sanitize_sample(mix[best_offset + i]);
        const float vs = sanitize_sample(vocal[best_offset + i]);
        mr_[i] = ms;
        vr_[i] = vs;
        mix_energy += static_cast<double>(ms) * static_cast<double>(ms);
    }
    if (mix_energy < 1e-8) {
        return 0.0f;
    }

    fft_8192_.forward_complex(mr_.data(), mi_.data());
    fft_8192_.forward_complex(vr_.data(), vi_.data());

    for (size_t k = 0; k < 8192u; ++k) {
        const float a = mr_[k], b = mi_[k];
        const float c = vr_[k], d = vi_[k];
        mr_[k] = a * c + b * d;
        mi_[k] = b * c - a * d;
    }
    fft_8192_.inverse_complex(mr_.data(), mi_.data());

    auto xcorr_at = [&](int lag) -> double {
        const size_t idx = (lag >= 0) ? static_cast<size_t>(lag) : (8192u + static_cast<size_t>(lag));
        return static_cast<double>(mr_[idx]);
    };

    int best_lag = 0;
    double best_val = xcorr_at(0);
    for (int lag = -kMaxDelayLag; lag <= kMaxDelayLag; ++lag) {
        const double val = xcorr_at(lag);
        if (val > best_val) {
            best_val = val;
            best_lag = lag;
        }
    }

    double delta = 0.0;
    if (best_lag > -kMaxDelayLag && best_lag < kMaxDelayLag) {
        const double y_l = xcorr_at(best_lag - 1);
        const double y_c = xcorr_at(best_lag);
        const double y_r = xcorr_at(best_lag + 1);
        const double denom = y_l - 2.0 * y_c + y_r;
        if (denom < -1e-12) {
            delta = std::clamp(0.5 * (y_l - y_r) / denom, -0.5, 0.5);
        }
    }
    const float result = static_cast<float>(static_cast<double>(best_lag) + delta);
    return std::isfinite(result) ? result : 0.0f;
}

bool VocalSubtractor::process_single_chunk(const float* mix_chunk,
                                           const float* vocal_buf,
                                           size_t vocal_buf_len,
                                           size_t vocal_base,
                                           size_t chunk_len,
                                           size_t ext_len,
                                           bool has_more,
                                           const std::function<bool(const float*, size_t)>& sink) {
    double v_energy = 0.0;
    for (size_t i = 0; i < chunk_len; ++i) {
        const double v = static_cast<double>(sanitize_sample(vocal_buf[vocal_base + i]));
        v_energy += v * v;
    }
    const double v_rms_db =
        20.0 * std::log10(std::max(std::sqrt(v_energy / static_cast<double>(chunk_len)), 1e-6));

    float alpha = 0.0f;
    if (v_rms_db >= -50.0) {
        const float d_hat = estimate_fractional_delay(mix_chunk, vocal_buf + vocal_base, chunk_len);
        double dot_mv = 0.0;
        double dot_vv = 0.0;
        // Single-pass Lagrange-3 interpolation cached into shifted_vocal_ for both gain estimation and subtraction.
        for (size_t i = 0; i < chunk_len; ++i) {
            const float vs_f = lagrange3(vocal_buf, vocal_buf_len, static_cast<double>(vocal_base + i) - d_hat);
            shifted_vocal_[i] = vs_f;
            const double ms = static_cast<double>(sanitize_sample(mix_chunk[i]));
            const double vs = static_cast<double>(vs_f);
            dot_mv += ms * vs;
            dot_vv += vs * vs;
        }
        for (size_t i = chunk_len; i < ext_len; ++i) {
            shifted_vocal_[i] = lagrange3(vocal_buf, vocal_buf_len, static_cast<double>(vocal_base + i) - d_hat);
        }
        const double ratio = dot_mv / std::max(dot_vv, 1e-12);
        const float raw_alpha = std::isfinite(ratio)
            ? static_cast<float>(std::clamp(ratio, 0.5, 1.2))
            : 1.0f;
        if (!ema_initialized_) {
            ema_alpha_ = raw_alpha;
            ema_initialized_ = true;
        } else {
            const float updated = 0.35f * raw_alpha + 0.65f * ema_alpha_;
            ema_alpha_ = std::isfinite(updated) ? updated : 1.0f;
        }
        alpha = ema_alpha_;
    }

    if (alpha > 0.0f) {
        for (size_t i = 0; i < ext_len; ++i) {
            const float ms = sanitize_sample(mix_chunk[i]);
            cur_[i] = ms - alpha * shifted_vocal_[i];
        }
    } else {
        for (size_t i = 0; i < ext_len; ++i) {
            cur_[i] = sanitize_sample(mix_chunk[i]);
        }
    }

    const size_t blend_len = has_prev_tail_ ? std::min(kOlaSamples, chunk_len) : 0u;
    for (size_t i = 0; i < blend_len; ++i) {
        const float w = hann_ola_[i];
        chunk_out_[i] = soft_knee_limiter_minus1dbfs((1.0f - w) * prev_tail_[i] + w * cur_[i]);
    }
    for (size_t i = blend_len; i < chunk_len; ++i) {
        chunk_out_[i] = soft_knee_limiter_minus1dbfs(cur_[i]);
    }

    if (!sink(chunk_out_.data(), chunk_len)) {
        return false;
    }

    if (has_more) {
        const size_t tail_avail = ext_len - chunk_len;
        std::fill(prev_tail_.begin(), prev_tail_.end(), 0.0f);
        for (size_t i = 0; i < tail_avail; ++i) {
            prev_tail_[i] = cur_[chunk_len + i];
        }
        has_prev_tail_ = true;
    }
    return true;
}

void VocalSubtractor::begin_stream() noexcept {
    reset();
    stream_mix_buf_.reserve(kChunkSamples + kLookaheadSamples + 18432u);
    stream_vocal_buf_.reserve(kHistoryMargin + kChunkSamples + kLookaheadSamples + 18432u);
}

bool VocalSubtractor::push_stream(const float* mix,
                                  const float* vocal,
                                  size_t count,
                                  const std::function<bool(const float*, size_t)>& sink) {
    if (count == 0u) {
        return true;
    }
    if (mix == nullptr || vocal == nullptr || !sink) {
        return false;
    }
    stream_mix_buf_.insert(stream_mix_buf_.end(), mix, mix + count);
    stream_vocal_buf_.insert(stream_vocal_buf_.end(), vocal, vocal + count);

    while (stream_mix_buf_.size() >= kChunkSamples + kLookaheadSamples) {
        if (!process_single_chunk(stream_mix_buf_.data(),
                                  stream_vocal_buf_.data(),
                                  stream_vocal_buf_.size(),
                                  stream_vocal_hist_len_,
                                  kChunkSamples,
                                  kChunkSamples + kOlaSamples,
                                  true,
                                  sink)) {
            return false;
        }
        stream_mix_buf_.erase(stream_mix_buf_.begin(),
                              stream_mix_buf_.begin() + static_cast<std::ptrdiff_t>(kChunkSamples));
        const size_t new_start = stream_vocal_hist_len_ + kChunkSamples;
        const size_t new_hist = std::min(new_start, kHistoryMargin);
        const size_t drop = new_start - new_hist;
        stream_vocal_buf_.erase(stream_vocal_buf_.begin(),
                                stream_vocal_buf_.begin() + static_cast<std::ptrdiff_t>(drop));
        stream_vocal_hist_len_ = new_hist;
    }
    return true;
}

bool VocalSubtractor::finish_stream(const std::function<bool(const float*, size_t)>& sink) {
    if (!sink) {
        return false;
    }
    while (!stream_mix_buf_.empty()) {
        const size_t avail = stream_mix_buf_.size();
        const size_t chunk_len = std::min(kChunkSamples, avail);
        const size_t ext_len = std::min(chunk_len + kOlaSamples, avail);
        const bool has_more = avail > chunk_len;
        if (!process_single_chunk(stream_mix_buf_.data(),
                                  stream_vocal_buf_.data(),
                                  stream_vocal_buf_.size(),
                                  stream_vocal_hist_len_,
                                  chunk_len,
                                  ext_len,
                                  has_more,
                                  sink)) {
            return false;
        }
        stream_mix_buf_.erase(stream_mix_buf_.begin(),
                              stream_mix_buf_.begin() + static_cast<std::ptrdiff_t>(chunk_len));
        const size_t new_start = stream_vocal_hist_len_ + chunk_len;
        const size_t new_hist = std::min(new_start, kHistoryMargin);
        const size_t drop = new_start - new_hist;
        stream_vocal_buf_.erase(stream_vocal_buf_.begin(),
                                stream_vocal_buf_.begin() + static_cast<std::ptrdiff_t>(drop));
        stream_vocal_hist_len_ = new_hist;
    }
    reset();
    return true;
}

bool VocalSubtractor::process_streaming(const float* mix,
                                        const float* vocal,
                                        size_t total_samples,
                                        const std::function<bool(const float*, size_t)>& sink) {
    if (total_samples == 0u) {
        reset();
        return true;
    }
    if (mix == nullptr || vocal == nullptr || !sink) {
        return false;
    }
    reset();

    for (size_t start = 0; start < total_samples; start += kChunkSamples) {
        const size_t chunk_len = std::min(kChunkSamples, total_samples - start);
        const size_t ext_len = std::min(chunk_len + kOlaSamples, total_samples - start);
        const bool has_more = (start + kChunkSamples < total_samples);
        if (!process_single_chunk(mix + start,
                                  vocal,
                                  total_samples,
                                  start,
                                  chunk_len,
                                  ext_len,
                                  has_more,
                                  sink)) {
            return false;
        }
    }
    return true;
}

void VocalSubtractor::process_full(const float* mix,
                                   const float* vocal,
                                   size_t total_samples,
                                   std::vector<float>& inst_out) {
    inst_out.assign(total_samples, 0.0f);
    if (mix == nullptr || vocal == nullptr || total_samples == 0) {
        return;
    }
    size_t written = 0u;
    process_streaming(mix, vocal, total_samples, [&](const float* chunk, size_t len) -> bool {
        std::copy(chunk, chunk + len, inst_out.data() + written);
        written += len;
        return true;
    });
}

}  // namespace miswolf
