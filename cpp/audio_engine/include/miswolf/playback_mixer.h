#ifndef MISWOLF_PLAYBACK_MIXER_H
#define MISWOLF_PLAYBACK_MIXER_H

#include <array>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <mutex>
#include <utility>
#include <vector>

#include "miswolf/contracts_v2.h"

namespace miswolf {

namespace detail {

constexpr double kMixerPi = 3.14159265358979323846;

constexpr double constexpr_cos_half_pi(double x) noexcept {
    const double x2 = x * x;
    double term = 1.0;
    double sum = 1.0;
    for (int n = 1; n <= 8; ++n) {
        term *= -x2 / static_cast<double>((2 * n - 1) * (2 * n));
        sum += term;
    }
    return sum;
}

constexpr double constexpr_sin_half_pi(double x) noexcept {
    const double x2 = x * x;
    double term = x;
    double sum = x;
    for (int n = 1; n <= 8; ++n) {
        term *= -x2 / static_cast<double>((2 * n) * (2 * n + 1));
        sum += term;
    }
    return sum;
}

template <size_t N>
constexpr std::array<float, N> make_raised_cosine_lut() noexcept {
    std::array<float, N> lut{};
    const double denom = static_cast<double>(N > 1 ? N - 1 : 1);
    for (size_t k = 0; k < N; ++k) {
        const double angle = kMixerPi * static_cast<double>(k) / denom;
        const double c = (angle <= 0.5 * kMixerPi) ? constexpr_cos_half_pi(angle)
                                                   : -constexpr_cos_half_pi(kMixerPi - angle);
        lut[k] = static_cast<float>(0.5 * (1.0 - c));
    }
    return lut;
}

template <size_t N>
constexpr std::array<float, N> make_equal_power_in_lut() noexcept {
    std::array<float, N> lut{};
    const double denom = static_cast<double>(N > 1 ? N - 1 : 1);
    for (size_t k = 0; k < N; ++k) {
        const double angle = 0.5 * kMixerPi * static_cast<double>(k) / denom;
        lut[k] = static_cast<float>(constexpr_sin_half_pi(angle));
    }
    return lut;
}

template <size_t N>
constexpr std::array<float, N> make_equal_power_out_lut() noexcept {
    std::array<float, N> lut{};
    const double denom = static_cast<double>(N > 1 ? N - 1 : 1);
    for (size_t k = 0; k < N; ++k) {
        const double angle = 0.5 * kMixerPi * static_cast<double>(k) / denom;
        lut[k] = static_cast<float>(constexpr_cos_half_pi(angle));
    }
    return lut;
}

}  // namespace detail

// Move-only RAII wrapper for POSIX file descriptors (O_CLOEXEC).
class UniqueFd {
public:
    UniqueFd() noexcept = default;
    explicit UniqueFd(int fd) noexcept : fd_(fd) {}
    ~UniqueFd() noexcept;

    UniqueFd(const UniqueFd&) = delete;
    UniqueFd& operator=(const UniqueFd&) = delete;

    UniqueFd(UniqueFd&& other) noexcept : fd_(std::exchange(other.fd_, -1)) {}
    UniqueFd& operator=(UniqueFd&& other) noexcept {
        if (this != &other) {
            reset(std::exchange(other.fd_, -1));
        }
        return *this;
    }

    int get() const noexcept { return fd_; }
    bool valid() const noexcept { return fd_ >= 0; }
    explicit operator bool() const noexcept { return fd_ >= 0; }
    int release() noexcept { return std::exchange(fd_, -1); }
    void reset(int new_fd = -1) noexcept;

private:
    int fd_ = -1;
};

// 3-track double-buffered 48kHz mono int16 playback mixer (DD-3 §4.2 & §5).
// Tracks: kRef (0), kUser (1), kInst (2).
// Resident audio buffer budget: 3 * 2 * 65536 * sizeof(int16_t) = 768 KiB.
class PlaybackMixer {
public:
    static constexpr size_t kRef = 0;
    static constexpr size_t kUser = 1;
    static constexpr size_t kInst = 2;
    static constexpr size_t kNumTracks = 3;

    static constexpr size_t kNumFaces = 2;
    static constexpr size_t kFaceCapacitySamples = 65536u;
    static constexpr size_t kInitialPrimeSamples = 8192u;
    static constexpr size_t kResidentBufferSamples = kNumTracks * kNumFaces * kFaceCapacitySamples;
    static constexpr size_t kResidentBufferBytes = kResidentBufferSamples * sizeof(int16_t);

