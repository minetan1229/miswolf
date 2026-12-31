#include "miswolf/feature_extractor.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <limits>
#include <numeric>

namespace miswolf {

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr size_t kViterbiStates = kYinTopM + 1u;  // 8 voiced + 1 unvoiced
constexpr uint8_t kUnvoicedState = static_cast<uint8_t>(kYinTopM);
constexpr size_t kCancelCheckInterval = 128u;
constexpr size_t kStreamingChunkSamples = kSampleRateHz;  // 48,000 samples (1s)

inline bool is_cancelled(const std::atomic<bool>* cancel_flag) noexcept {
    return cancel_flag != nullptr && cancel_flag->load(std::memory_order_relaxed);
}

inline void report_progress(std::atomic<int32_t>* progress_pct, int32_t pct) noexcept {
    if (progress_pct != nullptr) {
        progress_pct->store(std::clamp(pct, 0, 100), std::memory_order_relaxed);
    }
}

float percentile_sorted(const std::vector<float>& sorted, double p) noexcept {
    if (sorted.empty()) {
        return 0.0f;
    }
    if (sorted.size() == 1u) {
        return sorted[0];
    }
    const double idx = std::clamp(p, 0.0, 1.0) * static_cast<double>(sorted.size() - 1u);
    const size_t lo = static_cast<size_t>(std::floor(idx));
    const size_t hi = static_cast<size_t>(std::ceil(idx));
    const double frac = idx - static_cast<double>(lo);
    return static_cast<float>(static_cast<double>(sorted[lo]) * (1.0 - frac) +
                              static_cast<double>(sorted[hi]) * frac);
}

float median_copy(std::vector<float>& vals) {
    if (vals.empty()) {
        return 0.0f;
    }
    const size_t n = vals.size();
    const size_t mid = n / 2u;
    std::nth_element(vals.begin(), vals.begin() + static_cast<ptrdiff_t>(mid), vals.end());
    const float m_hi = vals[mid];
    if ((n & 1u) != 0u) {
        return m_hi;
    }
    const float m_lo = *std::max_element(vals.begin(), vals.begin() + static_cast<ptrdiff_t>(mid));
    return 0.5f * (m_lo + m_hi);
}

float median3(float a, float b, float c) noexcept {
    if (a > b) std::swap(a, b);
    if (b > c) std::swap(b, c);
    if (a > b) std::swap(a, b);
    return b;
}

// Phase 1: Top-M Viterbi (M=8 + 1 unvoiced = 9 states), O(T) memory.
MwStatus run_top_m_viterbi(uint32_t frame_count,
                           const std::vector<FrameYinCandidates>& yin_cands,
                           const std::vector<uint8_t>& frame_flags,
                           std::vector<float>& f0_midi,
                           std::vector<float>& pitch_conf,
                           const std::atomic<bool>* cancel_flag) {
    if (frame_count == 0) {
        return MW_ERR_INVALID_ARG;
    }

    constexpr double kInf = 1e30;
    std::vector<uint8_t> backptr(static_cast<size_t>(frame_count) * kViterbiStates, kUnvoicedState);
    std::array<double, kViterbiStates> prev_cost{};
    std::array<double, kViterbiStates> cur_cost{};
    prev_cost.fill(kInf);

    auto emission_cost = [](const FrameYinCandidates& fc, size_t state) noexcept -> double {
        if (state == kUnvoicedState) {
            float max_conf = 0.0f;
            for (uint8_t m = 0; m < fc.count; ++m) {
                if (fc.candidates[m].confidence > max_conf) {
                    max_conf = fc.candidates[m].confidence;
                }
            }
            const double max_conf_c = std::min(static_cast<double>(max_conf), 0.95);
            return -4.0 * std::log(1.0 - max_conf_c);
        }
        if (state >= fc.count) {
            return kInf;
        }
        const double conf = std::max(static_cast<double>(fc.candidates[state].confidence), 1e-3);
        double cost = -4.0 * std::log(conf);
        if (static_cast<int>(state) == fc.first_fundamental_idx) {
            cost -= 0.6;  // Prior bias for smallest tau with d'(tau) < 0.15
        }
        return cost;
    };

    auto transition_cost = [](const FrameYinCandidates& prev_fc,
                              size_t prev_s,
                              const FrameYinCandidates& cur_fc,
                              size_t cur_s,
                              bool discontinuity) noexcept -> double {
        if (discontinuity) {
            return 0.0;
        }
        const bool prev_u = (prev_s == kUnvoicedState);
        const bool cur_u = (cur_s == kUnvoicedState);
        if (prev_u && cur_u) {
            return 0.0;
        }
        if (prev_u != cur_u) {
            return 1.5;
        }
        const double delta = std::fabs(static_cast<double>(cur_fc.candidates[cur_s].f0_midi) -
                                       static_cast<double>(prev_fc.candidates[prev_s].f0_midi));
        double cost = (delta <= 2.0) ? (0.8 * delta) : (1.6 + 2.5 * (delta - 2.0));
        if (std::fabs(delta - 12.0) <= 0.6) {
            cost += 6.0;
        }
        return cost;
    };

    // Frame 0 initialization.
    for (size_t s = 0; s < kViterbiStates; ++s) {
        prev_cost[s] = emission_cost(yin_cands[0], s);
    }

    // Forward pass.
    for (uint32_t t = 1; t < frame_count; ++t) {
        if ((t & (kCancelCheckInterval - 1u)) == 0u && is_cancelled(cancel_flag)) {
            return MW_ERR_CANCELLED;
        }
        const bool discont = (frame_flags[t] & FLAG_DISCONTINUITY) != 0u;
        const FrameYinCandidates& prev_fc = yin_cands[t - 1u];
        const FrameYinCandidates& cur_fc = yin_cands[t];

        for (size_t s = 0; s < kViterbiStates; ++s) {
            const double emit = emission_cost(cur_fc, s);
            if (emit >= kInf * 0.5) {
                cur_cost[s] = kInf;
                backptr[static_cast<size_t>(t) * kViterbiStates + s] = kUnvoicedState;
                continue;
            }
            double best = kInf;
            uint8_t best_prev = kUnvoicedState;
            for (size_t ps = 0; ps < kViterbiStates; ++ps) {
                if (prev_cost[ps] >= kInf * 0.5) {
                    continue;
                }
                const double cand = prev_cost[ps] + transition_cost(prev_fc, ps, cur_fc, s, discont);
                if (cand < best) {
                    best = cand;
                    best_prev = static_cast<uint8_t>(ps);
                }
            }
            cur_cost[s] = best + emit;
            backptr[static_cast<size_t>(t) * kViterbiStates + s] = best_prev;
        }
        prev_cost = cur_cost;
    }

    // Backtrack.
    uint8_t state = kUnvoicedState;
    double best_final = kInf;
    for (size_t s = 0; s < kViterbiStates; ++s) {
        if (prev_cost[s] < best_final) {
            best_final = prev_cost[s];
            state = static_cast<uint8_t>(s);
        }
    }

    for (uint32_t idx = frame_count; idx-- > 0;) {
        if (state == kUnvoicedState || state >= yin_cands[idx].count) {
            f0_midi[idx] = 0.0f;
            pitch_conf[idx] = 0.0f;
        } else {
            f0_midi[idx] = yin_cands[idx].candidates[state].f0_midi;
            pitch_conf[idx] = yin_cands[idx].candidates[state].confidence;
        }
        state = backptr[static_cast<size_t>(idx) * kViterbiStates + state];
    }

    return MW_OK;
}

// Phase 2: Adaptive voiced mask, 1-2 frame gap fill, <8 frame spike removal.
void apply_adaptive_voiced_mask(uint32_t frame_count,
                                float noise_floor_dbfs,
                                std::array<std::vector<float>, kNumChannels>& soa,
                                std::vector<uint8_t>& flags) {
    std::vector<float> rms_sorted = soa[MW_CH_RMS_DBFS];
    float p90_rms = -120.0f;
    if (!rms_sorted.empty()) {
        const size_t idx = std::min(rms_sorted.size() - 1u,
                                    static_cast<size_t>(0.90 * static_cast<double>(rms_sorted.size() - 1u)));
        std::nth_element(rms_sorted.begin(), rms_sorted.begin() + static_cast<ptrdiff_t>(idx), rms_sorted.end());
        p90_rms = rms_sorted[idx];
    }
    const float rms_thresh = std::max({noise_floor_dbfs + 10.0f, p90_rms - 28.0f, -55.0f});

    std::vector<uint8_t> primary_voiced(frame_count, 0u);
    for (uint32_t t = 0; t < frame_count; ++t) {
        const bool discont = (flags[t] & FLAG_DISCONTINUITY) != 0u;
        const bool ok = !discont &&
                        soa[MW_CH_RMS_DBFS][t] >= rms_thresh &&
                        soa[MW_CH_PITCH_CONF][t] >= 0.65f &&
                        soa[MW_CH_F0_MIDI][t] >= 36.0f &&
                        soa[MW_CH_F0_MIDI][t] <= 96.0f;
        if (ok) {
            primary_voiced[t] = 1u;
            flags[t] |= FLAG_VOICED;
        } else {
            flags[t] &= static_cast<uint8_t>(~(FLAG_VOICED | FLAG_GAP_FILLED));
        }
    }

    // Fill 1-2 frame unvoiced gaps if both endpoints are primary voiced and |f0_R - f0_L| <= 1.5.
    uint32_t t = 0;
    while (t < frame_count) {
        if (primary_voiced[t]) {
            ++t;
            continue;
        }
        const uint32_t gap_start = t;
        while (t < frame_count && !primary_voiced[t]) {
            ++t;
        }
        const uint32_t gap_end = t;
        const uint32_t gap_len = gap_end - gap_start;
        if ((gap_len == 1u || gap_len == 2u) && gap_start > 0u && gap_end < frame_count) {
            const uint32_t left = gap_start - 1u;
            const uint32_t right = gap_end;
            bool has_discont = false;
            for (uint32_t k = gap_start; k < gap_end; ++k) {
                if ((flags[k] & FLAG_DISCONTINUITY) != 0u) {
                    has_discont = true;
                    break;
                }
            }
            if (!has_discont && std::fabs(soa[MW_CH_F0_MIDI][right] - soa[MW_CH_F0_MIDI][left]) <= 1.5f) {
                const float f0_l = soa[MW_CH_F0_MIDI][left];
                const float f0_r = soa[MW_CH_F0_MIDI][right];
                const float conf_l = soa[MW_CH_PITCH_CONF][left];
                const float conf_r = soa[MW_CH_PITCH_CONF][right];
                const float span = static_cast<float>(gap_len + 1u);
                for (uint32_t k = 0; k < gap_len; ++k) {
                    const float alpha = static_cast<float>(k + 1u) / span;
                    const uint32_t idx = gap_start + k;
                    soa[MW_CH_F0_MIDI][idx] = f0_l + alpha * (f0_r - f0_l);
                    soa[MW_CH_PITCH_CONF][idx] = conf_l + alpha * (conf_r - conf_l);
                    flags[idx] |= (FLAG_VOICED | FLAG_GAP_FILLED);
                }
            }
        }
    }

    // Remove isolated voiced spikes shorter than 8 frames (80ms).
    t = 0;
    while (t < frame_count) {
        if ((flags[t] & FLAG_VOICED) == 0u) {
            ++t;
            continue;
        }
        const uint32_t run_start = t;
        while (t < frame_count && (flags[t] & FLAG_VOICED) != 0u) {
            ++t;
        }
        const uint32_t run_len = t - run_start;
        if (run_len < 8u) {
            for (uint32_t k = run_start; k < t; ++k) {
                flags[k] &= static_cast<uint8_t>(~(FLAG_VOICED | FLAG_GAP_FILLED));
            }
        }
    }

    // Finalize voiced_mask and clear voiced-only channels on unvoiced frames.
    for (uint32_t i = 0; i < frame_count; ++i) {
        if ((flags[i] & FLAG_VOICED) != 0u) {
            soa[MW_CH_VOICED_MASK][i] = 1.0f;
        } else {
            soa[MW_CH_VOICED_MASK][i] = 0.0f;
            soa[MW_CH_F0_MIDI][i] = 0.0f;
            soa[MW_CH_SINGER_CORE_DB][i] = 0.0f;
            soa[MW_CH_CENTROID_HZ][i] = 0.0f;
            soa[MW_CH_HNR_DB][i] = 0.0f;
            soa[MW_CH_CPP_DB][i] = 0.0f;
        }
    }
}

// Phase 3: Phrase boundaries (unvoiced gap >= 40 frames, min length >= 8, cap 2048)
// + per-phrase isolated octave consistency correction.
void extract_phrases_and_octave_consistency(uint32_t frame_count,
                                            const std::vector<FrameYinCandidates>& yin_cands,
                                            std::array<std::vector<float>, kNumChannels>& soa,
                                            const std::vector<uint8_t>& flags,
                                            std::vector<MwPhraseBoundary>& out_phrases) {
    out_phrases.clear();
    uint32_t t = 0;
    while (t < frame_count && out_phrases.size() < kMaxPhrases) {
        while (t < frame_count && (flags[t] & FLAG_VOICED) == 0u) {
            ++t;
        }
        if (t >= frame_count) {
            break;
        }
        const uint32_t phrase_start = t;
        uint32_t last_voiced = t;
        uint32_t unvoiced_run = 0;
        ++t;
        while (t < frame_count) {
            if ((flags[t] & FLAG_VOICED) != 0u) {
                last_voiced = t;
                unvoiced_run = 0;
            } else {
                ++unvoiced_run;
                if (unvoiced_run >= 40u) {
                    break;
                }
            }
            ++t;
        }
        const uint32_t phrase_end = last_voiced + 1u;
        if (phrase_end - phrase_start >= 8u) {
            out_phrases.push_back(MwPhraseBoundary{phrase_start, phrase_end});
        }
    }

    // Per-phrase isolated octave consistency correction (DD-2 §4).
    std::vector<float> buf;
    for (const MwPhraseBoundary& ph : out_phrases) {
        buf.clear();
        for (uint32_t i = ph.start_frame; i < ph.end_frame; ++i) {
            if ((flags[i] & FLAG_VOICED) != 0u) {
                buf.push_back(soa[MW_CH_F0_MIDI][i]);
            }
        }
        if (buf.size() < 8u) {
            continue;
        }
        const float ph_med = median_copy(buf);
        for (uint32_t i = ph.start_frame; i < ph.end_frame; ++i) {
            if ((flags[i] & FLAG_VOICED) == 0u || (flags[i] & FLAG_GAP_FILLED) != 0u) {
                continue;
            }
            const float diff = std::fabs(soa[MW_CH_F0_MIDI][i] - ph_med);
            if (std::fabs(diff - 12.0f) <= 1.5f) {
                // Check if another YIN candidate in this frame is near phrase median.
                const FrameYinCandidates& fc = yin_cands[i];
                float best_dist = 4.0f;
                int best_m = -1;
                for (uint8_t m = 0; m < fc.count; ++m) {
                    if (fc.candidates[m].confidence < 0.65f) {
                        continue;
                    }
                    const float d = std::fabs(fc.candidates[m].f0_midi - ph_med);
                    if (d < best_dist) {
                        best_dist = d;
                        best_m = static_cast<int>(m);
                    }
                }
                if (best_m >= 0) {
                    soa[MW_CH_F0_MIDI][i] = fc.candidates[static_cast<size_t>(best_m)].f0_midi;
                    soa[MW_CH_PITCH_CONF][i] = fc.candidates[static_cast<size_t>(best_m)].confidence;
                }
            }
        }
    }
}

// Phase 4: Validate H1-H2 on 5-frame steady vowels for source_type == 3.
void validate_h1_h2(uint32_t frame_count,
                    uint8_t source_type,
                    const std::vector<float>& h1_h2_ref_f0_midi,
                    std::array<std::vector<float>, kNumChannels>& soa,
                    std::vector<uint8_t>& flags) {
    if (source_type != MW_SOURCE_USER_TAKE) {
        std::fill(soa[MW_CH_H1_H2_DB].begin(), soa[MW_CH_H1_H2_DB].end(), 0.0f);
        for (uint8_t& f : flags) {
            f &= static_cast<uint8_t>(~FLAG_H1_H2_VALID);
        }
        return;
    }

    const uint8_t bad_mask = FLAG_CLIPPED | FLAG_DISCONTINUITY | FLAG_GAP_FILLED;
    for (uint32_t t = 0; t < frame_count; ++t) {
        flags[t] &= static_cast<uint8_t>(~FLAG_H1_H2_VALID);
        if (t < 2u || t + 2u >= frame_count) {
            soa[MW_CH_H1_H2_DB][t] = 0.0f;
            continue;
        }
        const float f0_c = soa[MW_CH_F0_MIDI][t];
        const float hz_c = FrameFrontend::midi_to_hz(f0_c);
        const float ref_f0 = (t < h1_h2_ref_f0_midi.size()) ? h1_h2_ref_f0_midi[t] : 0.0f;
        if (hz_c < 150.0f || hz_c > 350.0f || ref_f0 <= 0.0f || std::fabs(f0_c - ref_f0) >= 0.25f) {
            soa[MW_CH_H1_H2_DB][t] = 0.0f;
            continue;
        }
        bool steady = true;
        for (int d = -2; d <= 2; ++d) {
            const uint32_t idx = static_cast<uint32_t>(static_cast<int>(t) + d);
            if ((flags[idx] & FLAG_VOICED) == 0u || (flags[idx] & bad_mask) != 0u) {
                steady = false;
                break;
            }
            if (d != 0 && std::fabs(soa[MW_CH_F0_MIDI][idx] - f0_c) >= 0.25f) {
                steady = false;
                break;
            }
        }
        if (steady) {
            flags[t] |= FLAG_H1_H2_VALID;
        } else {
            soa[MW_CH_H1_H2_DB][t] = 0.0f;
        }
    }
}

// Phase 5a: Tuning offset estimation (circular mean on [-50, +50] cent for source_type 1/2).
void estimate_tuning_offset(uint32_t frame_count,
                            uint8_t source_type,
                            const std::array<std::vector<float>, kNumChannels>& soa,
                            const std::vector<uint8_t>& flags,
                            float* out_tuning_cent,
                            uint32_t* out_global_flags) {
    *out_tuning_cent = 0.0f;
    if (source_type != MW_SOURCE_UMXHQ_VOCALS && source_type != MW_SOURCE_HTDEMUCS_VOCALS) {
        return;
    }

    double sum_sin = 0.0;
    double sum_cos = 0.0;
    uint32_t valid_count = 0;

    for (uint32_t t = 0; t < frame_count; ++t) {
        if ((flags[t] & FLAG_VOICED) == 0u || soa[MW_CH_PITCH_CONF][t] < 0.75f) {
            continue;
        }
        const double midi = static_cast<double>(soa[MW_CH_F0_MIDI][t]);
        const double nearest = std::round(midi);
        const double resid_cent = (midi - nearest) * 100.0;  // [-50, +50]
        const double angle = resid_cent * (2.0 * kPi / 100.0);
        sum_sin += std::sin(angle);
        sum_cos += std::cos(angle);
        ++valid_count;
    }

    if (valid_count >= 100u && (std::fabs(sum_sin) > 1e-12 || std::fabs(sum_cos) > 1e-12)) {
        const double mean_angle = std::atan2(sum_sin, sum_cos);
        const float offset = static_cast<float>(mean_angle * (100.0 / (2.0 * kPi)));
        if (std::isfinite(offset)) {
            *out_tuning_cent = std::clamp(offset, -50.0f, 50.0f);
            *out_global_flags |= kGlobalFlagTuningEstimated;
        }
    }
}

// Phase 5b: Guide notes segmentation per phrase (DD-2 §6).
struct RawNote {
    uint32_t start_frame = 0;
    uint32_t end_frame = 0;
    uint32_t phrase_index = 0;
    float median_midi_f32 = 0.0f;
    int16_t target_midi_q = 60;
    float mean_pitch_conf = 0.0f;
    float median_rms_dbfs = -120.0f;
    uint16_t note_flags = 0;
};

void populate_note_stats(RawNote& note,
                         float tuning_offset_cent,
                         const std::array<std::vector<float>, kNumChannels>& soa,
                         const std::vector<uint8_t>& flags) {
    std::vector<float> f0s;
    std::vector<float> rmss;
    double conf_sum = 0.0;
    uint32_t count = 0;
    for (uint32_t t = note.start_frame; t < note.end_frame; ++t) {
        if ((flags[t] & FLAG_VOICED) != 0u) {
            f0s.push_back(soa[MW_CH_F0_MIDI][t]);
            rmss.push_back(soa[MW_CH_RMS_DBFS][t]);
            conf_sum += static_cast<double>(soa[MW_CH_PITCH_CONF][t]);
            ++count;
        }
    }
    if (count == 0) {
        note.median_midi_f32 = 0.0f;
        note.target_midi_q = 36;
        note.mean_pitch_conf = 0.0f;
        note.median_rms_dbfs = -120.0f;
        return;
    }
    note.median_midi_f32 = median_copy(f0s);
    const int q = static_cast<int>(std::lround(
        static_cast<double>(note.median_midi_f32) - static_cast<double>(tuning_offset_cent) / 100.0));
    note.target_midi_q = static_cast<int16_t>(std::clamp(q, 36, 96));
    note.mean_pitch_conf = static_cast<float>(conf_sum / static_cast<double>(count));
    note.median_rms_dbfs = median_copy(rmss);
}

void extract_guide_notes(const std::vector<MwPhraseBoundary>& phrases,
                         float tuning_offset_cent,
                         float noise_floor_dbfs,
                         const std::array<std::vector<float>, kNumChannels>& soa,
                         const std::vector<uint8_t>& flags,
                         std::vector<MwGuideNote>& out_notes,
                         std::vector<uint32_t>& out_note_phrase_idx) {
    out_notes.clear();
    out_note_phrase_idx.clear();

    std::vector<RawNote> all_notes;
    std::vector<float> f0_smooth;
    std::vector<float> win_buf;
    std::vector<float> flux_vals;
    std::vector<float> mad_vals;

    for (uint32_t pi = 0; pi < phrases.size(); ++pi) {
        const MwPhraseBoundary& ph = phrases[pi];
        const uint32_t ps = ph.start_frame;
        const uint32_t pe = ph.end_frame;
        const uint32_t plen = pe - ps;

        // 1. Moving median W=15 over voiced frames in phrase.
        f0_smooth.assign(plen, 0.0f);
        flux_vals.clear();
        for (uint32_t i = 0; i < plen; ++i) {
            const uint32_t t = ps + i;
            if ((flags[t] & FLAG_VOICED) == 0u) {
                continue;
            }
            flux_vals.push_back(soa[MW_CH_SPECTRAL_FLUX][t]);
            win_buf.clear();
            const uint32_t lo = (i >= 7u) ? (ps + i - 7u) : ps;
            const uint32_t hi = std::min(pe - 1u, t + 7u);
            for (uint32_t k = lo; k <= hi; ++k) {
                if ((flags[k] & FLAG_VOICED) != 0u) {
                    win_buf.push_back(soa[MW_CH_F0_MIDI][k]);
                }
            }
            f0_smooth[i] = median_copy(win_buf);
        }

        const float median_flux = flux_vals.empty() ? 0.0f : median_copy(flux_vals);
        mad_vals.clear();
        mad_vals.reserve(flux_vals.size());
        for (float fv : flux_vals) {
            mad_vals.push_back(std::fabs(fv - median_flux));
        }
        const float mad_flux = mad_vals.empty() ? 0.0f : median_copy(mad_vals);
        const float flux_thresh = median_flux + 3.0f * std::max(mad_flux, 1e-4f);

        // 2. Segment phrase into raw notes.
        std::vector<RawNote> ph_notes;
        uint32_t cur_start = ps;
        bool in_note = false;
        std::vector<float> cur_f0s;
        std::vector<float> median_scratch;
        float cur_median = 0.0f;
        uint32_t pitch_dev_streak = 0;
        uint32_t unvoiced_gap = 0;
        uint32_t last_voiced_t = ps;
        uint32_t last_split_t = ps;
        float note_peak_rms = -120.0f;
        bool valley_armed = false;
        float valley_min_rms = 0.0f;
        uint32_t valley_min_t = ps;

        auto flush_note = [&](uint32_t end_t) {
            if (!in_note || end_t <= cur_start) {
                return;
            }
            RawNote n{};
            n.start_frame = cur_start;
            n.end_frame = end_t;
            n.phrase_index = pi;
            populate_note_stats(n, tuning_offset_cent, soa, flags);
            if (n.median_midi_f32 > 0.0f) {
                ph_notes.push_back(n);
            }
            in_note = false;
            cur_f0s.clear();
            pitch_dev_streak = 0;
            valley_armed = false;
        };

        for (uint32_t t = ps; t < pe; ++t) {
            if ((flags[t] & FLAG_VOICED) == 0u) {
                if (in_note) {
                    ++unvoiced_gap;
                    if (unvoiced_gap >= 3u) {
                        flush_note(last_voiced_t + 1u);
                        unvoiced_gap = 0;
                    }
                }
                continue;
            }

            const float f0s = f0_smooth[t - ps];
            const float rms = soa[MW_CH_RMS_DBFS][t];
            unvoiced_gap = 0;

            if (!in_note) {
                in_note = true;
                cur_start = t;
                last_voiced_t = t;
                last_split_t = t;
                cur_f0s.clear();
                cur_f0s.push_back(f0s);
                cur_median = f0s;
                pitch_dev_streak = 0;
                note_peak_rms = rms;
                valley_armed = false;
                continue;
            }

            // Pitch change hysteresis (> 0.55 for 3 frames; re-enter <= 0.45).
            const float diff = std::fabs(f0s - cur_median);
            if (diff > 0.55f) {
                ++pitch_dev_streak;
            } else if (diff <= 0.45f) {
                pitch_dev_streak = 0;
            }

            if (pitch_dev_streak >= 3u) {
                const uint32_t split_t = (t >= cur_start + 2u) ? (t - 2u) : t;
                flush_note(split_t);
                // Start new note from split_t up to t.
                in_note = true;
                cur_start = split_t;
                last_split_t = split_t;
                cur_f0s.clear();
                note_peak_rms = -120.0f;
                for (uint32_t k = split_t; k <= t; ++k) {
                    if ((flags[k] & FLAG_VOICED) != 0u) {
                        cur_f0s.push_back(f0_smooth[k - ps]);
                        note_peak_rms = std::max(note_peak_rms, soa[MW_CH_RMS_DBFS][k]);
                    }
                }
                median_scratch.assign(cur_f0s.begin(), cur_f0s.end());
                cur_median = median_copy(median_scratch);
                last_voiced_t = t;
                continue;
            }

            // Repeated-note split checks (only after >= 8 frames from last split).
            bool repeated_split = false;
            uint32_t split_point = t;
            if (t >= last_split_t + 8u) {
                // (a) Spectral flux peak > median_flux + 3 * MAD_flux.
                const float fl = soa[MW_CH_SPECTRAL_FLUX][t];
                const float fl_prev = (t > ps) ? soa[MW_CH_SPECTRAL_FLUX][t - 1u] : 0.0f;
                const float fl_next = (t + 1u < pe) ? soa[MW_CH_SPECTRAL_FLUX][t + 1u] : 0.0f;
                if (fl > flux_thresh && fl > 0.15f && fl >= fl_prev && fl >= fl_next) {
                    repeated_split = true;
                    split_point = t;
                }

                // (b) Local RMS valley >= 6.0 dB below peak followed by recovery.
                if (!repeated_split) {
                    if (rms > note_peak_rms && !valley_armed) {
                        note_peak_rms = rms;
                    } else if (note_peak_rms - rms >= 6.0f) {
                        if (!valley_armed || rms < valley_min_rms) {
                            valley_armed = true;
                            valley_min_rms = rms;
                            valley_min_t = t;
                        }
                    }
                    if (valley_armed && (rms - valley_min_rms >= 3.0f || (t >= valley_min_t + 2u && rms >= note_peak_rms - 3.0f))) {
                        // Confirm valley is within t_start = max(ps, t - 5) .. t or just passed.
                        const uint32_t t_start = (t > ps + 5u) ? (t - 5u) : ps;
                        if (valley_min_t >= t_start || (t - valley_min_t <= 10u)) {
                            repeated_split = true;
                            split_point = (valley_min_t > cur_start) ? valley_min_t : t;
                        }
                    }
                }
            }

            if (repeated_split && split_point > cur_start) {
                flush_note(split_point);
                in_note = true;
                cur_start = split_point;
                last_split_t = t;
                cur_f0s.clear();
                note_peak_rms = -120.0f;
                for (uint32_t k = split_point; k <= t; ++k) {
                    if ((flags[k] & FLAG_VOICED) != 0u) {
                        cur_f0s.push_back(f0_smooth[k - ps]);
                        note_peak_rms = std::max(note_peak_rms, soa[MW_CH_RMS_DBFS][k]);
                    }
                }
                median_scratch.assign(cur_f0s.begin(), cur_f0s.end());
                cur_median = median_copy(median_scratch);
                last_voiced_t = t;
                continue;
            }

            cur_f0s.push_back(f0s);
            if ((cur_f0s.size() & 3u) == 0u || cur_f0s.size() <= 8u) {
                median_scratch.assign(cur_f0s.begin(), cur_f0s.end());
                cur_median = median_copy(median_scratch);
            }
            if (!valley_armed && rms > note_peak_rms) {
                note_peak_rms = rms;
            }
            last_voiced_t = t;
        }
        flush_note(last_voiced_t + 1u);

        // 3. Short note (< 8 frames = 80ms) absorption / exclusion (DD-2 §6).
        std::vector<RawNote> filtered;
        filtered.reserve(ph_notes.size());
        for (size_t i = 0; i < ph_notes.size(); ++i) {
            RawNote& n = ph_notes[i];
            if (n.end_frame - n.start_frame >= 8u) {
                filtered.push_back(n);
                continue;
            }
            // Same quantized semitone as immediately adjacent previous kept note? Absorb into previous.
            if (!filtered.empty() &&
                filtered.back().end_frame == n.start_frame &&
                filtered.back().target_midi_q == n.target_midi_q) {
                filtered.back().end_frame = n.end_frame;
                populate_note_stats(filtered.back(), tuning_offset_cent, soa, flags);
                continue;
            }
            // Same quantized semitone as immediately adjacent next note? Absorb into next.
            if (i + 1u < ph_notes.size() &&
                n.end_frame == ph_notes[i + 1u].start_frame &&
                ph_notes[i + 1u].target_midi_q == n.target_midi_q) {
                ph_notes[i + 1u].start_frame = n.start_frame;
                populate_note_stats(ph_notes[i + 1u], tuning_offset_cent, soa, flags);
                continue;
            }
            // Different semitone -> exclude.
        }

        // Compute HIGH_CONF_NUANCE_ELIGIBLE (note_flags bit 0).
        const float local_rms_floor = noise_floor_dbfs;
        for (size_t i = 0; i < filtered.size(); ++i) {
            float max_jump = 0.0f;
            if (i > 0u) {
                max_jump = std::max(max_jump, std::fabs(filtered[i].median_midi_f32 - filtered[i - 1u].median_midi_f32));
            }
            if (i + 1u < filtered.size()) {
                max_jump = std::max(max_jump, std::fabs(filtered[i + 1u].median_midi_f32 - filtered[i].median_midi_f32));
            }
            const bool eligible = (filtered[i].mean_pitch_conf >= 0.75f) &&
                                  (filtered[i].median_rms_dbfs - local_rms_floor >= 15.0f) &&
                                  (max_jump <= 3.0f);
            filtered[i].note_flags = eligible ? kNoteFlagHighConfNuanceEligible : 0u;
            all_notes.push_back(filtered[i]);
        }
    }

    const size_t limit = std::min(all_notes.size(), static_cast<size_t>(kMaxGuideNotes));
    out_notes.reserve(limit);
    out_note_phrase_idx.reserve(limit);
    for (size_t i = 0; i < limit; ++i) {
        const RawNote& r = all_notes[i];
        MwGuideNote g{};
        g.start_frame = r.start_frame;
        g.end_frame = r.end_frame;
        g.target_midi_q = r.target_midi_q;
        g.note_flags = r.note_flags;
        g.median_midi_f32 = r.median_midi_f32;
        g.mean_pitch_conf = r.mean_pitch_conf;
        out_notes.push_back(g);
        out_note_phrase_idx.push_back(r.phrase_index);
    }
}

// Phase 6: Stream 2 — Scoops first, then Vibrato on residual spans (DD-2 §6).
void extract_nuances(uint32_t frame_count,
                     uint8_t source_type,
                     const std::vector<MwPhraseBoundary>& phrases,
                     const std::vector<MwGuideNote>& notes,
                     const std::vector<uint32_t>& note_phrase_idx,
                     const std::array<std::vector<float>, kNumChannels>& soa,
                     const std::vector<uint8_t>& flags,
                     std::vector<MwScoopSpan>& out_scoops,
                     std::vector<MwVibratoSpan>& out_vibratos,
                     uint32_t* out_global_flags) {
    out_scoops.clear();
    out_vibratos.clear();

    const bool is_separated_vocal = (source_type == MW_SOURCE_UMXHQ_VOCALS ||
                                     source_type == MW_SOURCE_HTDEMUCS_VOCALS);

    // Precompute 3-frame median f0_m3 over voiced frames for scoop extraction.
    std::vector<float> f0_m3(frame_count, 0.0f);
    for (uint32_t t = 0; t < frame_count; ++t) {
        if ((flags[t] & FLAG_VOICED) == 0u) {
            continue;
        }
        const float c = soa[MW_CH_F0_MIDI][t];
        const float l = (t > 0u && (flags[t - 1u] & FLAG_VOICED) != 0u) ? soa[MW_CH_F0_MIDI][t - 1u] : c;
        const float r = (t + 1u < frame_count && (flags[t + 1u] & FLAG_VOICED) != 0u) ? soa[MW_CH_F0_MIDI][t + 1u] : c;
        f0_m3[t] = median3(l, c, r);
    }

    // Track scoop end per note for vibrato exclusion.
    std::vector<uint32_t> note_scoop_end(notes.size(), 0u);

    // 1. Scoop extraction.
    std::vector<float> target_buf;
    for (size_t ni = 0; ni < notes.size() && out_scoops.size() < kMaxScoopSpans; ++ni) {
        const MwGuideNote& n = notes[ni];
        if (n.end_frame - n.start_frame < 30u) {
            continue;
        }
        if (is_separated_vocal && (n.note_flags & kNoteFlagHighConfNuanceEligible) == 0u) {
            continue;
        }

        // target_f0 from [start_frame + 22, min(end_frame, start_frame + 60)) to avoid ending vibrato.
        const uint32_t t_lo = n.start_frame + 22u;
        const uint32_t t_hi = std::min(n.end_frame, n.start_frame + 60u);
        target_buf.clear();
        for (uint32_t t = t_lo; t < t_hi; ++t) {
            if ((flags[t] & FLAG_VOICED) != 0u) {
                target_buf.push_back(f0_m3[t]);
            }
        }
        if (target_buf.empty()) {
            continue;
        }
        const float target_f0 = median_copy(target_buf);

        const uint32_t ph_idx = note_phrase_idx[ni];
        const int64_t phrase_start = static_cast<int64_t>(phrases[ph_idx].start_frame);
        int64_t prev_note_end = phrase_start;
        if (ni > 0u && note_phrase_idx[ni - 1u] == ph_idx) {
            const MwGuideNote& prev = notes[ni - 1u];
            const bool is_short_rising_onset =
                (prev.end_frame == n.start_frame) &&
                (prev.end_frame - prev.start_frame < 20u) &&
                (prev.median_midi_f32 < target_f0 - 0.5f);
            prev_note_end = is_short_rising_onset
                ? static_cast<int64_t>(prev.start_frame)
                : static_cast<int64_t>(prev.end_frame);
        }

        // int64_t arithmetic prevents unsigned underflow when start_frame < 22.
        const int64_t w_start = std::max({phrase_start, prev_note_end, static_cast<int64_t>(n.start_frame) - 22});
        const int64_t w_end = std::min(static_cast<int64_t>(n.end_frame), static_cast<int64_t>(n.start_frame) + 22);
        if (w_start >= w_end) {
            continue;
        }

        // Find the best valid scoop starting at s in [w_start, w_end].
        bool found = false;
        MwScoopSpan best_scoop{};

        for (int64_t s = w_start; s < w_end; ++s) {
            const uint32_t su = static_cast<uint32_t>(s);
            if ((flags[su] & FLAG_VOICED) == 0u || soa[MW_CH_PITCH_CONF][su] < 0.72f) {
                continue;
            }
            const float d_start = (f0_m3[su] - target_f0) * 100.0f;
            if (d_start < -300.0f || d_start > -80.0f) {
                continue;
            }

            // Trace forward for monotonic rise (cumulative drawdown < 15.0 cent)
            // until 3 consecutive frames with |delta_cent| <= 25.0 cent.
            float cum_drawdown = 0.0f;
            float prev_d = d_start;
            uint32_t conv_streak = 0;
            uint32_t t0 = 0;
            bool valid = true;
            const uint32_t search_limit = std::min(n.end_frame, su + 45u);

            for (uint32_t t = su + 1u; t < search_limit; ++t) {
                if ((flags[t] & FLAG_VOICED) == 0u || soa[MW_CH_PITCH_CONF][t] < 0.72f) {
                    valid = false;
                    break;
                }
                const float d_cur = (f0_m3[t] - target_f0) * 100.0f;
                if (conv_streak == 0u) {
                    if (d_cur < prev_d) {
                        cum_drawdown += (prev_d - d_cur);
                        if (cum_drawdown >= 15.0f) {
                            valid = false;
                            break;
                        }
                    }
                }
                prev_d = d_cur;

                if (std::fabs(d_cur) <= 25.0f) {
                    if (conv_streak == 0u) {
                        t0 = t;
                    }
                    ++conv_streak;
                    if (conv_streak >= 3u) {
                        break;
                    }
                } else {
                    conv_streak = 0u;
                }
            }

            if (valid && conv_streak >= 3u && t0 >= su + 5u && t0 > n.start_frame) {
                best_scoop.note_index = static_cast<uint32_t>(ni);
                best_scoop.start_frame = su;
                best_scoop.end_frame = t0;
                best_scoop.depth_cent = d_start;
                found = true;
                break;  // Earliest valid scoop start
            }
        }

        if (found) {
            out_scoops.push_back(best_scoop);
            note_scoop_end[ni] = best_scoop.end_frame;
        }
    }

    // 2. Vibrato extraction on residual note spans (strictly O(N), DD-2 §6).
    constexpr uint32_t kVibWin = 45u;
    constexpr uint32_t kVibHop = 5u;
    constexpr uint32_t kLagMin = 12u;
    constexpr uint32_t kLagMax = 23u;
    constexpr int kMaHalf = 10;  // 21-frame (200ms) moving average with edge replication

    std::vector<float> r_cent;
    std::vector<float> win_sorted;
    struct PassingWin {
        uint32_t start;
        uint32_t end;
        float rate_hz;
    };
    std::vector<PassingWin> passing;

    for (size_t ni = 0; ni < notes.size() && out_vibratos.size() < kMaxVibratoSpans; ++ni) {
        const MwGuideNote& n = notes[ni];
        if (n.end_frame - n.start_frame < 50u) {
            continue;
        }
        if (is_separated_vocal && (n.note_flags & kNoteFlagHighConfNuanceEligible) == 0u) {
            continue;
        }

        const uint32_t seg_s = std::max(n.start_frame, note_scoop_end[ni]);
        const uint32_t seg_e = n.end_frame;
        if (seg_e <= seg_s || (seg_e - seg_s) < kVibWin) {
            continue;
        }
        const uint32_t seg_len = seg_e - seg_s;

        // O(N) prefix-sum edge-replicated 200ms moving average detrending.
        std::vector<double> pref_f0(seg_len + 1u, 0.0);
        for (uint32_t i = 0; i < seg_len; ++i) {
            pref_f0[i + 1u] = pref_f0[i] + static_cast<double>(soa[MW_CH_F0_MIDI][seg_s + i]);
        }
        const double first_f0 = static_cast<double>(soa[MW_CH_F0_MIDI][seg_s]);
        const double last_f0 = static_cast<double>(soa[MW_CH_F0_MIDI][seg_s + seg_len - 1u]);
        const double inv_win = 1.0 / static_cast<double>(2 * kMaHalf + 1);
        r_cent.resize(seg_len);
        for (uint32_t i = 0; i < seg_len; ++i) {
            const int lo_raw = static_cast<int>(i) - kMaHalf;
            const int hi_raw = static_cast<int>(i) + kMaHalf;
            const int left_pad = (lo_raw < 0) ? -lo_raw : 0;
            const int right_pad = (hi_raw >= static_cast<int>(seg_len)) ? (hi_raw - static_cast<int>(seg_len) + 1) : 0;
            const uint32_t lo = static_cast<uint32_t>(std::max(0, lo_raw));
            const uint32_t hi = static_cast<uint32_t>(std::min(static_cast<int>(seg_len) - 1, hi_raw));
            const double sum = static_cast<double>(left_pad) * first_f0 +
                               (pref_f0[hi + 1u] - pref_f0[lo]) +
                               static_cast<double>(right_pad) * last_f0;
            const double ma = sum * inv_win;
            r_cent[i] = static_cast<float>((static_cast<double>(soa[MW_CH_F0_MIDI][seg_s + i]) - ma) * 100.0);
        }

        passing.clear();
        for (uint32_t w0 = 0; w0 + kVibWin <= seg_len; w0 += kVibHop) {
            bool all_ok = true;
            for (uint32_t k = 0; k < kVibWin; ++k) {
                const uint32_t f = seg_s + w0 + k;
                if ((flags[f] & FLAG_VOICED) == 0u || soa[MW_CH_PITCH_CONF][f] < 0.72f) {
                    all_ok = false;
                    break;
                }
            }
            if (!all_ok) {
                continue;
            }

            // Normalized ACF for lag = 12..23 (12 lags).
            std::array<double, kLagMax + 1u> acf{};
            for (uint32_t lag = kLagMin; lag <= kLagMax; ++lag) {
                double num = 0.0;
                double e1 = 0.0;
                double e2 = 0.0;
                const uint32_t lim = kVibWin - lag;
                for (uint32_t i = 0; i < lim; ++i) {
                    const double a = static_cast<double>(r_cent[w0 + i]);
                    const double b = static_cast<double>(r_cent[w0 + i + lag]);
                    num += a * b;
                    e1 += a * a;
                    e2 += b * b;
                }
                const double den = std::sqrt(e1 * e2);
                acf[lag] = (den > 1e-12) ? (num / den) : 0.0;
            }

            // Peak search in lag = 13..22.
            uint32_t best_lag = 13u;
            double best_acf = acf[13u];
            for (uint32_t lag = 14u; lag <= 22u; ++lag) {
                if (acf[lag] > best_acf) {
                    best_acf = acf[lag];
                    best_lag = lag;
                }
            }
            if (best_acf < 0.55) {
                continue;
            }

            // Parabolic interpolation (denom < -1e-12, delta in [-0.5, 0.5]).
            const double ym = acf[best_lag - 1u];
            const double y0 = acf[best_lag];
            const double yp = acf[best_lag + 1u];
            const double denom = ym - 2.0 * y0 + yp;
            double lag_hat = static_cast<double>(best_lag);
            if (denom < -1e-12) {
                const double delta = std::clamp(0.5 * (ym - yp) / denom, -0.5, 0.5);
                lag_hat += delta;
            }
            const float rate_hz = static_cast<float>(100.0 / lag_hat);
            if (rate_hz < 4.5f || rate_hz > 7.5f) {
                continue;
            }

            // Extent = (p90 - p10) / 2 in [20.0, 120.0] cent.
            win_sorted.assign(r_cent.begin() + static_cast<ptrdiff_t>(w0),
                              r_cent.begin() + static_cast<ptrdiff_t>(w0 + kVibWin));
            std::sort(win_sorted.begin(), win_sorted.end());
            const float extent = 0.5f * (percentile_sorted(win_sorted, 0.90) - percentile_sorted(win_sorted, 0.10));
            if (extent < 20.0f || extent > 120.0f) {
                continue;
            }

            passing.push_back(PassingWin{w0, w0 + kVibWin, rate_hz});
        }

        if (passing.empty()) {
            continue;
        }

        // Merge adjacent passing windows and validate duration, cycles, and hysteresis zero-crossings.
        std::vector<float> rates;
        std::vector<double> crossings;
        size_t p_idx = 0;
        while (p_idx < passing.size() && out_vibratos.size() < kMaxVibratoSpans) {
            const uint32_t m_s = passing[p_idx].start;
            uint32_t m_e = passing[p_idx].end;
            rates.clear();
            rates.push_back(passing[p_idx].rate_hz);
            ++p_idx;
            while (p_idx < passing.size() && passing[p_idx].start <= m_e) {
                m_e = std::max(m_e, passing[p_idx].end);
                rates.push_back(passing[p_idx].rate_hz);
                ++p_idx;
            }

            // Trim leading/trailing flat frames outside active oscillation (|r_cent| >= 15 cent).
            uint32_t act_s = m_s;
            while (act_s < m_e && std::fabs(r_cent[act_s]) < 15.0f) {
                ++act_s;
            }
            uint32_t act_e = m_e;
            while (act_e > act_s && std::fabs(r_cent[act_e - 1u]) < 15.0f) {
                --act_e;
            }
            if (act_e <= act_s) {
                continue;
            }
            // Restore up to 2 frames on each edge for zero-crossing lead-in/out within [m_s, m_e).
            const uint32_t trim_s = (act_s >= m_s + 2u) ? (act_s - 2u) : m_s;
            const uint32_t trim_e = std::min(m_e, act_e + 2u);
            const uint32_t dur = trim_e - trim_s;
            if (dur < 45u) {
                continue;
            }

            const float rate_hz = median_copy(rates);
            const float cycles = (static_cast<float>(dur) / 100.0f) * rate_hz;
            if (cycles < 2.0f) {
                continue;
            }

            win_sorted.assign(r_cent.begin() + static_cast<ptrdiff_t>(trim_s),
                              r_cent.begin() + static_cast<ptrdiff_t>(trim_e));
            std::sort(win_sorted.begin(), win_sorted.end());
            const float extent_cent = 0.5f * (percentile_sorted(win_sorted, 0.90) - percentile_sorted(win_sorted, 0.10));
            if (extent_cent < 20.0f || extent_cent > 120.0f) {
                continue;
            }

            // ±5 cent hysteresis rising zero-crossing period consistency over trimmed [trim_s, trim_e).
            crossings.clear();
            int state = 0;  // -1: <= -5, +1: >= +5
            for (uint32_t i = trim_s; i < trim_e; ++i) {
                const float v = r_cent[i];
                if (v <= -5.0f) {
                    state = -1;
                } else if (v >= 5.0f) {
                    if (state == -1) {
                        double pos = static_cast<double>(i);
                        if (i > trim_s) {
                            const double v_prev = static_cast<double>(r_cent[i - 1u]);
                            const double dv = static_cast<double>(v) - v_prev;
                            if (dv > 1e-6) {
                                pos = static_cast<double>(i - 1u) + (5.0 - v_prev) / dv;
                            }
                        }
                        crossings.push_back(pos);
                    }
                    state = 1;
                }
            }

            bool periods_ok = (crossings.size() >= 3u);
            if (periods_ok) {
                double prev_t = crossings[1] - crossings[0];
                if (!(prev_t > 0.0) || !std::isfinite(prev_t)) {
                    periods_ok = false;
                }
                for (size_t k = 2; k < crossings.size() && periods_ok; ++k) {
                    const double cur_t = crossings[k] - crossings[k - 1u];
                    if (!(cur_t > 0.0) || !std::isfinite(cur_t)) {
                        periods_ok = false;
                        break;
                    }
                    const double ratio = cur_t / prev_t;
                    if (ratio < 0.75 || ratio > 1.33) {
                        periods_ok = false;
                        break;
                    }
                    prev_t = cur_t;
                }
            }

            if (periods_ok) {
                MwVibratoSpan vs{};
                vs.note_index = static_cast<uint32_t>(ni);
                vs.start_frame = seg_s + trim_s;
                vs.end_frame = seg_s + trim_e;
                vs.rate_hz = rate_hz;
                vs.extent_cent = extent_cent;
                out_vibratos.push_back(vs);
            }
        }
    }

    *out_global_flags |= kGlobalFlagNuanceExtracted;
}

// Phase 7: Pseudo Jitter / Shimmer (ch 10, 11) on clean non-vibrato runs >= 20 frames (DD-2 §5).
void compute_jitter_shimmer(uint32_t frame_count,
                            bool agc_suspected,
                            const std::vector<MwVibratoSpan>& vibratos,
                            std::array<std::vector<float>, kNumChannels>& soa,
                            std::vector<uint8_t>& flags) {
    std::fill(soa[MW_CH_JITTER_PCT].begin(), soa[MW_CH_JITTER_PCT].end(), 0.0f);
    std::fill(soa[MW_CH_SHIMMER_PCT].begin(), soa[MW_CH_SHIMMER_PCT].end(), 0.0f);
    for (uint8_t& f : flags) {
        f &= static_cast<uint8_t>(~FLAG_JITTER_SHIMMER_VALID);
    }

    if (agc_suspected) {
        return;
    }

    std::vector<uint8_t> in_vib(frame_count, 0u);
    for (const MwVibratoSpan& v : vibratos) {
        const uint32_t s = std::min(v.start_frame, frame_count);
        const uint32_t e = std::min(v.end_frame, frame_count);
        for (uint32_t t = s; t < e; ++t) {
            in_vib[t] = 1u;
        }
    }

    const uint8_t bad_mask = FLAG_CLIPPED | FLAG_DISCONTINUITY | FLAG_GAP_FILLED;
    auto is_clean = [&](uint32_t t) noexcept -> bool {
        return (flags[t] & FLAG_VOICED) != 0u &&
               (flags[t] & bad_mask) == 0u &&
               in_vib[t] == 0u &&
               soa[MW_CH_F0_MIDI][t] >= 36.0f;
    };

    uint32_t t = 0;
    while (t < frame_count) {
        if (!is_clean(t)) {
            ++t;
            continue;
        }
        const uint32_t run_start = t;
        while (t < frame_count && is_clean(t)) {
            ++t;
        }
        const uint32_t run_end = t;
        if (run_end - run_start < 20u) {
            continue;
        }

        const uint32_t run_len = run_end - run_start;
        std::vector<double> run_periods(run_len, 0.0);
        std::vector<double> run_amps(run_len, 0.0);
        for (uint32_t i = 0; i < run_len; ++i) {
            const uint32_t idx = run_start + i;
            const double hz = static_cast<double>(FrameFrontend::midi_to_hz(soa[MW_CH_F0_MIDI][idx]));
            run_periods[i] = (hz > 1e-6) ? (1.0 / hz) : 0.0;
            run_amps[i] = std::pow(10.0, static_cast<double>(soa[MW_CH_RMS_DBFS][idx]) / 20.0);
        }

        for (uint32_t c = run_start + 5u; c + 5u < run_end; ++c) {
            const uint32_t base = (c - 5u) - run_start;
            double sum_t = 0.0;
            double sum_a = 0.0;
            for (uint32_t i = 0; i < 11u; ++i) {
                sum_t += run_periods[base + i];
                sum_a += run_amps[base + i];
            }
            double diff_t = 0.0;
            double diff_a = 0.0;
            for (uint32_t i = 1; i < 11u; ++i) {
                diff_t += std::fabs(run_periods[base + i] - run_periods[base + i - 1u]);
                diff_a += std::fabs(run_amps[base + i] - run_amps[base + i - 1u]);
            }
            const double mean_t = sum_t / 11.0;
            const double mean_a = sum_a / 11.0;
            const double jitter = 100.0 * (diff_t / 10.0) / std::max(mean_t, 1e-12);
            const double shimmer = 100.0 * (diff_a / 10.0) / std::max(mean_a, 1e-12);
            soa[MW_CH_JITTER_PCT][c] = static_cast<float>(std::clamp(jitter, 0.0, 20.0));
            soa[MW_CH_SHIMMER_PCT][c] = static_cast<float>(std::clamp(shimmer, 0.0, 30.0));
            flags[c] |= FLAG_JITTER_SHIMMER_VALID;
        }
    }
}

}  // namespace

