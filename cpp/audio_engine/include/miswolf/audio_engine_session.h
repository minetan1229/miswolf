#ifndef MISWOLF_AUDIO_ENGINE_SESSION_H
#define MISWOLF_AUDIO_ENGINE_SESSION_H

#include <array>
#include <atomic>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <utility>
#include <vector>

#include "miswolf/audio_backend.h"
#include "miswolf/calibration_and_guards.h"
#include "miswolf/contracts_v2.h"
#include "miswolf/feature_extractor.h"
#include "miswolf/frame_frontend.h"
#include "miswolf/playback_mixer.h"
#include "miswolf/polyphase_resampler.h"
#include "miswolf/spsc_ring_buffer.h"

namespace miswolf {

// 2-layer state machine (DD-3 §2).
enum class SessionState : uint8_t {
    Idle = 0,
    Prepared,
    Running,
    Stopping,
    Error,
};

enum class ActiveMode : uint8_t {
    None = 0,
    SingSolo,
    SingKaraoke,
    Calibration,
    MetronomePreview,
    Compare,
};

// Zero-alloc snapshot transferred via C++17 / TSan-clean 3-slot triple buffer (DD-3 §7).
struct alignas(64) RealtimeFrameSnapshot {
    int64_t media_frame_pos = 0;
    int64_t dsp_frame_seq = 0;
    float current_f0_midi = 0.0f;
    float smoothed_f0_midi = 0.0f;
    float pitch_confidence = 0.0f;
    float voiced_flag = 0.0f;
    float rms_dbfs = -120.0f;
    float clipping_flag = 0.0f;
    float discontinuity_flag = 0.0f;
};

class RealtimeTripleBuffer {
public:
    RealtimeTripleBuffer() noexcept = default;

    void reset() noexcept {
        back_idx_ = 0;
        front_idx_ = 1;
        shared_idx_.store(2, std::memory_order_relaxed);
    }

    // Single writer (DspWorkerThread). Zero alloc, lock-free.
    void write(const RealtimeFrameSnapshot& snap) noexcept {
        slots_[back_idx_] = snap;
        const uint8_t prev = shared_idx_.exchange(
            static_cast<uint8_t>(back_idx_ | kDirtyBit),
            std::memory_order_acq_rel);
        back_idx_ = static_cast<uint8_t>(prev & kIdxMask);
    }

    // Single reader (UI draw phase via nativePollRealtimeFrame). Zero alloc, lock-free.
    bool read(RealtimeFrameSnapshot* out) noexcept {
        if (out == nullptr) {
            return false;
        }
        const uint8_t cur = shared_idx_.load(std::memory_order_relaxed);
        if ((cur & kDirtyBit) == 0u) {
            return false;
        }
        const uint8_t prev = shared_idx_.exchange(front_idx_, std::memory_order_acq_rel);
        front_idx_ = static_cast<uint8_t>(prev & kIdxMask);
        *out = slots_[front_idx_];
        return true;
    }

private:
    static constexpr uint8_t kDirtyBit = 0x80u;
    static constexpr uint8_t kIdxMask = 0x03u;

    std::array<RealtimeFrameSnapshot, 3> slots_{};
    uint8_t back_idx_ = 0;
    uint8_t front_idx_ = 1;
    std::atomic<uint8_t> shared_idx_{2};
};

// Bounded non-RT event queue (16 slots) from ControlThread -> nativePollEngineEvent.
class EngineEventQueue {
public:
    static constexpr size_t kCapacity = 16u;

    void push(int32_t event_code) noexcept {
        std::lock_guard<std::mutex> lock(mu_);
        if (count_ == kCapacity) {
            head_ = (head_ + 1u) % kCapacity;
            --count_;
        }
        const size_t tail = (head_ + count_) % kCapacity;
        ring_[tail] = event_code;
        ++count_;
    }

    bool pop(int32_t* out_code) noexcept {
        if (out_code == nullptr) {
            return false;
        }
        std::lock_guard<std::mutex> lock(mu_);
        if (count_ == 0u) {
            return false;
        }
        *out_code = ring_[head_];
        head_ = (head_ + 1u) % kCapacity;
        --count_;
        return true;
    }

private:
    std::mutex mu_;
    std::array<int32_t, kCapacity> ring_{};
    size_t head_ = 0u;
    size_t count_ = 0u;
};

// Bounded job registry with Lost-Cancel tombstones (DD-1 §4.1).
class JobRegistry {
public:
    struct Lease {
        JobRegistry* registry = nullptr;
        uint64_t job_id = 0;
        std::shared_ptr<std::atomic<bool>> cancel_flag;
        std::shared_ptr<std::atomic<int32_t>> progress_pct;
        bool active = false;