    static constexpr size_t kUnderrunFadeSamples = 96u;    // 2ms @ 48kHz
    static constexpr size_t kCrossfadeSamples = 384u;      // 8ms @ 48kHz
    static constexpr float kRmsEmaTimeSec = 0.300f;        // 300ms EMA
    static constexpr float kRmsGateLinear = 0.005623413f;  // -45 dBFS (10^(-45/20))
    static constexpr float kMatchGainMin = 0.25f;
    static constexpr float kMatchGainMax = 4.0f;
    static constexpr float kLimiterCeiling = 0.89125f;     // -1 dBFS (10^(-1/20))
    static constexpr float kLimiterKneeStart = 0.70f;
    static constexpr float kPcmScale = 1.0f / 32768.0f;

    static_assert(kResidentBufferBytes == 786432u, "Resident double-buffer must be exactly 768 KiB");

    static constexpr std::array<float, kCrossfadeSamples> kRaisedCosineLut =
        detail::make_raised_cosine_lut<kCrossfadeSamples>();
    static constexpr std::array<float, kCrossfadeSamples> kEqualPowerInLut =
        detail::make_equal_power_in_lut<kCrossfadeSamples>();
    static constexpr std::array<float, kCrossfadeSamples> kEqualPowerOutLut =
        detail::make_equal_power_out_lut<kCrossfadeSamples>();

    enum class FaceState : uint32_t {
        Empty = 0,
        Filling = 1,
        Ready = 2,
        Reading = 3,
    };

    PlaybackMixer();
    ~PlaybackMixer() noexcept = default;

    PlaybackMixer(const PlaybackMixer&) = delete;
    PlaybackMixer& operator=(const PlaybackMixer&) = delete;

    // Non-RT setup APIs (call before starting playback or while stopped).
    int32_t open_track_file(size_t track_index, const char* path, int64_t frame_offset = 0) noexcept;
    int32_t open_track_memory(size_t track_index,
                              std::vector<int16_t> pcm_mono_48k,
                              int64_t frame_offset = 0) noexcept;
    void close_track(size_t track_index) noexcept;
    void close_all() noexcept;

    // Control APIs (safe to call concurrently with RT callback and IoThread).
    void set_track_gains(float ref_weight, float user_weight, float inst_weight) noexcept;
    void set_lr_split(bool enabled) noexcept;
    void set_rms_match_enabled(bool enabled) noexcept;
    void request_seek(uint64_t target_media_frame) noexcept;

    // Non-RT I/O thread pump: handles coalesced seek primes (8192 -> 65536) and inactive face refills.
    void service_io() noexcept;

    // Lock-free RT audio consumer: zero allocations, zero locks, zero I/O, zero exceptions.
    void render_stereo_i16(int16_t* stereo_lr, int32_t num_frames) noexcept;

    // Inspection helpers.
    uint64_t current_seek_epoch() const noexcept {
        return requested_seek_epoch_.load(std::memory_order_acquire);
    }
    uint64_t applied_seek_epoch() const noexcept {
        return rt_seek_epoch_.load(std::memory_order_acquire);
    }
    uint64_t media_frame_pos() const noexcept {
        return media_frame_pos_.load(std::memory_order_acquire);
    }
    float current_match_gain() const noexcept {
        return current_match_gain_.load(std::memory_order_relaxed);
    }
    bool is_eof() const noexcept {
        return all_eof_.load(std::memory_order_acquire);
    }
    uint64_t underrun_count() const noexcept {
        return underrun_count_.load(std::memory_order_relaxed);
    }
    bool has_io_error() const noexcept {
        return io_error_.load(std::memory_order_acquire);
    }

private:
    struct alignas(64) BufferFace {
        std::atomic<uint32_t> state{static_cast<uint32_t>(FaceState::Empty)};
        uint32_t valid_samples = 0;
        uint64_t media_start_frame = 0;
        uint64_t seek_epoch = 0;
        bool is_eof = false;
        int16_t* data = nullptr;
    };

    struct TrackSource {
        UniqueFd fd;
        uint64_t file_total_samples = 0;
        std::vector<int16_t> memory_pcm;
        bool use_memory = false;
        bool open = false;
        int64_t frame_offset = 0;
        uint64_t next_fill_frame = 0;
        bool eof_reached = false;
    };

