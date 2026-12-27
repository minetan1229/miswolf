#include "miswolf/contracts_v2.h"
#include "miswolf/feature_extractor.h"
#include "miswolf/frame_frontend.h"
#include "miswolf/polyphase_resampler.h"
#include "miswolf/radix2_fft.h"
#include "miswolf/spsc_ring_buffer.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <iostream>
#include <limits>
#include <random>
#include <string>
#include <thread>
#include <vector>

using namespace miswolf;

namespace {

constexpr double kPi = 3.14159265358979323846;

#define REQUIRE(cond, msg)                                                                  \
    do {                                                                                    \
        if (!(cond)) {                                                                      \
            std::cerr << "[FAIL] " << __func__ << ":" << __LINE__ << " -> " << (msg) << "\n"; \
            return false;                                                                   \
        }                                                                                   \
    } while (0)

std::vector<float> synth_harmonic(double f0_hz,
                                  size_t num_samples,
                                  double amp = 0.4,
                                  bool missing_fundamental = false,
                                  double sample_rate = 48000.0) {
    std::vector<float> out(num_samples, 0.0f);
    for (size_t n = 0; n < num_samples; ++n) {
        const double t = static_cast<double>(n) / sample_rate;
        double v = 0.0;
        const int h_start = missing_fundamental ? 2 : 1;
        for (int h = h_start; h <= 5; ++h) {
            if (h * f0_hz >= sample_rate * 0.45) break;
            const double weight = 1.0 / static_cast<double>(h);
            v += weight * std::sin(2.0 * kPi * (h * f0_hz) * t);
        }
        out[n] = static_cast<float>(amp * v * 0.5);
    }
    return out;
}

std::vector<float> synth_sine(double f0_hz,
                              size_t num_samples,
                              double amp = 0.5,
                              double sample_rate = 48000.0) {
    std::vector<float> out(num_samples, 0.0f);
    for (size_t n = 0; n < num_samples; ++n) {
        out[n] = static_cast<float>(amp * std::sin(2.0 * kPi * f0_hz * static_cast<double>(n) / sample_rate));
    }
    return out;
}

std::vector<float> synth_f0_contour_pcm(const std::vector<double>& frame_f0_hz,
                                        const std::vector<double>& frame_amp,
                                        double sample_rate = 48000.0) {
    const size_t num_frames = frame_f0_hz.size();
    const size_t total_samples = (num_frames > 0)
        ? ((num_frames - 1u) * kHopSamples + kFrameSizeSamples)
        : kFrameSizeSamples;
    std::vector<float> pcm(total_samples, 0.0f);
    double phase = 0.0;
    for (size_t n = 0; n < total_samples; ++n) {
        // Map sample n to frame index whose window center is closest (t * 480 + 1024).
        const double f_pos = (static_cast<double>(n) - 1024.0) / static_cast<double>(kHopSamples);
        const double f_clamped = std::clamp(f_pos, 0.0, static_cast<double>(num_frames - 1u));
        const size_t i0 = static_cast<size_t>(std::floor(f_clamped));
        const size_t i1 = std::min(i0 + 1u, num_frames - 1u);
        const double frac = f_clamped - static_cast<double>(i0);
        const double hz = frame_f0_hz[i0] * (1.0 - frac) + frame_f0_hz[i1] * frac;
        const double amp = frame_amp[i0] * (1.0 - frac) + frame_amp[i1] * frac;
        if (hz > 0.0 && amp > 0.0) {
            phase += 2.0 * kPi * hz / sample_rate;
            if (phase > 2.0 * kPi * 1000.0) {
                phase = std::fmod(phase, 2.0 * kPi);
            }
            const double val = std::sin(phase) + 0.45 * std::sin(2.0 * phase) + 0.25 * std::sin(3.0 * phase);
            pcm[n] = static_cast<float>(amp * val * 0.55);
        }
    }
    return pcm;
}

// 1. test_yin_pitch_accuracy
bool test_yin_pitch_accuracy() {
    FrameFrontend fe;
    fe.init();
    FrameFrontendOutput out{};

    const double freqs[] = {82.406889, 100.0, 220.0, 440.0, 880.0};
    for (double f0 : freqs) {
        for (int mf = 0; mf <= 1; ++mf) {
            auto pcm = synth_harmonic(f0, kFrameSizeSamples, 0.5, mf == 1);
            fe.reset_state();
            fe.process_frame(pcm.data(), false, false, &out);
            const double est_hz = static_cast<double>(out.best_f0_hz);
            const double err_cent = std::fabs(1200.0 * std::log2(est_hz / f0));
            const double err_hz = std::fabs(est_hz - f0);
            if (std::fabs(f0 - 440.0) < 1.0) {
                REQUIRE(err_hz <= 0.5, "440Hz error > 0.5Hz: got " + std::to_string(est_hz));
            }
            REQUIRE(err_cent < 2.0, "Pitch error >= 2.0 cent at " + std::to_string(f0) +
                                    "Hz (mf=" + std::to_string(mf) + "): got " + std::to_string(est_hz) +
                                    " (" + std::to_string(err_cent) + " cent)");
            REQUIRE(out.best_pitch_conf >= 0.95f, "pitch_confidence < 0.95 at " + std::to_string(f0));
        }
    }
    return true;
}

// 2. test_hnr_boersma_window_correction
bool test_hnr_boersma_window_correction() {
    FrameFrontend fe;
    fe.init();
    FrameFrontendOutput out{};

    for (double f0 : {100.0, 440.0}) {
        auto pcm = synth_sine(f0, kFrameSizeSamples, 0.5);
        fe.reset_state();
        fe.process_frame(pcm.data(), false, false, &out);
        const float hnr = out.channels[MW_CH_HNR_DB];
        REQUIRE(hnr >= 30.0f, "Boersma HNR < 30.0 dB at " + std::to_string(f0) + "Hz: got " + std::to_string(hnr));
    }
    return true;
}

// 3. test_tuning_and_voiced_mask
bool test_tuning_and_voiced_mask() {
    OfflineFeatureExtractor ext;

    // (a) A4 = 448 Hz (+31.19 cent) and A4 = 432 Hz (-31.77 cent)
    for (double a4 : {448.0, 432.0}) {
        const double expected_cent = 1200.0 * std::log2(a4 / 440.0);
        auto pcm = synth_harmonic(a4, 48000u * 2u, 0.4);  // 2s (~196 frames >= 100)
        MemoryPcmReader reader(pcm.data(), pcm.size());
        ExtractConfig cfg{};
        cfg.source_type = MW_SOURCE_HTDEMUCS_VOCALS;
        ExtractedFeaturesNative feat{};
        REQUIRE(ext.extract_streaming(reader, cfg, nullptr, nullptr, &feat) == MW_OK, "extract failed");
        REQUIRE((feat.global_valid_flags & kGlobalFlagTuningEstimated) != 0u, "tuning flag not set");
        REQUIRE(std::fabs(feat.tuning_offset_cent - expected_cent) < 2.0,
                "tuning error >= 2.0 cent: expected " + std::to_string(expected_cent) +
                " got " + std::to_string(feat.tuning_offset_cent));
    }

    // (b) SNR 6dB fixed-seed noise tolerance + silence + clipping + <8 frame isolated spike removal
    std::mt19937 rng(42u);
    std::normal_distribution<float> gauss(0.0f, 1.0f);
    // Layout (frames): 0..29 silence, 30..34 5-frame spike (should be removed), 35..69 silence,
    // 70..169 440Hz @ SNR 6dB (voiced), 170..179 clipped 440Hz, 180..209 silence.
    const size_t total_frames = 210;
    const size_t total_samples = (total_frames - 1u) * kHopSamples + kFrameSizeSamples;
    std::vector<float> pcm(total_samples, 0.0f);

    auto add_tone = [&](size_t f_start, size_t f_end, double hz, double amp, double noise_sigma) {
        const size_t s0 = f_start * kHopSamples + 1024u;
        const size_t s1 = std::min(total_samples, f_end * kHopSamples + 1024u);
        for (size_t n = s0; n < s1; ++n) {
            const double t = static_cast<double>(n) / 48000.0;
            const double sig = amp * (std::sin(2.0 * kPi * hz * t) + 0.4 * std::sin(4.0 * kPi * hz * t));
            pcm[n] = static_cast<float>(sig + noise_sigma * gauss(rng));
        }
    };
    add_tone(30, 35, 440.0, 0.35, 0.0);    // 5-frame spike (<8 frames)
    // SNR 6dB: signal rms ~ 0.27, noise sigma ~ 0.135 -> ~6dB SNR
    add_tone(70, 170, 440.0, 0.35, 0.12);
    add_tone(170, 180, 440.0, 1.05, 0.0);  // Clipped (|x| >= 0.99)

    MemoryPcmReader reader(pcm.data(), pcm.size());
    ExtractConfig cfg{};
    cfg.source_type = MW_SOURCE_USER_TAKE;
    cfg.noise_floor_dbfs = -70.0f;
    ExtractedFeaturesNative feat{};
    REQUIRE(ext.extract_streaming(reader, cfg, nullptr, nullptr, &feat) == MW_OK, "noisy extract failed");
    REQUIRE(feat.tuning_offset_cent == 0.0f && (feat.global_valid_flags & kGlobalFlagTuningEstimated) == 0u,
            "user_take must not estimate tuning");

    // Silence frames 0..20 must be unvoiced.
    for (uint32_t t = 0; t < 20; ++t) {
        REQUIRE((feat.frame_flags[t] & FLAG_VOICED) == 0u, "silence marked voiced");
    }
    // 5-frame spike around 30..35 must be removed.
    for (uint32_t t = 25; t < 40; ++t) {
        REQUIRE((feat.frame_flags[t] & FLAG_VOICED) == 0u, "isolated <8 frame spike not removed");
    }
    // Majority of 6dB SNR segment (75..165) must be voiced.
    uint32_t voiced_cnt = 0;
    for (uint32_t t = 75; t < 165; ++t) {
        if ((feat.frame_flags[t] & FLAG_VOICED) != 0u) ++voiced_cnt;
    }
    REQUIRE(voiced_cnt >= 80u, "SNR 6dB voiced detection too low: " + std::to_string(voiced_cnt));
    // Clipped segment must set FLAG_CLIPPED.
    bool saw_clipped = false;
    for (uint32_t t = 170; t < 180; ++t) {
        if ((feat.frame_flags[t] & FLAG_CLIPPED) != 0u) saw_clipped = true;
    }
    REQUIRE(saw_clipped, "FLAG_CLIPPED not detected");
    return true;
}

// 4. test_guide_note_boundaries
bool test_guide_note_boundaries() {
    OfflineFeatureExtractor ext;
    ExtractConfig cfg{};
    cfg.source_type = MW_SOURCE_HTDEMUCS_VOCALS;
    cfg.noise_floor_dbfs = -75.0f;

    // (a) Adjacent semitone (MIDI 69 -> 70) must split into 2 notes.
    {
        std::vector<double> f0(120, 440.0);
        std::vector<double> amp(120, 0.4);
        const double a_sharp = 440.0 * std::pow(2.0, 1.0 / 12.0);
        for (size_t i = 60; i < 120; ++i) f0[i] = a_sharp;
        auto pcm = synth_f0_contour_pcm(f0, amp);
        MemoryPcmReader r(pcm.data(), pcm.size());
        ExtractedFeaturesNative feat{};
        REQUIRE(ext.extract_streaming(r, cfg, nullptr, nullptr, &feat) == MW_OK, "semitone extract failed");
        REQUIRE(feat.guide_notes.size() == 2u, "adjacent semitone expected 2 notes, got " + std::to_string(feat.guide_notes.size()));
        REQUIRE(feat.guide_notes[0].target_midi_q == 69 && feat.guide_notes[1].target_midi_q == 70, "semitone MIDI mismatch");
    }

    // (b) Vibrato (±45 cent, 5.5Hz) must NOT split into multiple notes.
    {
        std::vector<double> f0(120, 440.0);
        std::vector<double> amp(120, 0.4);
        for (size_t i = 0; i < 120; ++i) {
            const double cent = 45.0 * std::sin(2.0 * kPi * 5.5 * static_cast<double>(i) / 100.0);
            f0[i] = 440.0 * std::pow(2.0, cent / 1200.0);
        }
        auto pcm = synth_f0_contour_pcm(f0, amp);
        MemoryPcmReader r(pcm.data(), pcm.size());
        ExtractedFeaturesNative feat{};
        REQUIRE(ext.extract_streaming(r, cfg, nullptr, nullptr, &feat) == MW_OK, "vibrato extract failed");
        REQUIRE(feat.guide_notes.size() == 1u, "vibrato falsely split into " + std::to_string(feat.guide_notes.size()) + " notes");
    }

    // (c) Repeated same note split by >= 6 dB RMS valley, and by >= 30ms (3+ frame) unvoiced gap.
    {
        // RMS valley >= 12 dB dip around frame 60..63
        std::vector<double> f0(120, 440.0);
        std::vector<double> amp(120, 0.45);
        for (size_t i = 58; i <= 63; ++i) amp[i] = 0.08;  // -15 dB valley
        auto pcm = synth_f0_contour_pcm(f0, amp);
        MemoryPcmReader r(pcm.data(), pcm.size());
        ExtractedFeaturesNative feat{};
        REQUIRE(ext.extract_streaming(r, cfg, nullptr, nullptr, &feat) == MW_OK, "rms valley extract failed");
        REQUIRE(feat.guide_notes.size() >= 2u, "RMS valley did not split repeated note");
    }
    {
        // Unvoiced gap >= 30ms (8 frames silent gap at 55..62)
        std::vector<double> f0(120, 440.0);
        std::vector<double> amp(120, 0.45);
        for (size_t i = 55; i < 63; ++i) amp[i] = 0.0;
        auto pcm = synth_f0_contour_pcm(f0, amp);
        MemoryPcmReader r(pcm.data(), pcm.size());
        ExtractedFeaturesNative feat{};
        REQUIRE(ext.extract_streaming(r, cfg, nullptr, nullptr, &feat) == MW_OK, "gap extract failed");
        REQUIRE(feat.guide_notes.size() == 2u, "30ms+ gap expected 2 notes, got " + std::to_string(feat.guide_notes.size()));
    }

    // (d) Short note boundary: 5-frame (<80ms) different pitch is excluded, whereas 14-frame (>=80ms) is kept.
    {
        std::vector<double> f0(120, 440.0);
        std::vector<double> amp(120, 0.45);
        const double d5 = 440.0 * std::pow(2.0, 5.0 / 12.0);
        for (size_t i = 55; i < 60; ++i) f0[i] = d5;  // 50ms < 80ms
        auto pcm = synth_f0_contour_pcm(f0, amp);
        MemoryPcmReader r(pcm.data(), pcm.size());
        ExtractedFeaturesNative feat{};
        REQUIRE(ext.extract_streaming(r, cfg, nullptr, nullptr, &feat) == MW_OK, "short note extract failed");
        for (const auto& g : feat.guide_notes) {
            REQUIRE(g.target_midi_q != 74, "short <80ms different-semitone note should be excluded");
        }
    }
    return true;
}

// 5. test_scoop_boundaries
bool test_scoop_boundaries() {
    OfflineFeatureExtractor ext;
    ExtractConfig cfg{};
    cfg.source_type = MW_SOURCE_USER_TAKE;
    cfg.noise_floor_dbfs = -75.0f;

    auto run_scoop_case = [&](double dip_cent, size_t leading_silence_frames, ExtractedFeaturesNative* out) -> bool {
        const size_t n_frames = leading_silence_frames + 80u;
        std::vector<double> f0(n_frames, 0.0);
        std::vector<double> amp(n_frames, 0.0);
        for (size_t i = 0; i < 80u; ++i) {
            const size_t idx = leading_silence_frames + i;
            amp[idx] = 0.45;
            double cent = 0.0;
            if (i < 18u) {
                // Linear scoop from -150 cent to 0 cent over 180ms (18 frames).
                cent = -150.0 * (1.0 - static_cast<double>(i) / 18.0);
                // Optional drawdown dip around frame 9..11.
                if (dip_cent > 0.0 && i == 10u) {
                    cent -= dip_cent;
                }
            }
            f0[idx] = 440.0 * std::pow(2.0, cent / 1200.0);
        }
        auto pcm = synth_f0_contour_pcm(f0, amp);
        MemoryPcmReader r(pcm.data(), pcm.size());
        return ext.extract_streaming(r, cfg, nullptr, nullptr, out) == MW_OK;
    };

    // (a) Clean -150 cent / 180ms scoop starting at frame 0 (tests start_frame < 22 non-underflow).
    {
        ExtractedFeaturesNative feat{};
        REQUIRE(run_scoop_case(0.0, 0u, &feat), "scoop extract failed");
        REQUIRE(!feat.scoop_spans.empty(), "clean -150c/180ms scoop not detected");
        REQUIRE(feat.scoop_spans[0].depth_cent <= -80.0f && feat.scoop_spans[0].depth_cent >= -300.0f,
                "scoop depth out of range: " + std::to_string(feat.scoop_spans[0].depth_cent));
    }

    // (b) 14 cent drawdown (pass) vs 16 cent drawdown (reject) with settled plateaus (DD-2 §8 #5).
    {
        auto run_plateau_dip = [&](double dip_cent, ExtractedFeaturesNative* out) -> bool {
            const size_t n_frames = 100u;
            std::vector<double> f0(n_frames, 0.0);
            std::vector<double> amp(n_frames, 0.0);
            for (size_t i = 0; i < 90u; ++i) {
                const size_t idx = 5u + i;
                amp[idx] = 0.45;
                double cent = 0.0;
                if (i < 4u) {
                    cent = -160.0 + 10.0 * static_cast<double>(i);  // -160 -> -130
                } else if (i < 8u) {
                    cent = -120.0;  // Settled peak plateau (-120c)
                } else if (i < 12u) {
                    cent = -120.0 - dip_cent;  // Settled dip plateau (-120 - dip_cent)
                } else if (i < 18u) {
                    cent = (-120.0 - dip_cent) + (120.0 + dip_cent) * static_cast<double>(i - 12u) / 6.0;
                }
                f0[idx] = 440.0 * std::pow(2.0, cent / 1200.0);
            }
            auto pcm = synth_f0_contour_pcm(f0, amp);
            MemoryPcmReader r(pcm.data(), pcm.size());
            return ext.extract_streaming(r, cfg, nullptr, nullptr, out) == MW_OK;
        };

        ExtractedFeaturesNative feat_pass{};
        REQUIRE(run_plateau_dip(14.0, &feat_pass), "14c dip extract failed");
        REQUIRE(!feat_pass.scoop_spans.empty(), "14 cent (<15c) drawdown scoop should pass");

        ExtractedFeaturesNative feat_reject{};
        REQUIRE(run_plateau_dip(16.0, &feat_reject), "16c dip extract failed");
        // No scoop may span across the 16 cent drawdown dip (frames 11..23).
        for (const auto& sc : feat_reject.scoop_spans) {
            REQUIRE(!(sc.start_frame <= 10u && sc.end_frame >= 18u),
                    "scoop should not cross >=15 cent drawdown dip");
        }
    }
    return true;
}

// 6. test_vibrato_boundaries
bool test_vibrato_boundaries() {
    OfflineFeatureExtractor ext;
    ExtractConfig cfg{};
    cfg.source_type = MW_SOURCE_USER_TAKE;
    cfg.noise_floor_dbfs = -75.0f;

    auto run_vib = [&](double rate_hz, double amp_cent, size_t vib_frames, double noise_sigma, ExtractedFeaturesNative* out) -> bool {
        const size_t n_frames = std::max<size_t>(vib_frames + 20u, 80u);
        std::vector<double> f0(n_frames, 440.0);
        std::vector<double> amp(n_frames, 0.45);
        for (size_t i = 0; i < vib_frames; ++i) {
            const double cent = amp_cent * std::sin(2.0 * kPi * rate_hz * static_cast<double>(i) / 100.0);
            f0[10u + i] = 440.0 * std::pow(2.0, cent / 1200.0);
        }
        auto pcm = synth_f0_contour_pcm(f0, amp);
        if (noise_sigma > 0.0) {
            std::mt19937 rng(123u);
            std::normal_distribution<float> g(0.0f, static_cast<float>(noise_sigma));
            for (float& x : pcm) x += g(rng);
        }
        MemoryPcmReader r(pcm.data(), pcm.size());
        return ext.extract_streaming(r, cfg, nullptr, nullptr, out) == MW_OK;
    };

    // Pass: 5.5 Hz / ±45 cent / 700ms (70 frames)
    {
        ExtractedFeaturesNative feat{};
        REQUIRE(run_vib(5.5, 45.0, 70u, 0.0, &feat), "pass vibrato extract failed");
        REQUIRE(!feat.vibrato_spans.empty(), "5.5Hz/45c/700ms vibrato not detected");
        const auto& v = feat.vibrato_spans[0];
        REQUIRE(std::fabs(v.rate_hz - 5.5f) < 0.6f, "vibrato rate mismatch: " + std::to_string(v.rate_hz));
        REQUIRE(v.extent_cent >= 20.0f && v.extent_cent <= 120.0f, "vibrato extent out of range");
    }

    // Reject: 4.0 Hz (< 4.5 Hz)
    {
        ExtractedFeaturesNative feat{};
        REQUIRE(run_vib(4.0, 45.0, 70u, 0.0, &feat), "4.0Hz extract failed");
        REQUIRE(feat.vibrato_spans.empty(), "4.0Hz vibrato should be rejected");
    }

    // Reject: 8.0 Hz (> 7.5 Hz)
    {
        ExtractedFeaturesNative feat{};
        REQUIRE(run_vib(8.0, 45.0, 70u, 0.0, &feat), "8.0Hz extract failed");
        REQUIRE(feat.vibrato_spans.empty(), "8.0Hz vibrato should be rejected");
    }

    // Reject: ±15 cent (< 20 cent)
    {
        ExtractedFeaturesNative feat{};
        REQUIRE(run_vib(5.5, 15.0, 70u, 0.0, &feat), "15c extract failed");
        REQUIRE(feat.vibrato_spans.empty(), "15c vibrato should be rejected");
    }

    // Reject: 400ms (40 frames < 45 frames)
    {
        ExtractedFeaturesNative feat{};
        REQUIRE(run_vib(5.5, 45.0, 40u, 0.0, &feat), "400ms extract failed");
        REQUIRE(feat.vibrato_spans.empty(), "400ms vibrato should be rejected");
    }

    // Reject: heavy noise dropping pitch_confidence < 0.72
    {
        ExtractedFeaturesNative feat{};
        REQUIRE(run_vib(5.5, 45.0, 70u, 0.9, &feat), "noisy vibrato extract failed");
        REQUIRE(feat.vibrato_spans.empty(), "low-confidence vibrato should be rejected");
    }
    return true;
}

// 7. test_polyphase_fir_resampler
bool test_polyphase_fir_resampler() {
    // (a) Passband SNR > 80 dB at 1kHz, 8kHz, 18kHz for both directions.
    auto check_passband = [](PolyphaseResampler::Direction dir, double sr_in, double sr_out, double freq) -> bool {
        const size_t n_in = static_cast<size_t>(sr_in);  // 1.0s
        auto in = synth_sine(freq, n_in, 0.8, sr_in);
        PolyphaseResampler rs(dir);
        std::vector<float> out;
        rs.process(in.data(), in.size(), out);
        rs.flush(out);

        // Compare steady interior [2000 .. out.size()-2000] against exact reference sine at sr_out.
        double sig_e = 0.0;
        double err_e = 0.0;
        const size_t margin = 2000u;
        for (size_t n = margin; n + margin < out.size(); ++n) {
            const double ref = 0.8 * std::sin(2.0 * kPi * freq * static_cast<double>(n) / sr_out);
            const double diff = static_cast<double>(out[n]) - ref;
            sig_e += ref * ref;
            err_e += diff * diff;
        }
        const double snr_db = 10.0 * std::log10(sig_e / std::max(err_e, 1e-18));
        if (snr_db <= 80.0) {
            std::cerr << "[FAIL] passband SNR=" << snr_db << " dB at " << freq << "Hz\n";
            return false;
        }
        return true;
    };

    for (double f : {1000.0, 8000.0, 18000.0}) {
        REQUIRE(check_passband(PolyphaseResampler::Direction::k44100To48000, 44100.0, 48000.0, f), "44.1->48 passband failed");
        REQUIRE(check_passband(PolyphaseResampler::Direction::k48000To44100, 48000.0, 44100.0, f), "48->44.1 passband failed");
    }

    // (b) Stopband / aliasing rejection >= 85 dB at 22.05-23.5 kHz when downsampling 48k -> 44.1k.
    for (double f : {22050.0, 22500.0, 23000.0, 23500.0}) {
        auto in = synth_sine(f, 48000u, 0.8, 48000.0);
        PolyphaseResampler rs(PolyphaseResampler::Direction::k48000To44100);
        std::vector<float> out;
        rs.process(in.data(), in.size(), out);
        rs.flush(out);
        double out_e = 0.0;
        double in_e = 0.0;
        const size_t margin = 2000u;
        for (size_t n = margin; n + margin < out.size(); ++n) {
            out_e += static_cast<double>(out[n]) * static_cast<double>(out[n]);
        }
        for (size_t n = margin; n + margin < in.size(); ++n) {
            in_e += static_cast<double>(in[n]) * static_cast<double>(in[n]);
        }
        const double out_rms = std::sqrt(out_e / static_cast<double>(out.size() - 2u * margin));
        const double in_rms = std::sqrt(in_e / static_cast<double>(in.size() - 2u * margin));
        const double atten_db = 20.0 * std::log10(in_rms / std::max(out_rms, 1e-12));
        REQUIRE(atten_db >= 85.0, "stopband attenuation < 85 dB at " + std::to_string(f) + "Hz: got " + std::to_string(atten_db));
    }

    // (c) Impulse centroid group delay error <= 0.5 samples.
    for (auto dir : {PolyphaseResampler::Direction::k44100To48000, PolyphaseResampler::Direction::k48000To44100}) {
        const size_t n_in = 4096u;
        const size_t imp_in = 2048u;
        std::vector<float> in(n_in, 0.0f);
        in[imp_in] = 1.0f;
        PolyphaseResampler rs(dir);
        std::vector<float> out;
        rs.process(in.data(), in.size(), out);
        rs.flush(out);

        double num = 0.0;
        double den = 0.0;
        for (size_t n = 0; n < out.size(); ++n) {
            const double e = static_cast<double>(out[n]) * static_cast<double>(out[n]);
            num += static_cast<double>(n) * e;
            den += e;
        }
        const double centroid = num / std::max(den, 1e-12);
        const double expected = (dir == PolyphaseResampler::Direction::k44100To48000)
            ? (static_cast<double>(imp_in) * 48000.0 / 44100.0)
            : (static_cast<double>(imp_in) * 44100.0 / 48000.0);
        const double err = std::fabs(centroid - expected);
        REQUIRE(err <= 0.5, "group delay centroid error > 0.5 samples: got " + std::to_string(err));
    }

    // (d) Chunked streaming equivalence + double-flush idempotency.
    {
        auto in = synth_sine(1000.0, 48000u, 0.5, 48000.0);
        PolyphaseResampler rs_bulk(PolyphaseResampler::Direction::k48000To44100);
        std::vector<float> out_bulk;
        rs_bulk.process(in.data(), in.size(), out_bulk);
        rs_bulk.flush(out_bulk);

        PolyphaseResampler rs_chunk(PolyphaseResampler::Direction::k48000To44100);
        std::vector<float> out_chunk;
        for (size_t off = 0; off < in.size(); off += 317u) {
            const size_t n = std::min<size_t>(317u, in.size() - off);
            rs_chunk.process(in.data() + off, n, out_chunk);
        }
        rs_chunk.flush(out_chunk);
        const size_t after_first_flush = out_chunk.size();
        const size_t second_flush = rs_chunk.flush(out_chunk);
        REQUIRE(second_flush == 0u && out_chunk.size() == after_first_flush, "double flush not idempotent");
        REQUIRE(out_chunk.size() == out_bulk.size(), "chunked output length mismatch");
        float max_diff = 0.0f;
        for (size_t i = 0; i < out_bulk.size(); ++i) {
            max_diff = std::max(max_diff, std::fabs(out_chunk[i] - out_bulk[i]));
        }
        REQUIRE(max_diff < 1e-6f, "chunked vs bulk resampler mismatch");
    }
    return true;
}

// 8. test_umxhq_fractional_delay_subtraction
bool test_umxhq_fractional_delay_subtraction() {
    const size_t total = 48000u * 3u;  // 3 seconds: vocal in [0..1s) and [2..3s), silent interlude in [1..2s)
    std::vector<float> inst_true(total, 0.0f);
    std::vector<float> vocal_orig(total, 0.0f);
    for (size_t n = 0; n < total; ++n) {
        const double t = static_cast<double>(n) / 48000.0;
        inst_true[n] = static_cast<float>(0.25 * std::sin(2.0 * kPi * 130.81 * t));
        if (n < 48000u || n >= 96000u) {
            vocal_orig[n] = static_cast<float>(0.45 * std::sin(2.0 * kPi * 440.0 * t) +
                                               0.20 * std::sin(2.0 * kPi * 880.0 * t));
        }
    }

    for (double delay : {17.0, 17.5}) {
        // mix(n) = inst_true(n) + vocal_orig(n), while separated vocal is shifted:
        // vocal_sep(n) = vocal_orig(n + delay) so vocal_sep(n - delay) == vocal_orig(n).
        std::vector<float> mix(total, 0.0f);
        std::vector<float> vocal_sep(total, 0.0f);
        for (size_t n = 0; n < total; ++n) {
            mix[n] = inst_true[n] + vocal_orig[n];
            const double t_shift = (static_cast<double>(n) + delay) / 48000.0;
            const double n_shift = static_cast<double>(n) + delay;
            if (n_shift < 48000.0 || n_shift >= 96000.0) {
                vocal_sep[n] = static_cast<float>(0.45 * std::sin(2.0 * kPi * 440.0 * t_shift) +
                                                  0.20 * std::sin(2.0 * kPi * 880.0 * t_shift));
            }
        }

        VocalSubtractor sub;
        std::vector<float> inst_out;
        sub.process_full(mix.data(), vocal_sep.data(), total, inst_out);
        REQUIRE(inst_out.size() == total, "inst_out size mismatch");

        // Measure vocal residual suppression in interior of chunk 0 [4000..44000] and chunk 2 [100000..140000].
        double voc_e = 0.0;
        double res_e = 0.0;
        for (size_t n = 4000u; n < 44000u; ++n) {
            const double v = static_cast<double>(vocal_orig[n]);
            const double err = static_cast<double>(inst_out[n] - inst_true[n]);
            voc_e += v * v;
            res_e += err * err;
        }
        const double supp_db = 10.0 * std::log10(voc_e / std::max(res_e, 1e-18));
        REQUIRE(supp_db > 35.0, "vocal suppression <= 35 dB at delay=" + std::to_string(delay) +
                                ": got " + std::to_string(supp_db) + " dB");

        // Check interlude preservation [52000..92000] and no chunk boundary click.
        double interlude_err = 0.0;
        for (size_t n = 52000u; n < 92000u; ++n) {
            interlude_err = std::max(interlude_err, std::fabs(static_cast<double>(inst_out[n] - inst_true[n])));
        }
        REQUIRE(interlude_err < 1e-3, "interlude degraded: " + std::to_string(interlude_err));

        // Verify limiter output < 0.89125f even on hot inputs.
        REQUIRE(std::fabs(soft_knee_limiter_minus1dbfs(5.0f)) < 0.89125f, "limiter exceeded -1 dBFS");
        REQUIRE(std::fabs(soft_knee_limiter_minus1dbfs(-5.0f)) < 0.89125f, "limiter exceeded -1 dBFS neg");
        REQUIRE(soft_knee_limiter_minus1dbfs(0.5f) == 0.5f, "limiter not linear below knee");
    }
    return true;
}

// 9. test_non_finite_cancel_and_corrupt
bool test_non_finite_cancel_and_corrupt() {
    // (a) Non-finite input sanitization (no Sticky NaN, non_finite_count > 0)
    auto pcm = synth_harmonic(440.0, 48000u, 0.4);
    pcm[100] = std::numeric_limits<float>::quiet_NaN();
    pcm[5000] = std::numeric_limits<float>::infinity();
    pcm[10000] = -std::numeric_limits<float>::infinity();

    OfflineFeatureExtractor ext;
    ExtractConfig cfg{};
    cfg.source_type = MW_SOURCE_USER_TAKE;
    MemoryPcmReader r1(pcm.data(), pcm.size());
    ExtractedFeaturesNative feat{};
    uint32_t nf_count = 0;
    REQUIRE(ext.extract_streaming(r1, cfg, nullptr, nullptr, &feat, &nf_count) == MW_OK, "non-finite extract failed");
    REQUIRE(nf_count > 0u, "non_finite_count should be > 0");
    for (float v : feat.soa_features) {
        REQUIRE(std::isfinite(v), "Sticky NaN/Inf leaked into output SoA");
    }

    // (b) Cancellation returns MW_ERR_CANCELLED (-105).
    std::atomic<bool> cancel{true};
    std::atomic<int32_t> progress{0};
    MemoryPcmReader r2(pcm.data(), pcm.size());
    ExtractedFeaturesNative feat_cancel{};
    REQUIRE(ext.extract_streaming(r2, cfg, &cancel, &progress, &feat_cancel) == MW_ERR_CANCELLED,
            "cancel_flag did not return MW_ERR_CANCELLED");

    // (c) Corrupt binary / CRC mismatch rejected.
    std::vector<uint8_t> bin(kDirectBufferCapacityBytes);
    size_t written = 0;
    REQUIRE(RefFeaturesSerializer::write_v2(feat, bin.data(), bin.size(), &written, true) == MW_OK, "serialize failed");
    bin.resize(written);
    bin[written - 1u] ^= 0xFFu;  // Corrupt CRC32
    ExtractedFeaturesNative parsed{};
    REQUIRE(parse_ref_features_v2(bin.data(), bin.size(), kSourceMaskUser, true, &parsed) == MW_ERR_CRC_MISMATCH,
            "corrupted CRC not rejected");
    bin[0] = 'X';  // Corrupt magic
    REQUIRE(parse_ref_features_v2(bin.data(), bin.size(), kSourceMaskUser, false, &parsed) == MW_ERR_FORMAT_CORRUPT,
            "corrupted magic not rejected");
    return true;
}

// 10. test_tsan_spsc_and_parallel_extractor
bool test_tsan_spsc_and_parallel_extractor() {
    // (a) SPSC ring buffer 2-thread stress test.
    SpscRingBuffer<float, 1024u> rb;
    constexpr size_t kTotalItems = 100000u;
    std::atomic<bool> ok{true};

    std::thread producer([&]() {
        std::array<float, 64> chunk{};
        size_t sent = 0;
        while (sent < kTotalItems) {
            const size_t n = std::min(chunk.size(), kTotalItems - sent);
            for (size_t i = 0; i < n; ++i) {
                chunk[i] = static_cast<float>(sent + i);
            }
            size_t pushed = 0;
            while (pushed < n) {
                pushed += rb.push(chunk.data() + pushed, n - pushed);
            }
            sent += n;
        }
    });

    std::thread consumer([&]() {
        std::array<float, 48> chunk{};
        size_t recvd = 0;
        while (recvd < kTotalItems) {
            const size_t n = rb.pop(chunk.data(), chunk.size());
            for (size_t i = 0; i < n; ++i) {
                if (chunk[i] != static_cast<float>(recvd + i)) {
                    ok.store(false, std::memory_order_relaxed);
                }
            }
            recvd += n;
        }
    });

    producer.join();
    consumer.join();
    REQUIRE(ok.load(), "SPSC ring buffer data mismatch");

    // (b) 2 parallel OfflineFeatureExtractor jobs (verifies zero global/static mutable state under TSan).
    auto pcm1 = synth_harmonic(220.0, 48000u, 0.4);
    auto pcm2 = synth_harmonic(440.0, 48000u, 0.4);
    ExtractedFeaturesNative out1{};
    ExtractedFeaturesNative out2{};
    MwStatus st1 = MW_ERR_INTERNAL;
    MwStatus st2 = MW_ERR_INTERNAL;

    std::thread j1([&]() {
        OfflineFeatureExtractor ext;
        ExtractConfig cfg{};
        cfg.source_type = MW_SOURCE_HTDEMUCS_VOCALS;
        MemoryPcmReader r(pcm1.data(), pcm1.size());
        st1 = ext.extract_streaming(r, cfg, nullptr, nullptr, &out1);
    });
    std::thread j2([&]() {
        OfflineFeatureExtractor ext;
        ExtractConfig cfg{};
        cfg.source_type = MW_SOURCE_USER_TAKE;
        MemoryPcmReader r(pcm2.data(), pcm2.size());
        st2 = ext.extract_streaming(r, cfg, nullptr, nullptr, &out2);
    });
    j1.join();
    j2.join();
    REQUIRE(st1 == MW_OK && st2 == MW_OK, "parallel OfflineFeatureExtractor failed");
    REQUIRE(out1.frame_count == out2.frame_count && out1.frame_count > 0u, "parallel frame count mismatch");
    return true;
}

// 12. test_ref_features_v2_golden_roundtrip
bool test_ref_features_v2_golden_roundtrip() {
    // Synthesize deterministic 10-second melody (1000 frames).
    std::vector<double> f0(1000, 0.0);
    std::vector<double> amp(1000, 0.0);
    const int melody_midi[] = {60, 62, 64, 65, 67, 69, 71, 72};
    for (int note = 0; note < 8; ++note) {
        const size_t base = static_cast<size_t>(note) * 120u + 20u;
        const double hz = 440.0 * std::pow(2.0, (melody_midi[note] - 69.0) / 12.0);
        for (size_t i = 0; i < 80u && base + i < 1000u; ++i) {
            f0[base + i] = hz;
            amp[base + i] = 0.4;
        }
    }
    auto pcm = synth_f0_contour_pcm(f0, amp);

    OfflineFeatureExtractor ext;
    ExtractConfig cfg{};
    cfg.source_type = MW_SOURCE_HTDEMUCS_VOCALS;
    ExtractedFeaturesNative feat1{};
    ExtractedFeaturesNative feat2{};
    {
        MemoryPcmReader r(pcm.data(), pcm.size());
        REQUIRE(ext.extract_streaming(r, cfg, nullptr, nullptr, &feat1) == MW_OK, "run1 failed");
    }
    {
        MemoryPcmReader r(pcm.data(), pcm.size());
        REQUIRE(ext.extract_streaming(r, cfg, nullptr, nullptr, &feat2) == MW_OK, "run2 failed");
    }

    // Serialize -> parse roundtrip & bit-exact determinism across runs.
    std::vector<uint8_t> buf1(kDirectBufferCapacityBytes);
    std::vector<uint8_t> buf2(kDirectBufferCapacityBytes);
    size_t w1 = 0, w2 = 0;
    REQUIRE(RefFeaturesSerializer::write_v2(feat1, buf1.data(), buf1.size(), &w1, true) == MW_OK, "ser1 failed");
    REQUIRE(RefFeaturesSerializer::write_v2(feat2, buf2.data(), buf2.size(), &w2, true) == MW_OK, "ser2 failed");
    REQUIRE(w1 == w2 && std::memcmp(buf1.data(), buf2.data(), w1) == 0, "non-deterministic binary output");

    ExtractedFeaturesNative parsed{};
    REQUIRE(parse_ref_features_v2(buf1.data(), w1, kSourceMaskRef, true, &parsed) == MW_OK, "parse roundtrip failed");
    REQUIRE(parsed.frame_count == feat1.frame_count, "frame_count mismatch");
    REQUIRE(parsed.total_samples == feat1.total_samples, "total_samples mismatch");
    REQUIRE(parsed.global_valid_flags == feat1.global_valid_flags, "global_valid_flags mismatch");
    REQUIRE(parsed.frame_flags == feat1.frame_flags, "frame_flags mismatch");
    REQUIRE(parsed.guide_notes.size() == feat1.guide_notes.size() && parsed.guide_notes.size() >= 6u,
            "guide_notes mismatch");
    for (size_t i = 0; i < parsed.soa_features.size(); ++i) {
        REQUIRE(std::fabs(parsed.soa_features[i] - feat1.soa_features[i]) <= 1e-6f, "SoA float eps mismatch");
    }
    return true;
}

// 13. test_correlation_mono_downmix
bool test_correlation_mono_downmix() {
    const size_t n = 1024u;
    std::vector<float> stereo(n * 2u, 0.0f);
    std::vector<float> mono(n, 0.0f);

    // (a) In-phase: L == R -> corr ≈ +1.0 -> 0.5*(L+R) == L
    for (size_t i = 0; i < n; ++i) {
        const float s = std::sin(2.0f * static_cast<float>(kPi) * 440.0f * static_cast<float>(i) / 48000.0f);
        stereo[2u * i] = s;
        stereo[2u * i + 1u] = s;
    }
    StereoCorrelationStats s1{};
    s1.accumulate_interleaved(stereo.data(), n);
    REQUIRE(s1.correlation() > 0.999, "in-phase correlation != +1.0");
    REQUIRE(!s1.use_dominant_channel(), "in-phase should not use dominant channel");
    downmix_stereo_to_mono(stereo.data(), n, s1, mono.data());
    REQUIRE(std::fabs(mono[10] - stereo[20]) < 1e-6f, "in-phase downmix mismatch");

    // (b) Out-of-phase: L = -R (with slight L dominance) -> corr < -0.25 -> no phase cancellation
    for (size_t i = 0; i < n; ++i) {
        const float s = std::sin(2.0f * static_cast<float>(kPi) * 440.0f * static_cast<float>(i) / 48000.0f);
        stereo[2u * i] = s;
        stereo[2u * i + 1u] = -0.95f * s;
    }
    StereoCorrelationStats s2{};
    s2.accumulate_interleaved(stereo.data(), n);
    REQUIRE(s2.correlation() < -0.99, "out-of-phase correlation not negative");
    REQUIRE(s2.use_dominant_channel() && s2.left_dominant(), "should select dominant L channel");
    downmix_stereo_to_mono(stereo.data(), n, s2, mono.data());
    double energy = 0.0;
    for (float x : mono) energy += static_cast<double>(x) * static_cast<double>(x);
    REQUIRE(energy > 400.0, "out-of-phase downmix suffered phase cancellation");

    // (c) Zero-energy silence -> corr = 1.0, zero NaN
    std::fill(stereo.begin(), stereo.end(), 0.0f);
    StereoCorrelationStats s3{};
    s3.accumulate_interleaved(stereo.data(), n);
    REQUIRE(s3.correlation() == 1.0 && std::isfinite(s3.correlation()), "silence correlation != 1.0");
    downmix_stereo_to_mono(stereo.data(), n, s3, mono.data());
    for (float x : mono) {
        REQUIRE(std::isfinite(x) && x == 0.0f, "silence downmix non-zero or NaN");
    }
    return true;
}

bool test_vocal_subtractor_streaming_parity_and_leading_silence() {
    // 2.5 seconds at 48kHz with leading 0.25s silence (12,000 samples > 4,096) in chunk 0
    // followed by a delayed vocal + instrumental mix.
    const size_t total = 120000u;
    std::vector<float> vocal(total, 0.0f);
    std::vector<float> mix(total, 0.0f);
    constexpr double kTwoPi = 6.28318530717958647692;
    const double delay = 3.5;

    for (size_t i = 0; i < total; ++i) {
        const double t = static_cast<double>(i) / 48000.0;
        const float inst = 0.20f * static_cast<float>(std::sin(kTwoPi * 220.0 * t));
        float v = 0.0f;
        float v_delayed = 0.0f;
        if (i >= 12000u) {
            v = 0.35f * static_cast<float>(std::sin(kTwoPi * 440.0 * t) + 0.4 * std::sin(kTwoPi * 880.0 * t));
        }
        const double td = (static_cast<double>(i) - delay) / 48000.0;
        if (static_cast<double>(i) - delay >= 12000.0) {
            v_delayed = 0.35f * static_cast<float>(std::sin(kTwoPi * 440.0 * td) + 0.4 * std::sin(kTwoPi * 880.0 * td));
        }
        vocal[i] = v;
        mix[i] = inst + 0.9f * v_delayed;
    }

    VocalSubtractor s_full;
    std::vector<float> full_out;
    s_full.process_full(mix.data(), vocal.data(), total, full_out);

    VocalSubtractor s_stream;
    std::vector<float> stream_out;
    stream_out.reserve(total);
    const bool ok = s_stream.process_streaming(mix.data(), vocal.data(), total,
        [&](const float* chunk, size_t len) -> bool {
            stream_out.insert(stream_out.end(), chunk, chunk + len);
            return true;
        });
    if (!ok || stream_out.size() != full_out.size()) {
        std::cerr << "Streaming parity size mismatch\n";
        return false;
    }
    float max_diff = 0.0f;
    for (size_t i = 0; i < total; ++i) {
        max_diff = std::max(max_diff, std::fabs(full_out[i] - stream_out[i]));
    }
    if (max_diff >= 1e-6f) {
        std::cerr << "Streaming vs full max_diff=" << max_diff << " >= 1e-6\n";
        return false;
    }

    // Verify vocal cancellation succeeded in chunk 0 despite 12,000 samples of leading silence.
    double err_e = 0.0;
    double ref_e = 0.0;
    for (size_t i = 16000u; i < 44000u; ++i) {
        const double t = static_cast<double>(i) / 48000.0;
        const double inst = 0.20 * std::sin(kTwoPi * 220.0 * t);
        const double diff = static_cast<double>(full_out[i]) - inst;
        err_e += diff * diff;
        ref_e += inst * inst;
    }
    const double snr_db = 10.0 * std::log10(ref_e / std::max(err_e, 1e-12));
    if (snr_db < 15.0) {
        std::cerr << "Leading-silence max-energy delay estimation failed: snr_db=" << snr_db << "\n";
        return false;
    }
    return true;
}

}  // namespace

