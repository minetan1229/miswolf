#include "miswolf/playback_mixer.h"

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstring>
#include <limits>

namespace miswolf {

namespace {

constexpr float kRmsEmaAlpha = 1.0f / (PlaybackMixer::kRmsEmaTimeSec * static_cast<float>(kSampleRateHz));

bool is_finite_unit(float v) noexcept {
    return std::isfinite(v) && v >= 0.0f && v <= 1.0f;
}

}  // namespace

UniqueFd::~UniqueFd() noexcept {
    reset(-1);
}

void UniqueFd::reset(int new_fd) noexcept {
    if (fd_ == new_fd) {
        return;
    }
    if (fd_ >= 0) {
        ::close(fd_);
    }
    fd_ = new_fd;
}

PlaybackMixer::PlaybackMixer()
    : storage_(std::make_unique<int16_t[]>(kResidentBufferSamples)) {
    std::memset(storage_.get(), 0, kResidentBufferBytes);
    for (size_t t = 0; t < kNumTracks; ++t) {
        track_open_atomic_[t].store(false, std::memory_order_relaxed);
        for (size_t f = 0; f < kNumFaces; ++f) {
            const size_t offset = (t * kNumFaces + f) * kFaceCapacitySamples;
            faces_[t][f].data = storage_.get() + offset;
            faces_[t][f].state.store(static_cast<uint32_t>(FaceState::Empty), std::memory_order_relaxed);
            faces_[t][f].valid_samples = 0;
            faces_[t][f].media_start_frame = 0;
            faces_[t][f].seek_epoch = 0;
            faces_[t][f].is_eof = false;
        }
        gain_ramps_[t].start = 1.0f;
        gain_ramps_[t].target = 1.0f;
        gain_ramps_[t].current = 1.0f;
        gain_ramps_[t].pos = kCrossfadeSamples;
    }
    lr_split_ramp_.start = 0.0f;
    lr_split_ramp_.target = 0.0f;
    lr_split_ramp_.current = 0.0f;
    lr_split_ramp_.pos = kCrossfadeSamples;
}

float PlaybackMixer::pade_tanh(float x) noexcept {
    if (!std::isfinite(x)) {
        return 0.0f;
    }
    if (x > 3.0f) {
        return 1.0f;
    }
    if (x < -3.0f) {
        return -1.0f;
    }
    const float x2 = x * x;
    return x * (27.0f + x2) / (27.0f + 9.0f * x2);
}

float PlaybackMixer::soft_limit_neg1dbfs(float x) noexcept {
    if (!std::isfinite(x)) {
        return 0.0f;
    }
    const float ax = std::fabs(x);
    if (ax <= kLimiterKneeStart) {
        return x;
    }
    const float headroom = kLimiterCeiling - kLimiterKneeStart;
    const float excess = (ax - kLimiterKneeStart) / headroom;
    const float limited = kLimiterKneeStart + headroom * pade_tanh(excess);
    return (x >= 0.0f) ? limited : -limited;
}

int16_t PlaybackMixer::float_to_i16(float x) noexcept {
    if (!std::isfinite(x)) {
        return 0;
    }
    const float scaled = std::clamp(x, -1.0f, 1.0f) * 32767.0f;
    const int32_t rounded = static_cast<int32_t>(std::lrintf(scaled));
    return static_cast<int16_t>(std::clamp<int32_t>(rounded, -32768, 32767));
}

int32_t PlaybackMixer::open_track_file(size_t track_index, const char* path, int64_t frame_offset) noexcept {
    if (track_index >= kNumTracks || path == nullptr || path[0] == '\0') {
        return MW_ERR_INVALID_ARG;
    }
    int fd = ::open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return MW_ERR_IO_FAILED;
    }
    struct stat st{};
    if (::fstat(fd, &st) != 0 || st.st_size < 0) {
        ::close(fd);
        return MW_ERR_IO_FAILED;
    }
    const uint64_t total_samples = static_cast<uint64_t>(st.st_size) / sizeof(int16_t);