size_t MemoryPcmReader::read(float* dst, size_t max_samples) {
    if (!data_ || !dst || pos_ >= count_ || max_samples == 0) {
        return 0;
    }
    const size_t avail = count_ - pos_;
    const size_t to_copy = std::min(avail, max_samples);
    std::memcpy(dst, data_ + pos_, to_copy * sizeof(float));
    pos_ += to_copy;
    return to_copy;
}

void IncrementalTakeAccumulator::init(uint32_t expected_frames_hint, bool allocate_frontend) {
    if (allocate_frontend) {
        frontend_.init();
    }
    initialized_ = true;
    reset();
    if (expected_frames_hint > 0u) {
        const size_t cap = std::min(static_cast<size_t>(expected_frames_hint), static_cast<size_t>(kMaxFrames));
        for (auto& ch : soa_channels_) {
            ch.reserve(cap);
        }
        frame_flags_.reserve(cap);
        yin_candidates_.reserve(cap);
        h1_h2_ref_f0_midi_.reserve(cap);
    }
}

void IncrementalTakeAccumulator::reset() noexcept {
    frontend_.reset_state();
    staging_count_ = 0;
    for (auto& ch : soa_channels_) {
        ch.clear();
    }
    frame_flags_.clear();
    yin_candidates_.clear();
    h1_h2_ref_f0_midi_.clear();
    frame_count_ = 0;
    non_finite_count_ = 0;
    clipped_frame_count_ = 0;
    provisional_voiced_frame_count_ = 0;
    provisional_voiced_clipped_count_ = 0;
}