        Lease() noexcept = default;
        Lease(const Lease&) = delete;
        Lease& operator=(const Lease&) = delete;
        Lease(Lease&& other) noexcept
            : registry(other.registry),
              job_id(other.job_id),
              cancel_flag(std::move(other.cancel_flag)),
              progress_pct(std::move(other.progress_pct)),
              active(other.active) {
            other.active = false;
        }
        Lease& operator=(Lease&& other) noexcept {
            if (this != &other) {
                finish(false);
                registry = other.registry;
                job_id = other.job_id;
                cancel_flag = std::move(other.cancel_flag);
                progress_pct = std::move(other.progress_pct);
                active = other.active;
                other.active = false;
            }
            return *this;
        }
        ~Lease() { finish(false); }

        void finish(bool completed_ok) noexcept {
            if (active && registry != nullptr) {
                registry->finish_job(job_id, completed_ok);
                active = false;
            }
        }
    };

    static JobRegistry& global() noexcept;

    MwStatus begin_job(uint64_t job_id, Lease* out_lease);
    void cancel_job(uint64_t job_id);
    int32_t get_progress(uint64_t job_id) const;

private:
    static constexpr size_t kMaxEntries = 256u;

    struct Entry {
        std::shared_ptr<std::atomic<bool>> cancel_flag;
        std::shared_ptr<std::atomic<int32_t>> progress_pct;
        bool tombstone = false;
        bool finished = false;
    };

    void finish_job(uint64_t job_id, bool completed_ok) noexcept;
    void evict_if_needed_locked();