    std::lock_guard<std::mutex> lock(io_mutex_);
    TrackSource& src = sources_[track_index];
    src.fd.reset(fd);
    src.file_total_samples = total_samples;
    src.memory_pcm.clear();
    src.use_memory = false;
    src.open = true;
    src.frame_offset = frame_offset;
    src.next_fill_frame = 0;
    src.eof_reached = false;

    for (size_t f = 0; f < kNumFaces; ++f) {
        faces_[track_index][f].state.store(static_cast<uint32_t>(FaceState::Empty), std::memory_order_release);
        faces_[track_index][f].valid_samples = 0;
        faces_[track_index][f].media_start_frame = 0;
        faces_[track_index][f].seek_epoch = 0;
        faces_[track_index][f].is_eof = false;
    }
    track_eof_rt_[track_index].store(false, std::memory_order_release);
    track_open_atomic_[track_index].store(true, std::memory_order_release);
    all_eof_.store(false, std::memory_order_release);
    return MW_OK;
}

int32_t PlaybackMixer::open_track_memory(size_t track_index,
                                         std::vector<int16_t> pcm_mono_48k,
                                         int64_t frame_offset) noexcept {
    if (track_index >= kNumTracks) {
        return MW_ERR_INVALID_ARG;
    }
    std::lock_guard<std::mutex> lock(io_mutex_);
    TrackSource& src = sources_[track_index];
    src.fd.reset(-1);
    src.file_total_samples = pcm_mono_48k.size();
    src.memory_pcm = std::move(pcm_mono_48k);
    src.use_memory = true;
    src.open = true;
    src.frame_offset = frame_offset;
    src.next_fill_frame = 0;
    src.eof_reached = false;

    for (size_t f = 0; f < kNumFaces; ++f) {
        faces_[track_index][f].state.store(static_cast<uint32_t>(FaceState::Empty), std::memory_order_release);
        faces_[track_index][f].valid_samples = 0;
        faces_[track_index][f].media_start_frame = 0;
        faces_[track_index][f].seek_epoch = 0;
        faces_[track_index][f].is_eof = false;
    }
    track_eof_rt_[track_index].store(false, std::memory_order_release);
    track_open_atomic_[track_index].store(true, std::memory_order_release);
    all_eof_.store(false, std::memory_order_release);
    return MW_OK;
}

void PlaybackMixer::close_track(size_t track_index) noexcept {
    if (track_index >= kNumTracks) {
        return;
    }
    std::lock_guard<std::mutex> lock(io_mutex_);
    TrackSource& src = sources_[track_index];
    src.fd.reset(-1);
    src.file_total_samples = 0;
    src.memory_pcm.clear();
    src.use_memory = false;
    src.open = false;
    src.frame_offset = 0;
    src.next_fill_frame = 0;
    src.eof_reached = false;
    track_open_atomic_[track_index].store(false, std::memory_order_release);
    for (size_t f = 0; f < kNumFaces; ++f) {
        faces_[track_index][f].state.store(static_cast<uint32_t>(FaceState::Empty), std::memory_order_release);
        faces_[track_index][f].valid_samples = 0;
        faces_[track_index][f].media_start_frame = 0;
        faces_[track_index][f].seek_epoch = 0;
        faces_[track_index][f].is_eof = false;
    }
}