void IncrementalTakeAccumulator::flush_staging() {
    if (staging_count_ == 0) {
        return;
    }
    const size_t old_size = frame_flags_.size();
    const size_t new_size = old_size + staging_count_;
    for (size_t c = 0; c < kNumChannels; ++c) {
        soa_channels_[c].resize(new_size);
        for (size_t i = 0; i < staging_count_; ++i) {
            soa_channels_[c][old_size + i] = staging_aos_[i][c];
        }
    }
    frame_flags_.insert(frame_flags_.end(), staging_flags_.begin(),
                        staging_flags_.begin() + static_cast<ptrdiff_t>(staging_count_));
    yin_candidates_.insert(yin_candidates_.end(), staging_yin_.begin(),
                           staging_yin_.begin() + static_cast<ptrdiff_t>(staging_count_));
    h1_h2_ref_f0_midi_.insert(h1_h2_ref_f0_midi_.end(), staging_h1_h2_ref_f0_.begin(),
                              staging_h1_h2_ref_f0_.begin() + static_cast<ptrdiff_t>(staging_count_));
    staging_count_ = 0;
}

MwStatus IncrementalTakeAccumulator::push_frontend_output(const FrameFrontendOutput& fe) {
    if (!initialized_) {
        init();
    }
    if (frame_count_ >= kMaxFrames) {
        return MW_ERR_SONG_TOO_LONG;
    }

    staging_aos_[staging_count_] = fe.channels;
    staging_flags_[staging_count_] = fe.flags;
    staging_yin_[staging_count_] = fe.yin;
    staging_h1_h2_ref_f0_[staging_count_] = fe.h1_h2_ref_f0_midi;
    ++staging_count_;
    ++frame_count_;
    non_finite_count_ += fe.non_finite_count;

    const bool clipped = (fe.flags & FLAG_CLIPPED) != 0u;
    if (clipped) {
        ++clipped_frame_count_;
    }
    const bool prov_voiced = (fe.channels[MW_CH_RMS_DBFS] >= -55.0f) &&
                             (fe.best_pitch_conf >= 0.65f) &&
                             (fe.best_f0_midi >= 36.0f) && (fe.best_f0_midi <= 96.0f) &&
                             ((fe.flags & FLAG_DISCONTINUITY) == 0u);
    if (prov_voiced) {
        ++provisional_voiced_frame_count_;
        if (clipped) {
            ++provisional_voiced_clipped_count_;
        }
    }

    if (staging_count_ == kStagingFrames) {
        flush_staging();
    }
    return MW_OK;
}

