#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <iostream>
#include <memory>
#include <string>
#include <thread>
#include <vector>

#include "miswolf/audio_backend.h"
#include "miswolf/audio_engine_session.h"
#include "miswolf/calibration_and_guards.h"
#include "miswolf/contracts_v2.h"
#include "miswolf/playback_mixer.h"

namespace {

constexpr double kPi = 3.14159265358979323846;

#define REQUIRE(cond)                                                                              \
    do {                                                                                           \
        if (!(cond)) {                                                                             \
            std::cerr << "FAIL [" << __FILE__ << ":" << __LINE__ << "]: " #cond << "\n";           \
            std::exit(1);                                                                          \
        }                                                                                          \
    } while (0)

std::filesystem::path make_temp_dir(const std::string& tag) {
    const auto base = std::filesystem::temp_directory_path();
    const auto ts = std::chrono::steady_clock::now().time_since_epoch().count();
    auto dir = base / ("miswolf_ae_test_" + tag + "_" + std::to_string(ts));
    std::filesystem::create_directories(dir);
    return dir;
}

void write_i16_file(const std::filesystem::path& path, const std::vector<int16_t>& samples) {
    int fd = ::open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    REQUIRE(fd >= 0);
    const size_t total = samples.size() * sizeof(int16_t);
    size_t done = 0u;
    while (done < total) {
        const ssize_t n = ::write(fd, reinterpret_cast<const uint8_t*>(samples.data()) + done, total - done);
        REQUIRE(n > 0);
        done += static_cast<size_t>(n);
    }
    ::close(fd);
}

void write_f32_file(const std::filesystem::path& path, const std::vector<float>& samples) {
    int fd = ::open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    REQUIRE(fd >= 0);
    const size_t total = samples.size() * sizeof(float);
    size_t done = 0u;
    while (done < total) {
        const ssize_t n = ::write(fd, reinterpret_cast<const uint8_t*>(samples.data()) + done, total - done);
        REQUIRE(n > 0);
        done += static_cast<size_t>(n);
    }
    ::close(fd);
}

std::vector<int16_t> make_sine_i16(size_t count, double freq_hz, double amp, double sr = 48000.0) {
    std::vector<int16_t> out(count);
    for (size_t i = 0; i < count; ++i) {
        const double v = amp * std::sin(2.0 * kPi * freq_hz * static_cast<double>(i) / sr);
        out[i] = static_cast<int16_t>(std::lrint(std::clamp(v, -1.0, 1.0) * 32767.0));
    }
    return out;
}

std::vector<float> make_harmonic_voice_f32(size_t count, double f0_hz, double amp, double sr = 48000.0) {
    std::vector<float> out(count);
    for (size_t i = 0; i < count; ++i) {
        const double t = static_cast<double>(i) / sr;
        const double v = amp * (0.60 * std::sin(2.0 * kPi * f0_hz * t) +
                                0.25 * std::sin(2.0 * kPi * 2.0 * f0_hz * t) +
                                0.10 * std::sin(2.0 * kPi * 3.0 * f0_hz * t) +
                                0.05 * std::sin(2.0 * kPi * 4.0 * f0_hz * t));
        out[i] = static_cast<float>(v);
    }
    return out;
}

// ---------------------------------------------------------------------------
// Suite 1: State Machine, HandleTable, Destroy, Auto-Stop Idempotency
// ---------------------------------------------------------------------------
void run_state_lifecycle() {
    auto tmp = make_temp_dir("lifecycle");
    const auto user_pcm = tmp / "user.pcm";

    auto mock_uptr = std::make_unique<miswolf::MockAudioBackend>();
    auto* mock = mock_uptr.get();
    const uint64_t h1 = miswolf::HandleTable::global().create(48000, std::move(mock_uptr));
    REQUIRE(h1 > 0u);
    auto sess = miswolf::HandleTable::global().get(h1);
    REQUIRE(sess != nullptr);
    REQUIRE(sess->session_state() == miswolf::SessionState::Idle);
    REQUIRE(sess->active_mode() == miswolf::ActiveMode::None);

    // Invalid argument checks
    REQUIRE(sess->apply_calibration(-130.0f, 0) == miswolf::MW_ERR_INVALID_ARG);
    REQUIRE(sess->apply_calibration(-60.0f, 99999) == miswolf::MW_ERR_INVALID_ARG);
    REQUIRE(sess->apply_calibration(-65.0f, 240) == miswolf::MW_OK);

    // Stopping while Idle with no cached auto-stop stats returns MW_ERR_INVALID_STATE
    int64_t counts[4]{};
    float ratios[6]{};
    REQUIRE(sess->stop_and_finalize(counts, ratios) == miswolf::MW_ERR_INVALID_STATE);

    // Open failure rollback: returns error and stays Idle
    mock->set_fail_open_status(miswolf::MW_ERR_AUDIO_OPEN_FAILED);
    REQUIRE(sess->start_solo(user_pcm.string()) == miswolf::MW_ERR_AUDIO_OPEN_FAILED);
    REQUIRE(sess->session_state() == miswolf::SessionState::Idle);
    mock->set_fail_open_status(miswolf::MW_OK);

    // Start solo -> Running
    REQUIRE(sess->start_solo(user_pcm.string()) == miswolf::MW_OK);
    REQUIRE(sess->session_state() == miswolf::SessionState::Running);
    REQUIRE(sess->active_mode() == miswolf::ActiveMode::SingSolo);

    // Double start while Running -> MW_ERR_INVALID_STATE
    REQUIRE(sess->start_solo(user_pcm.string()) == miswolf::MW_ERR_INVALID_STATE);

    // Pump some audio
    const auto tone = make_sine_i16(4800, 220.0, 0.4);
    for (size_t off = 0; off < tone.size(); off += 192) {
        const int32_t n = static_cast<int32_t>(std::min<size_t>(192, tone.size() - off));
        REQUIRE(mock->pump_duplex(tone.data() + off, nullptr, n) == miswolf::MW_OK);
    }

    // Inject backend disconnect -> triggers auto-stop + event queue push
    mock->inject_error(miswolf::MW_ERR_AUDIO_DISCONNECTED);

    int32_t ev = 0;
    bool got_event = false;
    for (int i = 0; i < 200; ++i) {
        if (sess->poll_engine_event(&ev) == 1) {
            got_event = true;
            break;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(5));
    }
    REQUIRE(got_event);
    REQUIRE(ev == miswolf::MW_ERR_AUDIO_DISCONNECTED);
    REQUIRE(sess->session_state() == miswolf::SessionState::Idle);

    // Auto-stop idempotency: first stop_and_finalize returns MW_OK with cached stats
    REQUIRE(sess->stop_and_finalize(counts, ratios) == miswolf::MW_OK);
    REQUIRE(counts[0] >= 4000);
    // Second stop_and_finalize returns MW_ERR_INVALID_STATE
    REQUIRE(sess->stop_and_finalize(counts, ratios) == miswolf::MW_ERR_INVALID_STATE);

    // Generational handle destroy & non-reuse
    sess.reset();
    miswolf::HandleTable::global().destroy(h1);
    REQUIRE(miswolf::HandleTable::global().get(h1) == nullptr);

    const uint64_t h2 = miswolf::HandleTable::global().create(48000, std::make_unique<miswolf::MockAudioBackend>());
    REQUIRE(h2 > h1);
    miswolf::HandleTable::global().destroy(h2);

    std::filesystem::remove_all(tmp);
    std::cout << "PASS: test_ae_state_lifecycle\n";
}

// ---------------------------------------------------------------------------
// Suite 2: SPSC Overrun, Zero-Silence Auto-Stop, Tier-0 Guards, TripleBuffer
// ---------------------------------------------------------------------------
void run_spsc_and_guards() {
    // 1. AudioSpscRingBuffer overrun drop record
    miswolf::AudioSpscRingBuffer ring;
    std::vector<int16_t> big(70000, 1234);
    const size_t pushed = ring.push_samples(big.data(), big.size());
    REQUIRE(pushed == miswolf::kAudioSpscSampleCapacity);
    REQUIRE(ring.total_dropped_samples() == 70000u - miswolf::kAudioSpscSampleCapacity);
    miswolf::XrunDropRecord drop{};
    REQUIRE(ring.pop_drop(&drop));
    REQUIRE(drop.dropped_samples == 70000u - miswolf::kAudioSpscSampleCapacity);

    // 2. Tier0AudioGuard: raw clip, voiced clip, AGC, HPF, zero-silence
    miswolf::Tier0AudioGuard guard;
    std::vector<int16_t> clipped_raw(480, 32600);
    guard.observe_raw_samples(clipped_raw.data(), clipped_raw.size());

    // Synthetic AGC pattern: 220 voiced frames with nearly constant RMS (-18 dBFS, SD < 1.5 dB)
    // interspersed with 2 pauses whose noise floors differ by 10 dB (-70 dBFS vs -55 dBFS).
    miswolf::FrameFrontendOutput fe{};
    for (int p = 0; p < 2; ++p) {
        fe.flags = miswolf::FLAG_VOICED | miswolf::FLAG_CLIPPED;
        fe.channels[miswolf::MW_CH_RMS_DBFS] = -18.0f;
        fe.best_f0_hz = 140.0f;  // < 200 Hz for HPF test
        fe.band_energy_80_250 = 1e-4f;
        fe.band_energy_250_1000 = 1.0f;  // -40 dB ratio -> triggers HPF
        for (int i = 0; i < 110; ++i) {
            guard.observe_frame(fe, nullptr, 480);
        }
        fe.flags = 0;
        fe.channels[miswolf::MW_CH_RMS_DBFS] = (p == 0) ? -70.0f : -55.0f;
        for (int i = 0; i < 10; ++i) {
            guard.observe_frame(fe, nullptr, 480);
        }
    }
    REQUIRE(guard.raw_clip_ratio() > 0.0f);
    REQUIRE(guard.clip_ratio_voiced() > 0.99f);
    REQUIRE(guard.agc_suspected());
    REQUIRE(guard.hpf_suspected());
    REQUIRE(!guard.is_mic_silent());

    // 500ms zero-silence detection
    std::vector<int16_t> zeros(24000, 0);
    guard.observe_raw_samples(zeros.data(), zeros.size());
    REQUIRE(guard.is_mic_silent());
    REQUIRE(guard.silent_error_code() == miswolf::MW_ERR_AUDIO_ZERO_SILENCE);

    // 3. End-to-end Zero-Silence auto-stop through AudioEngineSession
    auto tmp = make_temp_dir("zerosil");
    auto mock_uptr = std::make_unique<miswolf::MockAudioBackend>();
    auto* mock = mock_uptr.get();
    const uint64_t h = miswolf::HandleTable::global().create(48000, std::move(mock_uptr));
    auto sess = miswolf::HandleTable::global().get(h);
    REQUIRE(sess->start_solo((tmp / "sil.pcm").string()) == miswolf::MW_OK);

    std::vector<int16_t> zburst(480, 0);
    for (int i = 0; i < 60; ++i) {
        if (mock->is_running()) {
            mock->pump_duplex(zburst.data(), nullptr, 480);
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    int32_t ev = 0;
    bool got_zero_ev = false;
    for (int i = 0; i < 300; ++i) {
        if (sess->poll_engine_event(&ev) == 1) {
            got_zero_ev = true;
            break;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(5));
    }
    REQUIRE(got_zero_ev);
    REQUIRE(ev == miswolf::MW_ERR_AUDIO_ZERO_SILENCE);
    sess.reset();
    miswolf::HandleTable::global().destroy(h);
    std::filesystem::remove_all(tmp);

    // 4. RealtimeTripleBuffer TSan concurrency test
    miswolf::RealtimeTripleBuffer tb;
    std::atomic<bool> done{false};
    std::thread writer([&]() {
        for (int64_t seq = 1; seq <= 2000; ++seq) {
            miswolf::RealtimeFrameSnapshot snap{};
            snap.dsp_frame_seq = seq;
            snap.media_frame_pos = seq * 480;
            snap.current_f0_midi = 60.0f;
            tb.write(snap);
        }
        done.store(true, std::memory_order_release);
    });
    int64_t last_seq = 0;
    miswolf::RealtimeFrameSnapshot rsnap{};
    while (true) {
        const bool is_done = done.load(std::memory_order_acquire);
        if (tb.read(&rsnap)) {
            REQUIRE(rsnap.dsp_frame_seq >= last_seq);
            REQUIRE(rsnap.media_frame_pos == rsnap.dsp_frame_seq * 480);
            last_seq = rsnap.dsp_frame_seq;
        } else if (is_done) {
            break;
        }
    }
    writer.join();
    REQUIRE(last_seq > 0);

    std::cout << "PASS: test_ae_spsc_and_guards\n";
}

// ---------------------------------------------------------------------------
// Suite 3: 3-Track Double-Buffer PlaybackMixer, Seek, RMS Match, lrSplit, Limiter
// ---------------------------------------------------------------------------
void run_playback_mixer() {
    miswolf::PlaybackMixer mixer;
    REQUIRE(miswolf::PlaybackMixer::kResidentBufferBytes == 786432u);

    // Ref = 440 Hz @ 0.4 amp, User = 660 Hz @ 0.1 amp (4x quieter -> RMS match should boost ~4x), Inst = 0
    const size_t total = 96000u;  // 2 seconds
    auto ref_pcm = make_sine_i16(total, 440.0, 0.40);
    auto user_pcm = make_sine_i16(total, 660.0, 0.10);
    std::vector<int16_t> inst_pcm(total, 0);

    REQUIRE(mixer.open_track_memory(miswolf::PlaybackMixer::kRef, ref_pcm) == miswolf::MW_OK);
    REQUIRE(mixer.open_track_memory(miswolf::PlaybackMixer::kUser, user_pcm) == miswolf::MW_OK);
    REQUIRE(mixer.open_track_memory(miswolf::PlaybackMixer::kInst, inst_pcm) == miswolf::MW_OK);
    mixer.set_track_gains(1.0f, 1.0f, 0.0f);
    mixer.set_rms_match_enabled(true);
    mixer.set_lr_split(true);
    mixer.request_seek(0);
    mixer.service_io();

    std::vector<int16_t> out_lr(480 * 2);
    // Render 1.0 second (100 hops of 480 frames), pumping service_io every few hops
    for (int hop = 0; hop < 100; ++hop) {
        if (hop % 10 == 0) {
            mixer.service_io();
        }
        mixer.render_stereo_i16(out_lr.data(), 480);
    }

    // RMS match gain should have converged significantly upward toward ~4.0 (clamped <= 4.0)
    const float mg = mixer.current_match_gain();
    REQUIRE(mg > 2.0f && mg <= 4.01f);
    REQUIRE(mixer.media_frame_pos() == 48000u);

    // Verify lrSplit: L has Ref (440 Hz) and R has User (660 Hz); check L != R
    int64_t diff_energy = 0;
    for (int i = 0; i < 480; ++i) {
        const int32_t d = static_cast<int32_t>(out_lr[2 * i]) - static_cast<int32_t>(out_lr[2 * i + 1]);
        diff_energy += static_cast<int64_t>(d) * d;
    }
    REQUIRE(diff_energy > 1000000);

    // Seek coalescing + equal-power crossfade + soft limiter ceiling check
    mixer.request_seek(10000);
    mixer.request_seek(20000);
    mixer.service_io();
    mixer.render_stereo_i16(out_lr.data(), 480);
    REQUIRE(mixer.applied_seek_epoch() == mixer.current_seek_epoch());
    REQUIRE(mixer.media_frame_pos() == 20480u);

    // Soft-knee limiter ceiling check with hot full-scale inputs
    std::vector<int16_t> hot(16384, 32000);
    mixer.close_all();
    REQUIRE(mixer.open_track_memory(miswolf::PlaybackMixer::kRef, hot) == miswolf::MW_OK);
    REQUIRE(mixer.open_track_memory(miswolf::PlaybackMixer::kUser, hot) == miswolf::MW_OK);
    REQUIRE(mixer.open_track_memory(miswolf::PlaybackMixer::kInst, hot) == miswolf::MW_OK);
    mixer.set_track_gains(1.0f, 1.0f, 1.0f);
    mixer.set_rms_match_enabled(false);
    mixer.set_lr_split(false);
    mixer.request_seek(0);
    mixer.service_io();
    mixer.render_stereo_i16(out_lr.data(), 480);
    int16_t peak = 0;
    for (int16_t v : out_lr) {
        peak = std::max<int16_t>(peak, static_cast<int16_t>(std::abs(static_cast<int>(v))));
    }
    // -1 dBFS = 0.89125 * 32767 ~= 29204
    REQUIRE(peak <= 29250);

    // Exact kInitialPrimeSamples (8192) track reaches EOF cleanly with 0 underruns
    mixer.close_all();
    auto exact8192 = make_sine_i16(miswolf::PlaybackMixer::kInitialPrimeSamples, 440.0, 0.25);
    REQUIRE(mixer.open_track_memory(miswolf::PlaybackMixer::kRef, exact8192) == miswolf::MW_OK);
    mixer.set_track_gains(1.0f, 0.0f, 0.0f);
    mixer.set_rms_match_enabled(false);
    mixer.request_seek(0);
    mixer.service_io();
    for (int hop = 0; hop < 20; ++hop) {
        mixer.render_stereo_i16(out_lr.data(), 480);
    }
    REQUIRE(mixer.is_eof());
    REQUIRE(mixer.underrun_count() == 0u);

    std::cout << "PASS: test_ae_playback_mixer\n";
}

// ---------------------------------------------------------------------------
// Suite 4: Phase 1-4 Calibration & MetronomeSynth
// ---------------------------------------------------------------------------
void run_calibration_and_metronome() {
    // Phase 1: Noise floor at ~-60 dBFS (amp = 0.001 * sqrt(2))
    std::vector<float> quiet(miswolf::kCalibrationNoiseFloorSamples, 0.0f);
    for (size_t i = 0; i < quiet.size(); ++i) {
        quiet[i] = static_cast<float>(0.0014142 * std::sin(2.0 * kPi * 1000.0 * static_cast<double>(i) / 48000.0));
    }
    miswolf::CalibrationMetrics m1{};
    REQUIRE(miswolf::analyze_phase1_noise_floor(quiet.data(), quiet.size(), &m1) == miswolf::MW_OK);
    REQUIRE(m1.noise_floor_dbfs > -62.0f && m1.noise_floor_dbfs < -58.0f);
    REQUIRE(m1.floor_clamp_ratio == 0.0f);

    // Phase 1: Pure silence clamps to -120 dBFS with clamp ratio 1.0 (DD-3 §6.1)
    std::vector<float> dead_sil(miswolf::kCalibrationNoiseFloorSamples, 0.0f);
    REQUIRE(miswolf::analyze_phase1_noise_floor(dead_sil.data(), dead_sil.size(), &m1) == miswolf::MW_OK);
    REQUIRE(std::fabs(m1.noise_floor_dbfs - (-120.0f)) < 0.1f);
    REQUIRE(m1.floor_clamp_ratio > 0.99f);

    // Phase 3: < 500ms voiced returns MW_ERR_CALIBRATION_LOW_SNR with zeroed pitch metrics
    miswolf::CalibrationMetrics m3_short{};
    REQUIRE(miswolf::analyze_phase34_voice_baseline(
                dead_sil.data(), dead_sil.size(), miswolf::CalibrationPhase::CHEST_BASELINE, -75.0f, &m3_short) ==
            miswolf::MW_ERR_CALIBRATION_LOW_SNR);
    REQUIRE(m3_short.voiced_duration_ms == 0.0f);
    REQUIRE(m3_short.f0_median_midi == 0.0f);

    // Phase 2: GCC-PHAT latency loopback with exact lag = 1200 samples
    std::vector<float> chirp(miswolf::kCalibrationChirpSamples, 0.0f);
    REQUIRE(miswolf::generate_phase2_chirp(chirp.data(), chirp.size()) == miswolf::MW_OK);
    constexpr size_t kTrueLag = 1200u;
    std::vector<float> recorded(miswolf::kCalibrationLoopbackWindowSamples, 0.0f);
    for (size_t i = 0; i < chirp.size(); ++i) {
        recorded[kTrueLag + i] = chirp[i] * 0.5f;
    }
    miswolf::CalibrationMetrics m2{};
    float snr_db = 0.0f;
    REQUIRE(miswolf::analyze_phase2_latency_gcc_phat(
                chirp.data(), chirp.size(), recorded.data(), recorded.size(), &m2, &snr_db) ==
            miswolf::MW_OK);
    REQUIRE(snr_db >= 12.0f);
    REQUIRE(std::fabs(m2.latency_offset_samples_f32 - static_cast<float>(kTrueLag)) <= 2.0f);

    // Phase 2: Low SNR (silence) -> MW_ERR_CALIBRATION_LOW_SNR
    std::vector<float> rec_sil(miswolf::kCalibrationLoopbackWindowSamples, 0.0f);
    REQUIRE(miswolf::analyze_phase2_latency_gcc_phat(
                chirp.data(), chirp.size(), rec_sil.data(), rec_sil.size(), &m2) ==
            miswolf::MW_ERR_CALIBRATION_LOW_SNR);

    // Phase 3 (Chest) & Phase 4 (Falsetto) voice baseline
    auto chest_sig = make_harmonic_voice_f32(miswolf::kCalibrationBaselineSamples, 220.0, 0.30);
    miswolf::CalibrationMetrics m3{};
    REQUIRE(miswolf::analyze_phase34_voice_baseline(
                chest_sig.data(), chest_sig.size(), miswolf::CalibrationPhase::CHEST_BASELINE, -75.0f, &m3) ==
            miswolf::MW_OK);
    REQUIRE(m3.voiced_duration_ms >= 500.0f);
    REQUIRE(std::fabs(m3.f0_median_midi - 57.0f) < 1.0f);  // A3 = MIDI 57

    auto falsetto_sig = make_harmonic_voice_f32(miswolf::kCalibrationBaselineSamples, 440.0, 0.25);
    miswolf::CalibrationMetrics m4{};
    REQUIRE(miswolf::analyze_phase34_voice_baseline(
                falsetto_sig.data(), falsetto_sig.size(), miswolf::CalibrationPhase::FALSETTO_BASELINE, -75.0f, &m4) ==
            miswolf::MW_OK);
    REQUIRE(m4.voiced_duration_ms >= 500.0f);
    REQUIRE(std::fabs(m4.f0_median_midi - 69.0f) < 1.0f);  // A4 = MIDI 69
    REQUIRE(m4.h1_h2_median_db == 0.0f);

    // MetronomeSynth validation & click generation
    miswolf::MetronomeSynth metro;
    REQUIRE(metro.configure(30.0f) == miswolf::MW_ERR_INVALID_ARG);
    REQUIRE(metro.configure(250.0f) == miswolf::MW_ERR_INVALID_ARG);
    REQUIRE(metro.configure(120.0f, 48000) == miswolf::MW_OK);
    std::vector<int16_t> buf(576 * 2, 0);
    metro.render_add_stereo_i16(buf.data(), 576);
    int16_t click_peak = 0;
    for (int16_t s : buf) {
        click_peak = std::max<int16_t>(click_peak, static_cast<int16_t>(std::abs(static_cast<int>(s))));
    }
    REQUIRE(click_peak > 3000);

    std::cout << "PASS: test_ae_calibration_and_metronome\n";
}

// ---------------------------------------------------------------------------
// Suite 5: Offline Jobs, Lost-Cancel Tombstone, PendingTakeAccumulator Move-Out
// ---------------------------------------------------------------------------
void run_offline_jobs_and_take() {
    auto tmp = make_temp_dir("offline");

    // 1. Lost-Cancel tombstone: cancel before begin -> MW_ERR_CANCELLED
    constexpr uint64_t kCancelJobId = 9001u;
    miswolf::JobRegistry::global().cancel_job(kCancelJobId);
    const auto vocal_i16_path = tmp / "vocal_48k.pcm";
    const auto out_bin_path = tmp / "ref_features.bin";
    auto voice_f32 = make_harmonic_voice_f32(48000u, 220.0, 0.30);
    std::vector<int16_t> voice_i16(voice_f32.size());
    for (size_t i = 0; i < voice_f32.size(); ++i) {
        voice_i16[i] = static_cast<int16_t>(std::lrint(voice_f32[i] * 32767.0f));
    }
    write_i16_file(vocal_i16_path, voice_i16);

    REQUIRE(miswolf::build_ref_features_bin(
                kCancelJobId, vocal_i16_path.string(), 1, miswolf::MW_SOURCE_HTDEMUCS_VOCALS,
                out_bin_path.string()) == miswolf::MW_ERR_CANCELLED);

    // 2. build_ref_features_bin success + CRC32 verification via parse_ref_features_v2
    constexpr uint64_t kBuildJobId = 9002u;
    REQUIRE(miswolf::build_ref_features_bin(
                kBuildJobId, vocal_i16_path.string(), 1, miswolf::MW_SOURCE_HTDEMUCS_VOCALS,
                out_bin_path.string()) == miswolf::MW_OK);
    REQUIRE(miswolf::JobRegistry::global().get_progress(kBuildJobId) == 100);

    std::vector<uint8_t> bin_bytes;
    {
        int fd = ::open(out_bin_path.c_str(), O_RDONLY | O_CLOEXEC);
        REQUIRE(fd >= 0);
        struct stat st{};
        REQUIRE(::fstat(fd, &st) == 0 && st.st_size > 0);
        bin_bytes.resize(static_cast<size_t>(st.st_size));
        REQUIRE(::read(fd, bin_bytes.data(), bin_bytes.size()) == st.st_size);
        ::close(fd);
    }
    miswolf::ExtractedFeaturesNative parsed{};
    REQUIRE(miswolf::parse_ref_features_v2(
                bin_bytes.data(), bin_bytes.size(), miswolf::kSourceMaskRef, true, &parsed) ==
            miswolf::MW_OK);
    REQUIRE(parsed.frame_count > 50u);

    // 3. finalize_separated_stems (44.1kHz stereo F32 -> 48kHz ref_vocal.pcm + inst.pcm)
    const size_t n44 = 22050u;  // 0.5s @ 44.1kHz
    std::vector<float> stereo_vocal(n44 * 2u);
    std::vector<float> stereo_orig(n44 * 2u);
    for (size_t i = 0; i < n44; ++i) {
        const float v = static_cast<float>(0.25 * std::sin(2.0 * kPi * 330.0 * static_cast<double>(i) / 44100.0));
        const float inst = static_cast<float>(0.20 * std::sin(2.0 * kPi * 110.0 * static_cast<double>(i) / 44100.0));
        stereo_vocal[2 * i] = v;
        stereo_vocal[2 * i + 1] = v;
        stereo_orig[2 * i] = v + inst;
        stereo_orig[2 * i + 1] = v + inst;
    }
    const auto vocals_44k = tmp / "vocals_44k.f32";
    const auto orig_44k = tmp / "orig_44k.f32";
    write_f32_file(vocals_44k, stereo_vocal);
    write_f32_file(orig_44k, stereo_orig);
    int64_t total_48k = 0;
    REQUIRE(miswolf::finalize_separated_stems(
                9003u, orig_44k.string(), vocals_44k.string(), "",
                miswolf::MW_SOURCE_UMXHQ_VOCALS, 0.95, tmp.string(), &total_48k) == miswolf::MW_OK);
    REQUIRE(total_48k >= 23900 && total_48k <= 24100);
    REQUIRE(std::filesystem::exists(tmp / "ref_vocal.pcm"));
    REQUIRE(std::filesystem::exists(tmp / "inst.pcm"));

    // 3b. finalize_separated_stems rejects both accompaniment paths empty
    int64_t empty_48k = 0;
    REQUIRE(miswolf::finalize_separated_stems(
                9031u, "", vocals_44k.string(), "",
                miswolf::MW_SOURCE_UMXHQ_VOCALS, 0.95, tmp.string(), &empty_48k) == miswolf::MW_ERR_INVALID_ARG);

    // 3c. finalize_separated_stems with corr_lr < -0.25 (dominant channel pre-scan + lseek)
    const size_t n44_long = 110250u;  // 2.5s @ 44.1kHz -> ~120,000 samples @ 48kHz (3 chunks)
    std::vector<float> stereo_vocal_long(n44_long * 2u);
    std::vector<float> stereo_orig_long(n44_long * 2u);
    for (size_t i = 0; i < n44_long; ++i) {
        const float v = static_cast<float>(0.30 * std::sin(2.0 * kPi * 330.0 * static_cast<double>(i) / 44100.0));
        const float inst = static_cast<float>(0.22 * std::sin(2.0 * kPi * 110.0 * static_cast<double>(i) / 44100.0));
        stereo_vocal_long[2 * i] = v;
        stereo_vocal_long[2 * i + 1] = -0.5f * v;  // inverted weaker R
        stereo_orig_long[2 * i] = v + inst;
        stereo_orig_long[2 * i + 1] = -0.5f * (v + inst);
    }
    const auto vocals_long_path = tmp / "vocals_long_44k.f32";
    const auto orig_long_path = tmp / "orig_long_44k.f32";
    write_f32_file(vocals_long_path, stereo_vocal_long);
    write_f32_file(orig_long_path, stereo_orig_long);
    const auto out_long_dir = tmp / "out_long";
    std::filesystem::create_directories(out_long_dir);
    int64_t total_long_48k = 0;
    REQUIRE(miswolf::finalize_separated_stems(
                9032u, orig_long_path.string(), vocals_long_path.string(), "",
                miswolf::MW_SOURCE_UMXHQ_VOCALS, -0.80, out_long_dir.string(), &total_long_48k) == miswolf::MW_OK);
    REQUIRE(total_long_48k >= 119800 && total_long_48k <= 120200);
    REQUIRE(std::filesystem::file_size(out_long_dir / "ref_vocal.pcm") == static_cast<uintmax_t>(total_long_48k) * sizeof(int16_t));
    REQUIRE(std::filesystem::file_size(out_long_dir / "inst.pcm") == static_cast<uintmax_t>(total_long_48k) * sizeof(int16_t));

    // 3d. VocalSubtractor stateful streaming parity vs process_full over 2.5s (multi-chunk OLA + EMA)
    {
        const size_t n48 = 120000u;
        std::vector<float> mix48(n48);
        std::vector<float> voc48(n48);
        for (size_t i = 0; i < n48; ++i) {
            const float v = static_cast<float>(0.28 * std::sin(2.0 * kPi * 440.0 * static_cast<double>(i) / 48000.0));
            const float b = static_cast<float>(0.20 * std::sin(2.0 * kPi * 130.0 * static_cast<double>(i) / 48000.0));
            voc48[i] = v;
            mix48[i] = v + b;
        }
        miswolf::VocalSubtractor ref_sub;
        std::vector<float> ref_out;
        ref_sub.process_full(mix48.data(), voc48.data(), n48, ref_out);

        miswolf::VocalSubtractor stream_sub;
        std::vector<float> stream_out;
        stream_out.reserve(n48);
        stream_sub.begin_stream();
        auto collect = [&](const float* data, size_t len) -> bool {
            stream_out.insert(stream_out.end(), data, data + len);
            return true;
        };
        const size_t step = 7777u;  // intentionally non-aligned chunk size
        for (size_t pos = 0; pos < n48; pos += step) {
            const size_t take = std::min(step, n48 - pos);
            REQUIRE(stream_sub.push_stream(mix48.data() + pos, voc48.data() + pos, take, collect));
        }
        REQUIRE(stream_sub.finish_stream(collect));
        REQUIRE(stream_out.size() == ref_out.size());
        for (size_t i = 0; i < n48; ++i) {
            REQUIRE(stream_out[i] == ref_out[i]);
        }
    }

    // 4. SingSolo -> PendingTakeAccumulator move-out fast path + offline fallback
    auto mock_uptr = std::make_unique<miswolf::MockAudioBackend>();
    auto* mock = mock_uptr.get();
    const uint64_t h = miswolf::HandleTable::global().create(48000, std::move(mock_uptr));
    auto sess = miswolf::HandleTable::global().get(h);
    const auto take_pcm = tmp / "take_user.pcm";
    REQUIRE(sess->start_solo(take_pcm.string()) == miswolf::MW_OK);
    for (size_t off = 0; off < voice_i16.size(); off += 480) {
        const int32_t n = static_cast<int32_t>(std::min<size_t>(480, voice_i16.size() - off));
        REQUIRE(mock->pump_duplex(voice_i16.data() + off, nullptr, n) == miswolf::MW_OK);
    }
    std::this_thread::sleep_for(std::chrono::milliseconds(40));
    int64_t counts[4]{};
    float ratios[6]{};
    REQUIRE(sess->stop_and_finalize(counts, ratios) == miswolf::MW_OK);
    REQUIRE(counts[0] == static_cast<int64_t>(voice_i16.size()));

    // Fast path (consumes frozen PendingTakeAccumulator)
    std::vector<uint8_t> direct_buf(256u * 1024u, 0u);
    int32_t written_fast = 0;
    REQUIRE(sess->extract_user_take_features(
                9004u, take_pcm.string(), -75.0f, false,
                direct_buf.data(), direct_buf.size(), &written_fast) == miswolf::MW_OK);
    REQUIRE(written_fast > 0);
    miswolf::ExtractedFeaturesNative fast_feat{};
    REQUIRE(miswolf::parse_ref_features_v2(
                direct_buf.data(), static_cast<size_t>(written_fast),
                miswolf::kSourceMaskUser, false, &fast_feat) == miswolf::MW_OK);
    REQUIRE(fast_feat.frame_count > 50u);

    // Offline fallback (PendingTakeAccumulator already moved out -> reads user.pcm)
    int32_t written_off = 0;
    REQUIRE(sess->extract_user_take_features(
                9005u, take_pcm.string(), -75.0f, false,
                direct_buf.data(), direct_buf.size(), &written_off) == miswolf::MW_OK);
    REQUIRE(written_off == written_fast);

    // 5. Negative latency offset zero-padding in Karaoke mode (DD-3 §6.2)
    constexpr int64_t kNegPad = 960;
    REQUIRE(sess->apply_calibration(-60.0f, -kNegPad) == miswolf::MW_OK);
    const auto neg_pcm = tmp / "take_user_neg.pcm";
    REQUIRE(sess->start_karaoke(
                (tmp / "inst.pcm").string(),
                (tmp / "ref_vocal.pcm").string(),
                neg_pcm.string(),
                0) == miswolf::MW_OK);
    std::vector<int16_t> tone_i16(4800u, 8000);
    std::vector<int16_t> out_stereo(480u * 2u, 0);
    for (size_t off = 0; off < tone_i16.size(); off += 480u) {
        REQUIRE(mock->pump_duplex(tone_i16.data() + off, out_stereo.data(), 480) == miswolf::MW_OK);
    }
    std::this_thread::sleep_for(std::chrono::milliseconds(40));
    int64_t neg_counts[4]{};
    float neg_ratios[6]{};
    REQUIRE(sess->stop_and_finalize(neg_counts, neg_ratios) == miswolf::MW_OK);
    REQUIRE(neg_counts[0] == static_cast<int64_t>(tone_i16.size()) + kNegPad);
    {
        std::vector<int16_t> dumped(static_cast<size_t>(neg_counts[0]), -1);
        int fd = ::open(neg_pcm.c_str(), O_RDONLY);
        REQUIRE(fd >= 0);
        const ssize_t nbytes = ::read(fd, dumped.data(), dumped.size() * sizeof(int16_t));
        ::close(fd);
        REQUIRE(nbytes == static_cast<ssize_t>(dumped.size() * sizeof(int16_t)));
        for (size_t i = 0; i < static_cast<size_t>(kNegPad); ++i) {
            REQUIRE(dumped[i] == 0);
        }
        REQUIRE(dumped[static_cast<size_t>(kNegPad)] > 1000);
    }

    sess.reset();
    miswolf::HandleTable::global().destroy(h);
    std::filesystem::remove_all(tmp);

    std::cout << "PASS: test_ae_offline_jobs_and_take\n";
}

}  // namespace

int main(int argc, char** argv) {
    const std::string suite = (argc >= 2) ? argv[1] : "all";
    if (suite == "state_lifecycle" || suite == "all") {
        run_state_lifecycle();
    }
    if (suite == "spsc_and_guards" || suite == "all") {
        run_spsc_and_guards();
    }
    if (suite == "playback_mixer" || suite == "all") {
        run_playback_mixer();
    }
    if (suite == "calibration_and_metronome" || suite == "all") {
        run_calibration_and_metronome();
    }
    if (suite == "offline_jobs_and_take" || suite == "all") {
        run_offline_jobs_and_take();
    }
    return 0;
}