void PlaybackMixer::close_all() noexcept {
    for (size_t t = 0; t < kNumTracks; ++t) {
        close_track(t);
    }
    {
        std::lock_guard<std::mutex> seek_lock(seek_req_mutex_);
        requested_seek_frame_ = 0u;
        requested_seek_epoch_.store(1, std::memory_order_release);
    }
    io_applied_seek_frame_.store(0, std::memory_order_release);
    io_applied_seek_epoch_.store(0, std::memory_order_release);
    rt_seek_epoch_.store(0, std::memory_order_release);
    media_frame_pos_.store(0, std::memory_order_release);
    all_eof_.store(false, std::memory_order_release);
    io_error_.store(false, std::memory_order_release);
    underrun_count_.store(0, std::memory_order_relaxed);
    current_match_gain_.store(1.0f, std::memory_order_relaxed);
    ema_sq_ref_ = 0.0f;
    ema_sq_user_ = 0.0f;
    match_gain_prev_ = 1.0f;
    match_gain_target_ = 1.0f;
    xfade_pos_ = kCrossfadeSamples;
    for (size_t t = 0; t < kNumTracks; ++t) {
        active_face_[t] = 0;
        face_cursor_[t] = 0;
        track_eof_rt_[t].store(false, std::memory_order_release);
        last_sample_[t] = 0.0f;
        underrun_ramp_pos_[t] = kUnderrunFadeSamples;
    }
}

void PlaybackMixer::set_track_gains(float ref_weight, float user_weight, float inst_weight) noexcept {
    if (is_finite_unit(ref_weight)) {
        target_gain_ref_.store(ref_weight, std::memory_order_relaxed);
    }
    if (is_finite_unit(user_weight)) {
        target_gain_user_.store(user_weight, std::memory_order_relaxed);
    }
    if (is_finite_unit(inst_weight)) {
        target_gain_inst_.store(inst_weight, std::memory_order_relaxed);
    }
}

void PlaybackMixer::set_lr_split(bool enabled) noexcept {
    target_lr_split_.store(enabled, std::memory_order_relaxed);
}

void PlaybackMixer::set_rms_match_enabled(bool enabled) noexcept {
    rms_match_enabled_.store(enabled, std::memory_order_relaxed);
}

void PlaybackMixer::request_seek(uint64_t target_media_frame) noexcept {
    {
        std::lock_guard<std::mutex> lock(seek_req_mutex_);
        requested_seek_frame_ = target_media_frame;
        requested_seek_epoch_.fetch_add(1u, std::memory_order_acq_rel);
    }
    all_eof_.store(false, std::memory_order_release);
}