    mutable std::mutex mu_;
    std::unordered_map<uint64_t, Entry> entries_;
    std::deque<uint64_t> order_;
};

// Safely movable frozen accumulator slot shared between stop_and_finalize and extract_user_take_features.
struct PendingTakeSlot {
    std::string user_pcm_path;
    std::unique_ptr<IncrementalTakeAccumulator> accumulator;
    uint32_t total_samples = 0;
    bool frozen = false;
};

// Offline jobs (DD-1 §4.3).
MwStatus build_ref_features_bin(uint64_t job_id,
                                const std::string& vocal_pcm_path,
                                int32_t sample_format,
                                int32_t source_type,
                                const std::string& out_bin_path);

MwStatus finalize_separated_stems(uint64_t job_id,
                                  const std::string& orig_44k_path,
                                  const std::string& vocals_44k_path,
                                  const std::string& no_vocals_44k_path,
                                  int32_t source_type,
                                  double corr_lr,
                                  const std::string& out_dir_path,
                                  int64_t* out_total_samples_48k);

MwStatus extract_user_take_features_offline(uint64_t job_id,
                                            const std::string& user_pcm_path,
                                            float noise_floor_dbfs,
                                            bool agc_suspected,
                                            uint8_t* out_direct_buf,
                                            size_t out_buf_cap,
                                            int32_t* out_written_bytes);

class AudioEngineSession : public std::enable_shared_from_this<AudioEngineSession>,
                           private IAudioInputCallback,
                           private IAudioOutputCallback {
public:
    static constexpr size_t kUserPcmSpscCapacity = 65536u;   // 128 KiB I16 mono
    static constexpr size_t kIoWriteBufferBytes = 65536u;    // 64 KiB write aggregation
    static constexpr int64_t kLatencyOffsetMin = -48000;
    static constexpr int64_t kLatencyOffsetMax = 48000;

    explicit AudioEngineSession(int32_t sample_rate_hint = kDefaultAudioSampleRateHz,
                                std::unique_ptr<IAudioBackend> backend = nullptr);

    // Must NOT implicitly join() threads. Always call shutdown() before destroying.
    ~AudioEngineSession() override;

    AudioEngineSession(const AudioEngineSession&) = delete;
    AudioEngineSession& operator=(const AudioEngineSession&) = delete;

    MwStatus init();

    // Idempotent, deadlock-free shutdown. Safe to call outside HandleTable lock.
    // Join order: ControlThread -> DspWorkerThread -> IoThread.
    void shutdown() noexcept;

    // Lifecycle & calibration
    MwStatus apply_calibration(float noise_floor_dbfs, int64_t latency_offset_samples);
    MwStatus run_calibration_phase(int32_t phase, float out_metrics[11]);
    MwStatus start_metronome_preview(float bpm);
    int32_t poll_engine_event(int32_t* out_event) noexcept;

    // Recording, playback, 3-track mixer
    MwStatus start_solo(const std::string& out_user_pcm_path);
    MwStatus start_karaoke(const std::string& inst_pcm_path,
                           const std::string& ref_vocal_pcm_path,
                           const std::string& out_user_pcm_path,
                           int64_t start_media_frame);
    MwStatus stop_and_finalize(int64_t out_counts[4], float out_ratios[6]);
    MwStatus start_compare(const std::string& inst_pcm_path,
                           const std::string& ref_vocal_pcm_path,
                           const std::string& user_pcm_path,
                           int64_t start_media_frame,
                           int64_t user_frame_offset = 0);
    MwStatus set_compare_mix(float ref_weight, float user_weight, float inst_weight, bool lr_split);
    MwStatus seek_media_frame(int64_t media_frame);

    // Zero-alloc lock-free snapshot poll for Sing Canvas draw phase.
    int32_t poll_realtime_frame(int64_t* out_longs, float* out_floats) noexcept;

    // Safely move out frozen PendingTakeAccumulator for nativeExtractUserTakeFeatures.
    bool take_pending_accumulator(const std::string& user_pcm_path,
                                  std::unique_ptr<IncrementalTakeAccumulator>* out_acc,
                                  uint32_t* out_total_samples);

    MwStatus extract_user_take_features(uint64_t job_id,
                                        const std::string& user_pcm_path,
                                        float noise_floor_dbfs,
                                        bool agc_suspected,
                                        uint8_t* out_direct_buf,
                                        size_t out_buf_cap,
                                        int32_t* out_written_bytes);

    SessionState session_state() const noexcept {
        return static_cast<SessionState>(session_state_.load(std::memory_order_acquire));
    }
    ActiveMode active_mode() const noexcept {
        return static_cast<ActiveMode>(active_mode_.load(std::memory_order_acquire));
    }
    IAudioBackend* backend_for_test() noexcept { return backend_.get(); }

private:
    class ErrorCallbackAdapter final : public IAudioErrorCallback {
    public:
        explicit ErrorCallbackAdapter(std::weak_ptr<AudioEngineSession> owner) noexcept
            : owner_(std::move(owner)) {}
        void on_audio_error(uint64_t stream_generation, int32_t error_code) noexcept override;

    private:
        std::weak_ptr<AudioEngineSession> owner_;
    };

    enum class CmdType : uint8_t {
        ApplyCalibration,
        RunCalibrationPhase,
        StartMetronomePreview,
        StartSolo,
        StartKaraoke,
        StopAndFinalize,
        StartCompare,
        SetCompareMix,
        SeekMediaFrame,
        InternalBackendError,
        InternalZeroSilence,
        InternalEof,
        Shutdown,
    };

    struct CommandResult {
        std::mutex mu;
        std::condition_variable cv;
        bool done = false;
        MwStatus status = MW_OK;
        std::array<int64_t, 4> counts{};
        std::array<float, 6> ratios{};
        std::array<float, 11> cal_metrics{};
    };

    struct Command {
        CmdType type = CmdType::Shutdown;
        std::string path_a;
        std::string path_b;
        std::string path_c;
        int64_t i64_a = 0;
        int64_t i64_b = 0;
        int32_t i32_a = 0;
        float f_a = 0.0f;
        float f_b = 0.0f;
        float f_c = 0.0f;
        bool b_a = false;
        std::shared_ptr<CommandResult> result;
    };

    // IAudioInputCallback / IAudioOutputCallback (RT thread, zero alloc)
    void on_audio_input(const int16_t* mono_pcm, int32_t num_frames) noexcept override;
    void on_audio_output(int16_t* stereo_lr, int32_t num_frames) noexcept override;
    void on_backend_error(uint64_t stream_generation, int32_t error_code) noexcept;

    MwStatus submit_sync(Command cmd, std::shared_ptr<CommandResult>* out_result = nullptr);
    void submit_async(Command cmd) noexcept;

    void control_thread_main();
    void dsp_worker_thread_main();
    void io_thread_main();

    MwStatus handle_command(const Command& cmd);
    MwStatus run_calibration_phase_on_control(int32_t phase, float out_metrics[11]);
    MwStatus stop_active_session_internal(int64_t out_counts[4], float out_ratios[6], bool is_auto_stop);
    void drain_input_spsc_to_dsp(bool final_drain);
    void process_48k_samples(const float* samples, size_t count, bool discontinuity);
    void emit_48k_samples(const float* ptr, size_t n, bool discontinuity);
    void flush_user_pcm_buffer_locked(bool do_fsync) noexcept;
    bool open_user_pcm_file(const std::string& path);
    void close_user_pcm_file(bool do_fsync) noexcept;

    const int32_t sample_rate_hint_;
    std::unique_ptr<IAudioBackend> backend_;

    std::atomic<uint8_t> session_state_{static_cast<uint8_t>(SessionState::Idle)};
    std::atomic<uint8_t> active_mode_{static_cast<uint8_t>(ActiveMode::None)};
    std::atomic<bool> shutdown_started_{false};
    std::atomic<bool> worker_stop_{false};
    std::atomic<bool> io_stop_{false};
    std::atomic<bool> dsp_active_{false};
    std::atomic<bool> record_to_disk_{false};
    std::atomic<bool> metronome_active_{false};
    std::atomic<bool> playback_active_{false};
    std::atomic<uint64_t> stream_generation_{0};
    std::atomic<bool> zero_silence_notified_{false};

    // Calibration parameters (ControlThread owned)
    float noise_floor_dbfs_ = -75.0f;
    int64_t latency_offset_samples_ = 0;
    int64_t start_media_frame_ = 0;
    int32_t input_sample_rate_ = kDefaultAudioSampleRateHz;
    int64_t preroll_skip_remaining_ = 0;
    int64_t preroll_pad_remaining_ = 0;

    // Auto-stop idempotency cache (DD-3 §2.2)
    bool has_pending_finalized_stats_ = false;
    MwStatus last_finalized_status_ = MW_OK;
    std::array<int64_t, 4> last_finalized_counts_{};
    std::array<float, 6> last_finalized_ratios_{};

    // Threads
    std::thread control_thread_;
    std::thread dsp_thread_;
    std::thread io_thread_;

    // ControlThread MPSC queue
    std::mutex cmd_mu_;
    std::condition_variable cmd_cv_;
    std::deque<Command> cmd_queue_;
    bool accepting_commands_ = true;

    // DSP wakeup synchronization
    std::mutex dsp_mu_;
    std::condition_variable dsp_cv_;
    std::atomic<bool> dsp_drain_done_{true};

    // RT <-> DspWorkerThread <-> IoThread buffers
    AudioSpscRingBuffer recording_spsc_;
    SpscRingBuffer<int16_t, kUserPcmSpscCapacity> user_pcm_spsc_;
    RealtimeTripleBuffer realtime_tb_;
    EngineEventQueue event_queue_;

    // DSP state (owned by DspWorkerThread when dsp_active_ == true, else ControlThread)
    FrameFrontend frame_frontend_;
    FrameFrontendOutput frontend_out_{};
    RealtimePitchTracker pitch_tracker_;
    PolyphaseResampler input_resampler_;
    // Pre-allocated fallback linear resampler state for non-44.1k/48k input rates (e.g., 16k BT HFP, 96k USB).
    double lin_resample_phase_ = 0.0;
    float lin_resample_prev_ = 0.0f;
    bool lin_resample_has_prev_ = false;
    Tier0AudioGuard audio_guard_;
    MetronomeSynth metronome_;
    std::vector<float> hop_ring_2048_;
    std::vector<float> resampled_48k_buf_;
    size_t hop_fill_ = 0;
    int64_t recorded_samples_48k_ = 0;
    int64_t dsp_frame_seq_ = 0;
    int64_t discontinuity_samples_48k_ = 0;
    uint64_t consumed_spsc_cursor_ = 0;
    bool pending_drop_valid_ = false;
    XrunDropRecord pending_drop_{};
    bool current_hop_discontinuity_ = false;

    // Active / Pending take accumulator handoff
    std::mutex pending_mu_;
    std::unique_ptr<IncrementalTakeAccumulator> active_accumulator_;
    PendingTakeSlot pending_take_;

    // Playback mixer
    PlaybackMixer mixer_;

    // user.pcm buffered writer
    std::mutex io_file_mu_;
    UniqueFd user_pcm_fd_;
    std::string active_user_pcm_path_;
    std::vector<uint8_t> io_write_buf_;
    size_t io_write_used_ = 0;
    std::atomic<bool> io_failed_{false};
};

// Generational HandleTable (DD-1 §4.1, DD-3 §2.2).
class HandleTable {
public:
    static HandleTable& global() noexcept;

    uint64_t create(int32_t sample_rate_hint, std::unique_ptr<IAudioBackend> backend = nullptr);
    std::shared_ptr<AudioEngineSession> get(uint64_t handle) const;
    void destroy(uint64_t handle) noexcept;

private:
    mutable std::mutex mu_;
    uint64_t next_handle_ = 1u;
    std::unordered_map<uint64_t, std::shared_ptr<AudioEngineSession>> map_;
};

}  // namespace miswolf

#endif  // MISWOLF_AUDIO_ENGINE_SESSION_H