MwStatus IncrementalTakeAccumulator::push_frame(const float* samples_2048,
                                                bool discontinuity,
                                                bool compute_h1_h2_candidate) {
    if (!initialized_) {
        init();
    }
    if (!samples_2048) {
        return MW_ERR_INVALID_ARG;
    }
    if (frame_count_ >= kMaxFrames) {
        return MW_ERR_SONG_TOO_LONG;
    }

    frontend_.process_frame(samples_2048, discontinuity, compute_h1_h2_candidate, &frame_out_);
    return push_frontend_output(frame_out_);
}

MwStatus IncrementalTakeAccumulator::finalize(const ExtractConfig& cfg,
                                              uint32_t total_samples,
                                              const std::atomic<bool>* cancel_flag,
                                              std::atomic<int32_t>* progress_pct,
                                              ExtractedFeaturesNative* out,
                                              uint32_t* out_non_finite_count) {
    if (!out) {
        return MW_ERR_INVALID_ARG;
    }
    if (cfg.source_type != MW_SOURCE_UMXHQ_VOCALS &&
        cfg.source_type != MW_SOURCE_HTDEMUCS_VOCALS &&
        cfg.source_type != MW_SOURCE_USER_TAKE) {
        return MW_ERR_INVALID_ARG;
    }

    flush_staging();
    if (out_non_finite_count) {
        *out_non_finite_count = non_finite_count_;
    }
    if (frame_count_ == 0u) {
        return MW_ERR_INVALID_ARG;
    }
    if (frame_count_ > kMaxFrames) {
        return MW_ERR_SONG_TOO_LONG;
    }

    const uint32_t resolved_samples = (total_samples > 0u)
        ? total_samples
        : ((frame_count_ - 1u) * kHopSamples + kFrameSizeSamples);
    if (resolved_samples < kFrameSizeSamples) {
        return MW_ERR_INVALID_ARG;
    }
    if (resolved_samples > kMaxTotalSamples) {
        return MW_ERR_SONG_TOO_LONG;
    }

    if (is_cancelled(cancel_flag)) {
        return MW_ERR_CANCELLED;
    }

    // Phase 1: Top-M Viterbi.
    MwStatus st = run_top_m_viterbi(frame_count_, yin_candidates_, frame_flags_,
                                    soa_channels_[MW_CH_F0_MIDI], soa_channels_[MW_CH_PITCH_CONF],
                                    cancel_flag);
    if (st != MW_OK) {
        return st;
    }
    report_progress(progress_pct, 78);

    if (is_cancelled(cancel_flag)) {
        return MW_ERR_CANCELLED;
    }

    // Phase 2: Adaptive voiced mask + gap fill + spike removal.
    apply_adaptive_voiced_mask(frame_count_, cfg.noise_floor_dbfs, soa_channels_, frame_flags_);
    report_progress(progress_pct, 84);

    if (is_cancelled(cancel_flag)) {
        return MW_ERR_CANCELLED;
    }

    // Phase 3: Phrases + per-phrase octave consistency.
    std::vector<MwPhraseBoundary> phrases;
    extract_phrases_and_octave_consistency(frame_count_, yin_candidates_, soa_channels_, frame_flags_, phrases);

    // Phase 4: H1-H2 steady vowel validation.
    validate_h1_h2(frame_count_, cfg.source_type, h1_h2_ref_f0_midi_, soa_channels_, frame_flags_);
    report_progress(progress_pct, 88);

    if (is_cancelled(cancel_flag)) {
        return MW_ERR_CANCELLED;
    }

    // Phase 5: Tuning offset + Guide notes.
    uint32_t global_flags = 0;
    float tuning_offset_cent = 0.0f;
    estimate_tuning_offset(frame_count_, cfg.source_type, soa_channels_, frame_flags_,
                           &tuning_offset_cent, &global_flags);

    std::vector<MwGuideNote> guide_notes;
    std::vector<uint32_t> note_phrase_idx;
    extract_guide_notes(phrases, tuning_offset_cent, cfg.noise_floor_dbfs,
                        soa_channels_, frame_flags_, guide_notes, note_phrase_idx);
    report_progress(progress_pct, 93);

    if (is_cancelled(cancel_flag)) {
        return MW_ERR_CANCELLED;
    }

    // Phase 6: Scoops + Vibrato.
    std::vector<MwScoopSpan> scoops;
    std::vector<MwVibratoSpan> vibratos;
    extract_nuances(frame_count_, cfg.source_type, phrases, guide_notes, note_phrase_idx,
                    soa_channels_, frame_flags_, scoops, vibratos, &global_flags);

    // Phase 7: Pseudo Jitter / Shimmer.
    compute_jitter_shimmer(frame_count_, cfg.agc_suspected, vibratos, soa_channels_, frame_flags_);
    report_progress(progress_pct, 98);

    // Pack into ExtractedFeaturesNative with final finite guard.
    *out = ExtractedFeaturesNative{};
    out->source_type = cfg.source_type;
    out->frame_count = frame_count_;
    out->total_samples = resolved_samples;
    out->global_valid_flags = global_flags;
    out->tuning_offset_cent = std::isfinite(tuning_offset_cent) ? tuning_offset_cent : 0.0f;

    out->soa_features.resize(static_cast<size_t>(kNumChannels) * static_cast<size_t>(frame_count_));
    for (size_t c = 0; c < kNumChannels; ++c) {
        float* dst = out->soa_features.data() + c * static_cast<size_t>(frame_count_);
        for (uint32_t t = 0; t < frame_count_; ++t) {
            const float v = soa_channels_[c][t];
            dst[t] = std::isfinite(v) ? v : 0.0f;
        }
    }
    out->frame_flags = std::move(frame_flags_);
    out->phrase_boundaries = std::move(phrases);
    out->guide_notes = std::move(guide_notes);
    out->vibrato_spans = std::move(vibratos);
    out->scoop_spans = std::move(scoops);
    reset();

    report_progress(progress_pct, 100);
    return MW_OK;
}