size_t PlaybackMixer::read_source_samples(const TrackSource& src,
                                          uint64_t media_start,
                                          int16_t* dst,
                                          size_t max_samples,
                                          bool* out_eof) const noexcept {
    if (out_eof != nullptr) {
        *out_eof = false;
    }
    if (!src.open || dst == nullptr || max_samples == 0u) {
        if (out_eof != nullptr) {
            *out_eof = true;
        }
        return 0u;
    }

    // Overflow-safe track coordinate computation: track_pos = media_start - frame_offset.
    size_t written = 0u;
    uint64_t file_sample_pos = 0u;
    if (src.frame_offset > 0 && media_start < static_cast<uint64_t>(src.frame_offset)) {
        const uint64_t lead_zeros = static_cast<uint64_t>(src.frame_offset) - media_start;
        const size_t zero_count = static_cast<size_t>(std::min<uint64_t>(lead_zeros, max_samples));
        std::memset(dst, 0, zero_count * sizeof(int16_t));
        written += zero_count;
        if (written == max_samples) {
            return written;
        }
        file_sample_pos = 0u;
    } else if (src.frame_offset >= 0) {
        file_sample_pos = media_start - static_cast<uint64_t>(src.frame_offset);
    } else {
        const uint64_t abs_neg = static_cast<uint64_t>(-(src.frame_offset + 1)) + 1u;
        if (media_start > std::numeric_limits<uint64_t>::max() - abs_neg) {
            if (out_eof != nullptr) {
                *out_eof = true;
            }
            return 0u;
        }
        file_sample_pos = media_start + abs_neg;
    }

    if (file_sample_pos >= src.file_total_samples) {
        if (out_eof != nullptr) {
            *out_eof = true;
        }
        return written;
    }

    const size_t remaining_out = max_samples - written;
    const uint64_t remaining_src = src.file_total_samples - file_sample_pos;
    const size_t to_read = static_cast<size_t>(std::min<uint64_t>(remaining_out, remaining_src));

    if (src.use_memory) {
        std::memcpy(dst + written, src.memory_pcm.data() + file_sample_pos, to_read * sizeof(int16_t));
        written += to_read;
        if (file_sample_pos + to_read >= src.file_total_samples && out_eof != nullptr) {
            *out_eof = true;
        }
        return written;
    }

    const int fd = src.fd.get();
    if (fd < 0) {
        if (out_eof != nullptr) {
            *out_eof = true;
        }
        return written;
    }

    static_assert(sizeof(off_t) >= 8, "off_t must be 64-bit (_FILE_OFFSET_BITS=64)");
    constexpr uint64_t kMaxOffBytes = static_cast<uint64_t>(std::numeric_limits<off_t>::max());
    const uint64_t read_bytes = static_cast<uint64_t>(to_read) * sizeof(int16_t);
    if (file_sample_pos > kMaxOffBytes / sizeof(int16_t) ||
        read_bytes > kMaxOffBytes - (file_sample_pos * sizeof(int16_t))) {
        io_error_.store(true, std::memory_order_release);
        if (out_eof != nullptr) {
            *out_eof = true;
        }
        return written;
    }
    uint8_t* byte_dst = reinterpret_cast<uint8_t*>(dst + written);
    size_t bytes_left = to_read * sizeof(int16_t);
    off_t byte_off = static_cast<off_t>(file_sample_pos * sizeof(int16_t));
    size_t bytes_done = 0u;

    while (bytes_left > 0u) {
        const ssize_t n = ::pread(fd, byte_dst + bytes_done, bytes_left, byte_off);
        if (n > 0) {
            bytes_done += static_cast<size_t>(n);
            bytes_left -= static_cast<size_t>(n);
            byte_off += n;
        } else if (n == 0) {
            if (out_eof != nullptr) {
                *out_eof = true;
            }
            break;
        } else {
            if (errno == EINTR) {
                continue;
            }
            io_error_.store(true, std::memory_order_release);
            if (out_eof != nullptr) {
                *out_eof = true;
            }
            break;
        }
    }

    const size_t samples_read = bytes_done / sizeof(int16_t);
    written += samples_read;
    if (file_sample_pos + samples_read >= src.file_total_samples && out_eof != nullptr) {
        *out_eof = true;
    }
    return written;
}

void PlaybackMixer::fill_face(size_t track_idx,
                              size_t face_idx,
                              uint64_t media_start,
                              size_t target_samples,
                              uint64_t epoch) noexcept {
    BufferFace& face = faces_[track_idx][face_idx];
    TrackSource& src = sources_[track_idx];
    const size_t clamped = std::min(target_samples, kFaceCapacitySamples);

    face.state.store(static_cast<uint32_t>(FaceState::Filling), std::memory_order_release);
    bool eof = false;
    const size_t got = read_source_samples(src, media_start, face.data, clamped, &eof);
    face.valid_samples = static_cast<uint32_t>(got);
    face.media_start_frame = media_start;
    face.seek_epoch = epoch;
    face.is_eof = eof;
    src.next_fill_frame = media_start + got;
    src.eof_reached = eof;
    face.state.store(static_cast<uint32_t>(FaceState::Ready), std::memory_order_release);
}