    struct GainRampState {
        float start = 0.0f;
        float target = 0.0f;
        float current = 0.0f;
        size_t pos = kCrossfadeSamples;

        void retrigger(float new_target) noexcept {
            start = current;
            target = new_target;
            pos = 0;
        }

        float next_sample() noexcept {
            if (pos >= kCrossfadeSamples) {
                current = target;
                return current;
            }
            const float w = kRaisedCosineLut[pos++];
            current = start + (target - start) * w;
            return current;
        }
    };

    static float pade_tanh(float x) noexcept;
    static float soft_limit_neg1dbfs(float x) noexcept;
    static int16_t float_to_i16(float x) noexcept;

    size_t read_source_samples(const TrackSource& src,
                               uint64_t media_start,
                               int16_t* dst,
                               size_t max_samples,
                               bool* out_eof) const noexcept;

    void fill_face(size_t track_idx,
                   size_t face_idx,
                   uint64_t media_start,
                   size_t target_samples,
                   uint64_t epoch) noexcept;

    float read_track_sample_rt(size_t track_idx, bool track_open, uint64_t epoch, bool* out_underrun, bool* out_eof) noexcept;
    void sync_seek_epoch_rt(uint64_t latest_epoch, const std::array<bool, kNumTracks>& track_open_burst) noexcept;
    void trigger_equal_power_xfade_rt() noexcept;

    // Single contiguous 768 KiB resident buffer allocated once at construction.
    std::unique_ptr<int16_t[]> storage_;
    std::array<std::array<BufferFace, kNumFaces>, kNumTracks> faces_{};

    // Guarded by io_mutex_ (only touched by non-RT setup and service_io()).
    std::mutex io_mutex_;
    std::array<TrackSource, kNumTracks> sources_{};
    std::array<std::atomic<bool>, kNumTracks> track_open_atomic_{};

    // Seek coordination (coherent non-RT request mutex + atomic epoch visibility).
    std::mutex seek_req_mutex_;
    std::atomic<uint64_t> requested_seek_epoch_{1};
    uint64_t requested_seek_frame_{0};
    std::atomic<uint64_t> io_applied_seek_frame_{0};
    std::atomic<uint64_t> io_applied_seek_epoch_{0};
    std::atomic<uint64_t> rt_seek_epoch_{0};
    std::atomic<uint64_t> media_frame_pos_{0};
    std::atomic<bool> all_eof_{false};
    mutable std::atomic<bool> io_error_{false};
    std::atomic<uint64_t> underrun_count_{0};

    // Mixer controls (atomic, read once per burst in RT callback).
    std::atomic<float> target_gain_ref_{1.0f};
    std::atomic<float> target_gain_user_{1.0f};
    std::atomic<float> target_gain_inst_{1.0f};
    std::atomic<bool> target_lr_split_{false};
    std::atomic<bool> rms_match_enabled_{true};
    std::atomic<float> current_match_gain_{1.0f};

    // RT-thread-only playback cursors & DSP state.
    std::array<size_t, kNumTracks> active_face_{};
    std::array<size_t, kNumTracks> face_cursor_{};
    std::array<std::atomic<bool>, kNumTracks> track_eof_rt_{};
    std::array<float, kNumTracks> last_sample_{};
    std::array<size_t, kNumTracks> underrun_ramp_pos_{kUnderrunFadeSamples,
                                                      kUnderrunFadeSamples,
                                                      kUnderrunFadeSamples};

    // Seek equal-power crossfade snapshot (3 * 384 * 4B = 4.5 KiB resident).
    std::array<std::array<float, kCrossfadeSamples>, kNumTracks> fadeout_snapshot_{};
    size_t xfade_pos_ = kCrossfadeSamples;

    // Raised-cosine parameter ramps.
    GainRampState gain_ramps_[kNumTracks]{};
    GainRampState lr_split_ramp_{};

    // -45 dBFS gated 300ms EMA RMS matching state (User matched to Ref).
    float ema_sq_ref_ = 0.0f;
    float ema_sq_user_ = 0.0f;
    float match_gain_prev_ = 1.0f;
    float match_gain_target_ = 1.0f;
};

}  // namespace miswolf

#endif  // MISWOLF_PLAYBACK_MIXER_H