MwStatus OfflineFeatureExtractor::extract_streaming(PcmReader& reader,
                                                    const ExtractConfig& cfg,
                                                    const std::atomic<bool>* cancel_flag,
                                                    std::atomic<int32_t>* progress_pct,
                                                    ExtractedFeaturesNative* out,
                                                    uint32_t* out_non_finite_count) {
    if (!out) {
        return MW_ERR_INVALID_ARG;
    }
    report_progress(progress_pct, 0);

    const size_t total_hint = reader.total_samples_hint();
    uint32_t expected_frames = 0;
    if (total_hint >= kFrameSizeSamples && total_hint <= kMaxTotalSamples) {
        expected_frames = static_cast<uint32_t>((total_hint - kFrameSizeSamples) / kHopSamples + 1u);
    }

    IncrementalTakeAccumulator acc;
    acc.init(expected_frames);

    // 1-second streaming buffer with 2048-sample overlap (~196 KiB).
    std::vector<float> buf(kStreamingChunkSamples + kFrameSizeSamples, 0.0f);
    size_t buffered = 0;
    uint64_t total_samples = 0;
    uint32_t frame_idx = 0;
    const bool want_h1_h2 = (cfg.source_type == MW_SOURCE_USER_TAKE);

    while (true) {
        if (is_cancelled(cancel_flag)) {
            return MW_ERR_CANCELLED;
        }
        const size_t space = buf.size() - buffered;
        const size_t nread = reader.read(buf.data() + buffered, std::min(space, kStreamingChunkSamples));
        if (nread == 0) {
            break;
        }
        total_samples += nread;
        if (total_samples > kMaxTotalSamples) {
            return MW_ERR_SONG_TOO_LONG;
        }
        buffered += nread;

        size_t pos = 0;
        while (pos + kFrameSizeSamples <= buffered) {
            if ((frame_idx & (kCancelCheckInterval - 1u)) == 0u && is_cancelled(cancel_flag)) {
                return MW_ERR_CANCELLED;
            }
            const bool discont = (cfg.discontinuity_mask != nullptr &&
                                  frame_idx < cfg.discontinuity_mask_len &&
                                  cfg.discontinuity_mask[frame_idx] != 0u);
            MwStatus st = acc.push_frame(buf.data() + pos, discont, want_h1_h2);
            if (st != MW_OK) {
                return st;
            }
            pos += kHopSamples;
            ++frame_idx;
        }

        // Shift remaining overlap samples to start of buffer.
        const size_t remain = buffered - pos;
        if (remain > 0 && pos > 0) {
            std::memmove(buf.data(), buf.data() + pos, remain * sizeof(float));
        }
        buffered = remain;

        if (total_hint > 0) {
            const int32_t pct = static_cast<int32_t>(
                std::min<uint64_t>(70u, (total_samples * 70u) / static_cast<uint64_t>(total_hint)));
            report_progress(progress_pct, pct);
        }
    }

    if (total_samples < kFrameSizeSamples || acc.frame_count() == 0u) {
        return MW_ERR_INVALID_ARG;
    }

    report_progress(progress_pct, 70);
    return acc.finalize(cfg,
                        static_cast<uint32_t>(total_samples),
                        cancel_flag,
                        progress_pct,
                        out,
                        out_non_finite_count);
}

}  // namespace miswolf