void PlaybackMixer::service_io() noexcept {
    std::lock_guard<std::mutex> lock(io_mutex_);

    uint64_t req_epoch = 0u;
    uint64_t target_frame = 0u;
    {
        std::lock_guard<std::mutex> seek_lock(seek_req_mutex_);
        req_epoch = requested_seek_epoch_.load(std::memory_order_acquire);
        target_frame = requested_seek_frame_;
    }
    const uint64_t cur_io_epoch = io_applied_seek_epoch_.load(std::memory_order_relaxed);

    if (req_epoch != cur_io_epoch) {
        bool all_primed = true;

        for (size_t t = 0; t < kNumTracks; ++t) {
            TrackSource& src = sources_[t];
            if (!src.open) {
                continue;
            }
            // Pick a non-Reading face to prime immediately with 8192 samples.
            size_t chosen = kNumFaces;
            for (size_t f = 0; f < kNumFaces; ++f) {
                const auto st = static_cast<FaceState>(faces_[t][f].state.load(std::memory_order_acquire));
                if (st != FaceState::Reading) {
                    chosen = f;
                    break;
                }
            }
            if (chosen == kNumFaces) {
                all_primed = false;
                continue;
            }
            src.eof_reached = false;
            fill_face(t, chosen, target_frame, kInitialPrimeSamples, req_epoch);
        }

        if (all_primed) {
            io_applied_seek_frame_.store(target_frame, std::memory_order_release);
            io_applied_seek_epoch_.store(req_epoch, std::memory_order_release);
        }
        return;
    }

    // Normal refill pass: fill any Empty face for open tracks that haven't hit EOF.
    for (size_t t = 0; t < kNumTracks; ++t) {
        TrackSource& src = sources_[t];
        if (!src.open || src.eof_reached) {
            continue;
        }
        for (size_t f = 0; f < kNumFaces; ++f) {
            const auto st = static_cast<FaceState>(faces_[t][f].state.load(std::memory_order_acquire));
            if (st == FaceState::Empty) {
                fill_face(t, f, src.next_fill_frame, kFaceCapacitySamples, cur_io_epoch);
                break;
            }
        }
    }
}

void PlaybackMixer::trigger_equal_power_xfade_rt() noexcept {
    // Capture a short fadeout tail from the last known sample of each track (4.5 KiB resident).
    // If an active Reading face still has samples ahead, copy them; otherwise decay from last_sample_.
    for (size_t t = 0; t < kNumTracks; ++t) {
        const size_t af = active_face_[t];
        BufferFace& face = faces_[t][af];
        const auto st = static_cast<FaceState>(face.state.load(std::memory_order_acquire));
        size_t copied = 0u;
        if (st == FaceState::Reading && face_cursor_[t] < face.valid_samples) {
            const size_t avail = face.valid_samples - face_cursor_[t];
            copied = std::min(avail, kCrossfadeSamples);
            for (size_t i = 0; i < copied; ++i) {
                fadeout_snapshot_[t][i] = static_cast<float>(face.data[face_cursor_[t] + i]) * kPcmScale;
            }
        }
        const float tail_val = (copied > 0u) ? fadeout_snapshot_[t][copied - 1u] : last_sample_[t];
        for (size_t i = copied; i < kCrossfadeSamples; ++i) {
            const float decay = 1.0f - static_cast<float>(i - copied + 1u) /
                                           static_cast<float>(kCrossfadeSamples - copied + 1u);
            fadeout_snapshot_[t][i] = tail_val * decay;
        }
    }
    xfade_pos_ = 0u;
}