int main(int argc, char** argv) {
    struct Entry {
        const char* name;
        bool (*fn)();
    };
    const Entry tests[] = {
        {"test_yin_pitch_accuracy", test_yin_pitch_accuracy},
        {"test_hnr_boersma_window_correction", test_hnr_boersma_window_correction},
        {"test_tuning_and_voiced_mask", test_tuning_and_voiced_mask},
        {"test_guide_note_boundaries", test_guide_note_boundaries},
        {"test_scoop_boundaries", test_scoop_boundaries},
        {"test_vibrato_boundaries", test_vibrato_boundaries},
        {"test_polyphase_fir_resampler", test_polyphase_fir_resampler},
        {"test_umxhq_fractional_delay_subtraction", test_umxhq_fractional_delay_subtraction},
        {"test_non_finite_cancel_and_corrupt", test_non_finite_cancel_and_corrupt},
        {"test_tsan_spsc_and_parallel_extractor", test_tsan_spsc_and_parallel_extractor},
        {"test_ref_features_v2_golden_roundtrip", test_ref_features_v2_golden_roundtrip},
        {"test_correlation_mono_downmix", test_correlation_mono_downmix},
        {"test_vocal_subtractor_streaming_parity_and_leading_silence", test_vocal_subtractor_streaming_parity_and_leading_silence},
    };

    const std::string filter = (argc >= 2) ? argv[1] : "";
    bool matched = false;
    for (const auto& t : tests) {
        if (!filter.empty() && filter != t.name) {
            continue;
        }
        matched = true;
        if (!t.fn()) {
            std::cerr << "FAILED: " << t.name << "\n";
            return 1;
        }
        std::cout << "[PASS] " << t.name << "\n";
    }
    if (!matched) {
        std::cerr << "Unknown test name: " << filter << "\n";
        return 2;
    }
    return 0;
}