void PlaybackMixer::sync_seek_epoch_rt(uint64_t latest_epoch, const std::array<bool, kNumTracks>& track_open_burst) noexcept {
    if (latest_epoch == 0u || latest_epoch == rt_seek_epoch_.load(std::memory_order_relaxed)) {
        return;
    }

    // Check that every open track has a Ready face with seek_epoch == latest_epoch.
    std::array<size_t, kNumTracks> ready_face{};
    bool all_ready = true;
    uint64_t synced_frame = io_applied_seek_frame_.load(std::memory_order_acquire);

    for (size_t t = 0; t < kNumTracks; ++t) {
        ready_face[t] = kNumFaces;
        if (!track_open_burst[t]) {
            continue;
        }
        for (size_t f = 0; f < kNumFaces; ++f) {
            const auto st = static_cast<FaceState>(faces_[t][f].state.load(std::memory_order_acquire));
            if (st == FaceState::Ready && faces_[t][f].seek_epoch == latest_epoch) {
                ready_face[t] = f;
                synced_frame = faces_[t][f].media_start_frame;
                break;
            }
        }
        if (ready_face[t] == kNumFaces) {
            all_ready = false;
            break;
        }
    }

    if (!all_ready) {
        return;
    }

    const uint64_t prev_rt_epoch = rt_seek_epoch_.load(std::memory_order_relaxed);
    if (prev_rt_epoch != 0u) {
        trigger_equal_power_xfade_rt();
    }

    for (size_t t = 0; t < kNumTracks; ++t) {
        const size_t old_af = active_face_[t];
        if (static_cast<FaceState>(faces_[t][old_af].state.load(std::memory_order_acquire)) == FaceState::Reading) {
            faces_[t][old_af].state.store(static_cast<uint32_t>(FaceState::Empty), std::memory_order_release);
        }
        if (ready_face[t] < kNumFaces) {
            const size_t new_af = ready_face[t];
            faces_[t][new_af].state.store(static_cast<uint32_t>(FaceState::Reading), std::memory_order_release);
            active_face_[t] = new_af;
            face_cursor_[t] = 0u;
            track_eof_rt_[t].store(false, std::memory_order_release);
            underrun_ramp_pos_[t] = kUnderrunFadeSamples;
            // Mark the other face Empty only if it is Ready with a stale epoch (never touch Filling).
            const size_t other = 1u - new_af;
            const auto other_st = static_cast<FaceState>(faces_[t][other].state.load(std::memory_order_acquire));
            if (other_st == FaceState::Ready && faces_[t][other].seek_epoch != latest_epoch) {
                faces_[t][other].state.store(static_cast<uint32_t>(FaceState::Empty), std::memory_order_release);
            }
        }
    }

    media_frame_pos_.store(synced_frame, std::memory_order_release);
    rt_seek_epoch_.store(latest_epoch, std::memory_order_release);
    all_eof_.store(false, std::memory_order_release);
}

float PlaybackMixer::read_track_sample_rt(size_t track_idx,
                                          bool track_open,
                                          uint64_t epoch,
                                          bool* out_underrun,
                                          bool* out_eof) noexcept {
    *out_underrun = false;
    *out_eof = false;

    if (!track_open || track_eof_rt_[track_idx].load(std::memory_order_acquire)) {
        *out_eof = true;
        return 0.0f;
    }

    size_t af = active_face_[track_idx];
    BufferFace& cur = faces_[track_idx][af];
    auto st = static_cast<FaceState>(cur.state.load(std::memory_order_acquire));

    if (st != FaceState::Reading || face_cursor_[track_idx] >= cur.valid_samples) {
        const bool cur_hit_eof = (st == FaceState::Reading && (cur.is_eof || cur.valid_samples == 0u));
        if (st == FaceState::Reading) {
            cur.state.store(static_cast<uint32_t>(FaceState::Empty), std::memory_order_release);
        }

        const size_t next_f = 1u - af;
        BufferFace& nxt = faces_[track_idx][next_f];
        const auto next_st = static_cast<FaceState>(nxt.state.load(std::memory_order_acquire));
        if (next_st == FaceState::Ready && nxt.seek_epoch == epoch) {
            nxt.state.store(static_cast<uint32_t>(FaceState::Reading), std::memory_order_release);
            active_face_[track_idx] = next_f;
            face_cursor_[track_idx] = 0u;
            af = next_f;
            if (nxt.valid_samples == 0u) {
                *out_eof = true;
                return 0.0f;
            }
        } else {
            if (cur_hit_eof) {
                track_eof_rt_[track_idx].store(true, std::memory_order_release);
                *out_eof = true;
                return 0.0f;
            }
            // Genuine underrun: 2ms fade-to-zero from last_sample_.
            *out_underrun = true;
            if (underrun_ramp_pos_[track_idx] == kUnderrunFadeSamples) {
                underrun_ramp_pos_[track_idx] = 0u;
                underrun_count_.fetch_add(1u, std::memory_order_relaxed);
            }
            if (underrun_ramp_pos_[track_idx] < kUnderrunFadeSamples) {
                const float frac = 1.0f - static_cast<float>(underrun_ramp_pos_[track_idx] + 1u) /
                                              static_cast<float>(kUnderrunFadeSamples);
                ++underrun_ramp_pos_[track_idx];
                return last_sample_[track_idx] * frac;
            }
            return 0.0f;
        }
    }

    BufferFace& active = faces_[track_idx][af];
    if (face_cursor_[track_idx] >= active.valid_samples) {
        *out_eof = true;
        return 0.0f;
    }

    const float sample = static_cast<float>(active.data[face_cursor_[track_idx]++]) * kPcmScale;
    last_sample_[track_idx] = sample;
    underrun_ramp_pos_[track_idx] = kUnderrunFadeSamples;
    return sample;
}

void PlaybackMixer::render_stereo_i16(int16_t* stereo_lr, int32_t num_frames) noexcept {
    if (stereo_lr == nullptr || num_frames <= 0) {
        return;
    }

    std::array<bool, kNumTracks> track_open_burst{};
    bool any_open = false;
    for (size_t t = 0; t < kNumTracks; ++t) {
        track_open_burst[t] = track_open_atomic_[t].load(std::memory_order_acquire);
        if (track_open_burst[t]) {
            any_open = true;
        }
    }

    const uint64_t io_epoch = io_applied_seek_epoch_.load(std::memory_order_acquire);
    sync_seek_epoch_rt(io_epoch, track_open_burst);
    const uint64_t epoch = rt_seek_epoch_.load(std::memory_order_relaxed);

    // Latch atomic controls once per burst and retrigger raised-cosine ramps on change.
    const std::array<float, kNumTracks> desired_gains{
        target_gain_ref_.load(std::memory_order_relaxed),
        target_gain_user_.load(std::memory_order_relaxed),
        target_gain_inst_.load(std::memory_order_relaxed),
    };
    for (size_t t = 0; t < kNumTracks; ++t) {
        if (std::fabs(desired_gains[t] - gain_ramps_[t].target) > 1e-6f) {
            gain_ramps_[t].retrigger(desired_gains[t]);
        }
    }
    const float desired_lr = target_lr_split_.load(std::memory_order_relaxed) ? 1.0f : 0.0f;
    if (std::fabs(desired_lr - lr_split_ramp_.target) > 1e-6f) {
        lr_split_ramp_.retrigger(desired_lr);
    }
    const bool rms_match_on = rms_match_enabled_.load(std::memory_order_relaxed);

    if (epoch == 0u) {
        std::memset(stereo_lr, 0, static_cast<size_t>(num_frames) * 2u * sizeof(int16_t));
        return;
    }

    if (!any_open) {
        std::memset(stereo_lr, 0, static_cast<size_t>(num_frames) * 2u * sizeof(int16_t));
        all_eof_.store(true, std::memory_order_release);
        return;
    }

    // DD-3 §5: compute sqrt/division once per burst and linearly interpolate across the burst.
    const float burst_alpha =
        1.0f - std::exp(-static_cast<float>(num_frames) /
                        (kRmsEmaTimeSec * static_cast<float>(kSampleRateHz)));
    if (rms_match_on) {
        const float rms_ref = std::sqrt(std::max(0.0f, ema_sq_ref_));
        const float rms_user = std::sqrt(std::max(0.0f, ema_sq_user_));
        if (rms_ref >= kRmsGateLinear && rms_user >= kRmsGateLinear) {
            match_gain_target_ = std::clamp(rms_ref / rms_user, kMatchGainMin, kMatchGainMax);
        }
    } else {
        match_gain_target_ = 1.0f;
    }
    const float match_gain_start = match_gain_prev_;
    const float match_gain_end = match_gain_prev_ + burst_alpha * (match_gain_target_ - match_gain_prev_);
    const float match_gain_step =
        (match_gain_end - match_gain_start) / static_cast<float>(num_frames);

    uint64_t advanced_frames = 0u;
    bool burst_all_eof = true;

    for (int32_t i = 0; i < num_frames; ++i) {
        std::array<float, kNumTracks> s{};
        std::array<bool, kNumTracks> underrun{};
        std::array<bool, kNumTracks> eof{};

        bool sample_all_eof = true;
        bool any_active_track_ready = false;

        for (size_t t = 0; t < kNumTracks; ++t) {
            s[t] = read_track_sample_rt(t, track_open_burst[t], epoch, &underrun[t], &eof[t]);
            if (!eof[t]) {
                sample_all_eof = false;
                if (!underrun[t]) {
                    any_active_track_ready = true;
                }
            }
        }

        // Equal-power seek crossfade (384 samples = 8 ms).
        if (xfade_pos_ < kCrossfadeSamples) {
            const float w_in = kEqualPowerInLut[xfade_pos_];
            const float w_out = kEqualPowerOutLut[xfade_pos_];
            for (size_t t = 0; t < kNumTracks; ++t) {
                s[t] = fadeout_snapshot_[t][xfade_pos_] * w_out + s[t] * w_in;
            }
            ++xfade_pos_;
        }

        // Update 300ms EMA power accumulators (sqrt/div done once per burst).
        ema_sq_ref_ += kRmsEmaAlpha * (s[kRef] * s[kRef] - ema_sq_ref_);
        ema_sq_user_ += kRmsEmaAlpha * (s[kUser] * s[kUser] - ema_sq_user_);

        const float match_gain = match_gain_start + match_gain_step * static_cast<float>(i);

        const float g_ref = gain_ramps_[kRef].next_sample();
        const float g_user = gain_ramps_[kUser].next_sample();
        const float g_inst = gain_ramps_[kInst].next_sample();
        const float lr_blend = lr_split_ramp_.next_sample();

        const float ref_sig = s[kRef] * g_ref;
        const float user_sig = s[kUser] * g_user * match_gain;
        const float inst_sig = s[kInst] * g_inst;

        // DD-3 §5 headroom scaling:
        // lr_blend == 0.0 -> L = R = 0.5 * (inst + ref + user)
        // lr_blend == 1.0 -> L = 0.70710678 * inst + ref, R = 0.70710678 * inst + user
        constexpr float kInvSqrt2 = 0.70710678f;
        const float inst_scale = 0.5f + (kInvSqrt2 - 0.5f) * lr_blend;
        const float main_scale = 0.5f + 0.5f * lr_blend;
        const float bleed_scale = 0.5f * (1.0f - lr_blend);

        const float left_raw = inst_scale * inst_sig + main_scale * ref_sig + bleed_scale * user_sig;
        const float right_raw = inst_scale * inst_sig + main_scale * user_sig + bleed_scale * ref_sig;

        stereo_lr[2 * i] = float_to_i16(soft_limit_neg1dbfs(left_raw));
        stereo_lr[2 * i + 1] = float_to_i16(soft_limit_neg1dbfs(right_raw));

        if (!sample_all_eof) {
            burst_all_eof = false;
            if (any_active_track_ready) {
                ++advanced_frames;
            }
        }
    }

    if (advanced_frames > 0u) {
        media_frame_pos_.fetch_add(advanced_frames, std::memory_order_release);
    }
    match_gain_prev_ = match_gain_end;
    current_match_gain_.store(match_gain_prev_, std::memory_order_relaxed);
    if (burst_all_eof) {
        all_eof_.store(true, std::memory_order_release);
    }
}

}  // namespace miswolf
