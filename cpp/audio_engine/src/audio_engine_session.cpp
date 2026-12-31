#include "miswolf/audio_engine_session.h"

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <cerrno>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <functional>

#ifdef __ANDROID__
#include <android/log.h>
#define MW_AUDIO_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "MiswolfAudioEngine", __VA_ARGS__)
#else
#define MW_AUDIO_LOGW(...) ((void)0)
#endif

namespace miswolf {

namespace {

constexpr float kI16ToFloat = 1.0f / 32768.0f;
constexpr uint64_t kMaxSongSamples48k = static_cast<uint64_t>(kSampleRateHz) * 600u;  // 10 min
constexpr size_t kChunkReadSamples = 16384u;

int16_t clamp_float_to_i16(float x) noexcept {
    if (!std::isfinite(x)) {
        return 0;
    }
    const float clamped = std::clamp(x, -1.0f, 1.0f) * 32767.0f;
    return static_cast<int16_t>(std::clamp<int32_t>(static_cast<int32_t>(std::lrintf(clamped)),
                                                    -32768, 32767));
}

bool write_all_fd(int fd, const uint8_t* data, size_t len) noexcept {
    size_t written = 0u;
    while (written < len) {
        const ssize_t n = ::write(fd, data + written, len - written);
        if (n > 0) {
            written += static_cast<size_t>(n);
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            return false;
        }
    }
    return true;
}

void fsync_parent_dir(const std::string& path) noexcept {
    const size_t slash = path.find_last_of('/');
    const std::string dir = (slash == std::string::npos)
                                ? std::string(".")
                                : (slash == 0u ? std::string("/") : path.substr(0u, slash));
    UniqueFd dfd(::open(dir.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    if (dfd.valid()) {
        (void)::fsync(dfd.get());
    }
}

MwStatus atomic_write_file(const std::string& out_path, const uint8_t* data, size_t len) noexcept {
    if (out_path.empty() || (data == nullptr && len > 0u)) {
        return MW_ERR_INVALID_ARG;
    }
    std::string tmp_path = out_path + ".tmp.XXXXXX";
    const int raw_fd = ::mkstemp(tmp_path.data());
    if (raw_fd < 0) {
        return (errno == ENOSPC || errno == EDQUOT) ? MW_ERR_DISK_FULL : MW_ERR_IO_FAILED;
    }
    UniqueFd fd(raw_fd);
    (void)::fcntl(fd.get(), F_SETFD, FD_CLOEXEC);
    if (::fchmod(fd.get(), 0600) != 0) {
        fd.reset(-1);
        ::unlink(tmp_path.c_str());
        return MW_ERR_IO_FAILED;
    }
    if (len > 0u && !write_all_fd(fd.get(), data, len)) {
        const int err = errno;
        fd.reset(-1);
        ::unlink(tmp_path.c_str());
        return (err == ENOSPC || err == EDQUOT) ? MW_ERR_DISK_FULL : MW_ERR_IO_FAILED;
    }
    if (::fsync(fd.get()) != 0) {
        const int err = errno;
        fd.reset(-1);
        ::unlink(tmp_path.c_str());
        return (err == ENOSPC || err == EDQUOT) ? MW_ERR_DISK_FULL : MW_ERR_IO_FAILED;
    }
    fd.reset(-1);
    if (::rename(tmp_path.c_str(), out_path.c_str()) != 0) {
        const int err = errno;
        ::unlink(tmp_path.c_str());
        return (err == ENOSPC || err == EDQUOT) ? MW_ERR_DISK_FULL : MW_ERR_IO_FAILED;
    }
    fsync_parent_dir(out_path);
    return MW_OK;
}

class FilePcmReader final : public PcmReader {
public:
    FilePcmReader(UniqueFd fd, int32_t sample_format, size_t total_samples)
        : fd_(std::move(fd)), sample_format_(sample_format), total_samples_(total_samples) {}

    size_t read(float* dst, size_t max_samples) override {
        if (!fd_.valid() || dst == nullptr || max_samples == 0u || io_error_) {
            return 0u;
        }
        const size_t bytes_per_sample = (sample_format_ == 1) ? sizeof(int16_t) : sizeof(float);
        const size_t want_samples = std::min(max_samples, kChunkReadSamples);
        raw_buf_.resize(want_samples * bytes_per_sample);

        size_t bytes_read = 0u;
        while (bytes_read < raw_buf_.size()) {
            const ssize_t n = ::read(fd_.get(), raw_buf_.data() + bytes_read, raw_buf_.size() - bytes_read);
            if (n > 0) {
                bytes_read += static_cast<size_t>(n);
            } else if (n == 0) {
                break;
            } else if (errno == EINTR) {
                continue;
            } else {
                io_error_ = true;
                return 0u;
            }
        }

        const size_t got_samples = bytes_read / bytes_per_sample;
        if (sample_format_ == 1) {
            const auto* src = reinterpret_cast<const int16_t*>(raw_buf_.data());
            for (size_t i = 0; i < got_samples; ++i) {
                dst[i] = static_cast<float>(src[i]) * kI16ToFloat;
            }
        } else {
            const auto* src = reinterpret_cast<const float*>(raw_buf_.data());
            for (size_t i = 0; i < got_samples; ++i) {
                dst[i] = std::isfinite(src[i]) ? src[i] : 0.0f;
            }
        }
        return got_samples;
    }

    size_t total_samples_hint() const override { return total_samples_; }
    bool has_io_error() const noexcept { return io_error_; }

private:
    UniqueFd fd_;
    int32_t sample_format_ = 1;
    size_t total_samples_ = 0;
    std::vector<uint8_t> raw_buf_;
    bool io_error_ = false;
};

// Bounded-memory streaming reader: 44.1kHz stereo F32_LE -> phase-safe mono -> 48kHz float.
class Stereo44kToMono48kStreamReader {
public:
    MwStatus open(const std::string& path_44k,
                  double corr_lr,
                  const std::atomic<bool>* cancel_flag) {
        if (path_44k.empty() || !std::isfinite(corr_lr)) {
            return MW_ERR_INVALID_ARG;
        }
        fd_.reset(::open(path_44k.c_str(), O_RDONLY | O_CLOEXEC));
        if (!fd_.valid()) {
            return MW_ERR_IO_FAILED;
        }
        struct stat st{};
        if (::fstat(fd_.get(), &st) != 0 || st.st_size < 0) {
            return MW_ERR_IO_FAILED;
        }
        const uint64_t total_bytes = static_cast<uint64_t>(st.st_size);
        constexpr uint64_t kFrameBytes = 2u * sizeof(float);
        const uint64_t total_frames_44k = total_bytes / kFrameBytes;
        const uint64_t est_48k = (total_frames_44k * 160u + 146u) / 147u;
        if (est_48k > kMaxSongSamples48k) {
            return MW_ERR_SONG_TOO_LONG;
        }

        stereo_chunk_.resize(kChunkReadSamples * 2u);
        mono_chunk_.resize(kChunkReadSamples);
        corr_stats_ = StereoCorrelationStats{};
        if (corr_lr < -0.25) {
            // O(1)-memory pre-scan so dominant L/R channel remains constant across streamed chunks.
            while (true) {
                if (cancel_flag != nullptr && cancel_flag->load(std::memory_order_acquire)) {
                    return MW_ERR_CANCELLED;
                }
                size_t frames = 0u;
                const MwStatus rd_st = read_stereo_frames(&frames);
                if (rd_st != MW_OK) {
                    return rd_st;
                }
                if (frames == 0u) {
                    break;
                }
                corr_stats_.accumulate_interleaved(stereo_chunk_.data(), frames);
            }
            if (corr_stats_.sum_ll > 0.0 && corr_stats_.sum_rr > 0.0) {
                corr_stats_.sum_lr = corr_lr * std::sqrt(corr_stats_.sum_ll * corr_stats_.sum_rr);
            }
            if (::lseek(fd_.get(), 0, SEEK_SET) < 0) {
                return MW_ERR_IO_FAILED;
            }
        } else {
            corr_stats_.sum_ll = 1.0;
            corr_stats_.sum_rr = 1.0;
            corr_stats_.sum_lr = 1.0;
        }

        resampler_.init(PolyphaseResampler::Direction::k44100To48000);
        eof_ = false;
        return MW_OK;
    }

    MwStatus read_next_chunk(const std::atomic<bool>* cancel_flag,
                             std::vector<float>& out_48k,
                             bool* out_eof) {
        out_48k.clear();
        if (out_eof != nullptr) {
            *out_eof = false;
        }
        if (eof_) {
            if (out_eof != nullptr) {
                *out_eof = true;
            }
            return MW_OK;
        }
        if (cancel_flag != nullptr && cancel_flag->load(std::memory_order_acquire)) {
            return MW_ERR_CANCELLED;
        }
        size_t frames = 0u;
        const MwStatus rd_st = read_stereo_frames(&frames);
        if (rd_st != MW_OK) {
            return rd_st;
        }
        if (frames == 0u) {
            resampler_.flush(out_48k);
            eof_ = true;
            if (out_eof != nullptr) {
                *out_eof = true;
            }
            return MW_OK;
        }
        for (size_t i = 0u; i < frames * 2u; ++i) {
            if (!std::isfinite(stereo_chunk_[i])) {
                stereo_chunk_[i] = 0.0f;
            }
        }
        downmix_stereo_to_mono(stereo_chunk_.data(), frames, corr_stats_, mono_chunk_.data());
        resampler_.process(mono_chunk_.data(), frames, out_48k);
        return MW_OK;
    }

private:
    MwStatus read_stereo_frames(size_t* out_frames) {
        constexpr size_t kFrameBytes = 2u * sizeof(float);
        size_t bytes_read = 0u;
        const size_t max_bytes = stereo_chunk_.size() * sizeof(float);
        while (bytes_read < max_bytes) {
            const ssize_t n = ::read(fd_.get(),
                                     reinterpret_cast<uint8_t*>(stereo_chunk_.data()) + bytes_read,
                                     max_bytes - bytes_read);
            if (n > 0) {
                bytes_read += static_cast<size_t>(n);
            } else if (n == 0) {
                break;
            } else if (errno == EINTR) {
                continue;
            } else {
                return MW_ERR_IO_FAILED;
            }
        }
        *out_frames = bytes_read / kFrameBytes;
        return MW_OK;
    }

    UniqueFd fd_;
    StereoCorrelationStats corr_stats_{};
    PolyphaseResampler resampler_;
    std::vector<float> stereo_chunk_;
    std::vector<float> mono_chunk_;
    bool eof_ = false;
};

MwStatus write_float_stream_as_i16_atomic(
    const std::string& out_path,
    bool apply_limiter,
    const std::function<MwStatus(const std::function<MwStatus(const float*, size_t)>&)>& producer) {
    if (out_path.empty() || !producer) {
        return MW_ERR_INVALID_ARG;
    }
    std::string tmp_path = out_path + ".tmp.XXXXXX";
    const int raw_fd = ::mkstemp(tmp_path.data());
    if (raw_fd < 0) {
        return (errno == ENOSPC || errno == EDQUOT) ? MW_ERR_DISK_FULL : MW_ERR_IO_FAILED;
    }
    struct TempFileGuard {
        std::string path;
        bool committed = false;
        ~TempFileGuard() noexcept {
            if (!committed && !path.empty()) {
                ::unlink(path.c_str());
            }
        }
    } tmp_guard{tmp_path, false};

    UniqueFd fd(raw_fd);
    (void)::fcntl(fd.get(), F_SETFD, FD_CLOEXEC);
    if (::fchmod(fd.get(), 0600) != 0) {
        fd.reset(-1);
        return MW_ERR_IO_FAILED;
    }

    std::vector<int16_t> chunk_i16(16384u);
    auto write_chunk = [&](const float* data, size_t count) -> MwStatus {
        size_t pos = 0u;
        while (pos < count) {
            const size_t n = std::min(chunk_i16.size(), count - pos);
            for (size_t i = 0u; i < n; ++i) {
                const float x = apply_limiter ? soft_knee_limiter_minus1dbfs(data[pos + i]) : data[pos + i];
                chunk_i16[i] = clamp_float_to_i16(x);
            }
            if (!write_all_fd(fd.get(),
                              reinterpret_cast<const uint8_t*>(chunk_i16.data()),
                              n * sizeof(int16_t))) {
                const int err = errno;
                return (err == ENOSPC || err == EDQUOT) ? MW_ERR_DISK_FULL : MW_ERR_IO_FAILED;
            }
            pos += n;
        }
        return MW_OK;
    };

    const MwStatus prod_st = producer(write_chunk);
    if (prod_st != MW_OK) {
        fd.reset(-1);
        ::unlink(tmp_path.c_str());
        return prod_st;
    }
    if (::fsync(fd.get()) != 0) {
        const int err = errno;
        fd.reset(-1);
        ::unlink(tmp_path.c_str());
        return (err == ENOSPC || err == EDQUOT) ? MW_ERR_DISK_FULL : MW_ERR_IO_FAILED;
    }
    fd.reset(-1);
    if (::rename(tmp_path.c_str(), out_path.c_str()) != 0) {
        const int err = errno;
        return (err == ENOSPC || err == EDQUOT) ? MW_ERR_DISK_FULL : MW_ERR_IO_FAILED;
    }
    tmp_guard.committed = true;
    fsync_parent_dir(out_path);
    return MW_OK;
}

}  // namespace

#ifndef __ANDROID__
std::unique_ptr<IAudioBackend> create_default_audio_backend() {
    return std::make_unique<MockAudioBackend>();
}
#endif

// ---------------------------------------------------------------------------
// JobRegistry
// ---------------------------------------------------------------------------

JobRegistry& JobRegistry::global() noexcept {
    static JobRegistry instance;
    return instance;
}

void JobRegistry::evict_if_needed_locked() {
    while (entries_.size() >= kMaxEntries && !order_.empty()) {
        bool evicted = false;
        for (auto it = order_.begin(); it != order_.end(); ++it) {
            const auto map_it = entries_.find(*it);
            if (map_it == entries_.end()) {
                order_.erase(it);
                evicted = true;
                break;
            }
            if (map_it->second.finished || map_it->second.tombstone) {
                entries_.erase(map_it);
                order_.erase(it);
                evicted = true;
                break;
            }
        }
        if (!evicted) {
            break;
        }
    }
}

MwStatus JobRegistry::begin_job(uint64_t job_id, Lease* out_lease) {
    if (job_id == 0u || out_lease == nullptr) {
        return MW_ERR_INVALID_ARG;
    }
    std::lock_guard<std::mutex> lock(mu_);
    const auto it = entries_.find(job_id);
    if (it != entries_.end()) {
        if (it->second.tombstone ||
            (it->second.cancel_flag != nullptr &&
             it->second.cancel_flag->load(std::memory_order_acquire))) {
            it->second.tombstone = false;
            it->second.finished = true;
            return MW_ERR_CANCELLED;
        }
        if (!it->second.finished) {
            return MW_ERR_INVALID_STATE;
        }
        entries_.erase(it);
        order_.erase(std::remove(order_.begin(), order_.end(), job_id), order_.end());
    }

    evict_if_needed_locked();
    if (entries_.size() >= kMaxEntries) {
        return MW_ERR_INVALID_STATE;
    }

    Entry entry{};
    entry.cancel_flag = std::make_shared<std::atomic<bool>>(false);
    entry.progress_pct = std::make_shared<std::atomic<int32_t>>(0);
    entry.tombstone = false;
    entry.finished = false;

    entries_[job_id] = entry;
    order_.push_back(job_id);

    out_lease->finish(false);
    out_lease->registry = this;
    out_lease->job_id = job_id;
    out_lease->cancel_flag = entry.cancel_flag;
    out_lease->progress_pct = entry.progress_pct;
    out_lease->active = true;
    return MW_OK;
}

void JobRegistry::cancel_job(uint64_t job_id) {
    if (job_id == 0u) {
        return;
    }
    std::lock_guard<std::mutex> lock(mu_);
    const auto it = entries_.find(job_id);
    if (it != entries_.end()) {
        if (it->second.cancel_flag != nullptr) {
            it->second.cancel_flag->store(true, std::memory_order_release);
        }
        return;
    }
    // Lost-Cancel tombstone (DD-1 §4.1): record cancel before begin_job arrives.
    evict_if_needed_locked();
    Entry tomb{};
    tomb.cancel_flag = std::make_shared<std::atomic<bool>>(true);
    tomb.progress_pct = std::make_shared<std::atomic<int32_t>>(0);
    tomb.tombstone = true;
    tomb.finished = true;
    entries_[job_id] = std::move(tomb);
    order_.push_back(job_id);
}

int32_t JobRegistry::get_progress(uint64_t job_id) const {
    if (job_id == 0u) {
        return -1;
    }
    std::lock_guard<std::mutex> lock(mu_);
    const auto it = entries_.find(job_id);
    if (it == entries_.end() || it->second.progress_pct == nullptr) {
        return -1;
    }
    return std::clamp<int32_t>(it->second.progress_pct->load(std::memory_order_acquire), 0, 100);
}

void JobRegistry::finish_job(uint64_t job_id, bool completed_ok) noexcept {
    std::lock_guard<std::mutex> lock(mu_);
    const auto it = entries_.find(job_id);
    if (it == entries_.end()) {
        return;
    }
    if (completed_ok && it->second.progress_pct != nullptr) {
        it->second.progress_pct->store(100, std::memory_order_release);
    }
    it->second.finished = true;
}

// ---------------------------------------------------------------------------
// Offline Jobs (DD-1 §4.3)
// ---------------------------------------------------------------------------

MwStatus build_ref_features_bin(uint64_t job_id,
                                const std::string& vocal_pcm_path,
                                int32_t sample_format,
                                int32_t source_type,
                                const std::string& out_bin_path) {
    if (job_id == 0u || vocal_pcm_path.empty() || out_bin_path.empty() ||
        (sample_format != 1 && sample_format != 2) ||
        (source_type != MW_SOURCE_UMXHQ_VOCALS && source_type != MW_SOURCE_HTDEMUCS_VOCALS)) {
        return MW_ERR_INVALID_ARG;
    }

    JobRegistry::Lease lease;
    const MwStatus lease_st = JobRegistry::global().begin_job(job_id, &lease);
    if (lease_st != MW_OK) {
        return lease_st;
    }

    UniqueFd fd(::open(vocal_pcm_path.c_str(), O_RDONLY | O_CLOEXEC));
    if (!fd.valid()) {
        return MW_ERR_IO_FAILED;
    }
    struct stat st{};
    if (::fstat(fd.get(), &st) != 0 || st.st_size < 0) {
        return MW_ERR_IO_FAILED;
    }
    const size_t bytes_per_sample = (sample_format == 1) ? sizeof(int16_t) : sizeof(float);
    const uint64_t total_samples = static_cast<uint64_t>(st.st_size) / bytes_per_sample;
    if (total_samples > kMaxSongSamples48k) {
        return MW_ERR_SONG_TOO_LONG;
    }

    FilePcmReader reader(std::move(fd), sample_format, static_cast<size_t>(total_samples));
    ExtractConfig cfg{};
    cfg.source_type = static_cast<uint8_t>(source_type);
    cfg.noise_floor_dbfs = -75.0f;
    cfg.agc_suspected = false;

    OfflineFeatureExtractor extractor;
    ExtractedFeaturesNative feat{};
    const MwStatus ext_st = extractor.extract_streaming(
        reader, cfg, lease.cancel_flag.get(), lease.progress_pct.get(), &feat);
    if (reader.has_io_error()) {
        return MW_ERR_IO_FAILED;
    }
    if (ext_st != MW_OK) {
        return ext_st;
    }

    const size_t bin_size = kDirectBufferCapacityBytes;
    std::vector<uint8_t> buf(bin_size);
    size_t written = 0u;
    const MwStatus ser_st = RefFeaturesSerializer::write_v2(feat, buf.data(), buf.size(), &written, true);
    if (ser_st != MW_OK) {
        return ser_st;
    }

    const MwStatus io_st = atomic_write_file(out_bin_path, buf.data(), written);
    if (io_st != MW_OK) {
        return io_st;
    }
    lease.finish(true);
    return MW_OK;
}

MwStatus finalize_separated_stems(uint64_t job_id,
                                  const std::string& orig_44k_path,
                                  const std::string& vocals_44k_path,
                                  const std::string& no_vocals_44k_path,
                                  int32_t source_type,
                                  double corr_lr,
                                  const std::string& out_dir_path,
                                  int64_t* out_total_samples_48k) {
    if (job_id == 0u || vocals_44k_path.empty() || out_dir_path.empty() ||
        out_total_samples_48k == nullptr ||
        (no_vocals_44k_path.empty() && orig_44k_path.empty()) ||
        (source_type != MW_SOURCE_UMXHQ_VOCALS && source_type != MW_SOURCE_HTDEMUCS_VOCALS) ||
        !std::isfinite(corr_lr)) {
        return MW_ERR_INVALID_ARG;
    }
    *out_total_samples_48k = 0;

    JobRegistry::Lease lease;
    const MwStatus lease_st = JobRegistry::global().begin_job(job_id, &lease);
    if (lease_st != MW_OK) {
        return lease_st;
    }

    // Stream vocals 44.1kHz -> 48kHz directly into ref_vocal.pcm without full-song buffering.
    size_t vocal_total_samples = 0u;
    const std::string ref_vocal_out = out_dir_path + "/ref_vocal.pcm";
    MwStatus st = write_float_stream_as_i16_atomic(
        ref_vocal_out,
        false,
        [&](const std::function<MwStatus(const float*, size_t)>& emit) -> MwStatus {
            Stereo44kToMono48kStreamReader vocal_reader;
            MwStatus rd_st = vocal_reader.open(vocals_44k_path, corr_lr, lease.cancel_flag.get());
            if (rd_st != MW_OK) {
                return rd_st;
            }
            std::vector<float> chunk_48k;
            chunk_48k.reserve((kChunkReadSamples * 160u) / 147u + 128u);
            bool eof = false;
            while (!eof) {
                rd_st = vocal_reader.read_next_chunk(lease.cancel_flag.get(), chunk_48k, &eof);
                if (rd_st != MW_OK) {
                    return rd_st;
                }
                if (!chunk_48k.empty()) {
                    const MwStatus em_st = emit(chunk_48k.data(), chunk_48k.size());
                    if (em_st != MW_OK) {
                        return em_st;
                    }
                    vocal_total_samples += chunk_48k.size();
                }
            }
            return MW_OK;
        });
    if (st != MW_OK) {
        return st;
    }
    lease.progress_pct->store(50, std::memory_order_release);

    const std::string inst_out = out_dir_path + "/inst.pcm";
    if (!no_vocals_44k_path.empty()) {
        // Stream htdemucs no_vocals 44.1kHz -> 48kHz directly into inst.pcm with -1 dBFS limiter.
        st = write_float_stream_as_i16_atomic(
            inst_out,
            true,
            [&](const std::function<MwStatus(const float*, size_t)>& emit) -> MwStatus {
                Stereo44kToMono48kStreamReader inst_reader;
                MwStatus rd_st = inst_reader.open(no_vocals_44k_path, corr_lr, lease.cancel_flag.get());
                if (rd_st != MW_OK) {
                    return rd_st;
                }
                std::vector<float> chunk_48k;
                chunk_48k.reserve((kChunkReadSamples * 160u) / 147u + 128u);
                bool eof = false;
                while (!eof) {
                    rd_st = inst_reader.read_next_chunk(lease.cancel_flag.get(), chunk_48k, &eof);
                    if (rd_st != MW_OK) {
                        return rd_st;
                    }
                    if (!chunk_48k.empty()) {
                        const MwStatus em_st = emit(chunk_48k.data(), chunk_48k.size());
                        if (em_st != MW_OK) {
                            return em_st;
                        }
                    }
                }
                return MW_OK;
            });
        lease.progress_pct->store(85, std::memory_order_release);
        if (st != MW_OK) {
            return st;
        }
    } else {
        // umxhq fallback: stream orig & vocal 44.1kHz -> 48kHz in lockstep through stateful VocalSubtractor.
        st = write_float_stream_as_i16_atomic(
            inst_out,
            false,
            [&](const std::function<MwStatus(const float*, size_t)>& emit) -> MwStatus {
                Stereo44kToMono48kStreamReader orig_reader;
                MwStatus rd_st = orig_reader.open(orig_44k_path, corr_lr, lease.cancel_flag.get());
                if (rd_st != MW_OK) {
                    return rd_st;
                }
                Stereo44kToMono48kStreamReader vocal_reader;
                rd_st = vocal_reader.open(vocals_44k_path, corr_lr, lease.cancel_flag.get());
                if (rd_st != MW_OK) {
                    return rd_st;
                }

                VocalSubtractor subtractor;
                subtractor.begin_stream();
                MwStatus stream_st = MW_OK;
                auto sink = [&](const float* chunk, size_t len) -> bool {
                    if (lease.cancel_flag->load(std::memory_order_acquire)) {
                        stream_st = MW_ERR_CANCELLED;
                        return false;
                    }
                    stream_st = emit(chunk, len);
                    return stream_st == MW_OK;
                };

                std::vector<float> orig_fifo;
                std::vector<float> vocal_fifo;
                std::vector<float> tmp_chunk;
                tmp_chunk.reserve((kChunkReadSamples * 160u) / 147u + 128u);
                bool orig_eof = false;
                bool vocal_eof = false;

                while (true) {
                    if (orig_fifo.empty() && !orig_eof) {
                        rd_st = orig_reader.read_next_chunk(lease.cancel_flag.get(), tmp_chunk, &orig_eof);
                        if (rd_st != MW_OK) {
                            return rd_st;
                        }
                        orig_fifo.insert(orig_fifo.end(), tmp_chunk.begin(), tmp_chunk.end());
                    }
                    if (vocal_fifo.empty() && !vocal_eof) {
                        rd_st = vocal_reader.read_next_chunk(lease.cancel_flag.get(), tmp_chunk, &vocal_eof);
                        if (rd_st != MW_OK) {
                            return rd_st;
                        }
                        vocal_fifo.insert(vocal_fifo.end(), tmp_chunk.begin(), tmp_chunk.end());
                    }
                    const size_t avail = std::min(orig_fifo.size(), vocal_fifo.size());
                    if (avail == 0u) {
                        if (orig_eof || vocal_eof) {
                            break;
                        }
                        continue;
                    }
                    if (!subtractor.push_stream(orig_fifo.data(), vocal_fifo.data(), avail, sink)) {
                        return stream_st != MW_OK ? stream_st : MW_ERR_IO_FAILED;
                    }
                    orig_fifo.erase(orig_fifo.begin(), orig_fifo.begin() + static_cast<std::ptrdiff_t>(avail));
                    vocal_fifo.erase(vocal_fifo.begin(), vocal_fifo.begin() + static_cast<std::ptrdiff_t>(avail));
                }

                if (!subtractor.finish_stream(sink)) {
                    return stream_st != MW_OK ? stream_st : MW_ERR_IO_FAILED;
                }
                return MW_OK;
            });
        lease.progress_pct->store(85, std::memory_order_release);
        if (st != MW_OK) {
            return st;
        }
    }

    *out_total_samples_48k = static_cast<int64_t>(vocal_total_samples);
    lease.finish(true);
    return MW_OK;
}

MwStatus extract_user_take_features_offline(uint64_t job_id,
                                            const std::string& user_pcm_path,
                                            float noise_floor_dbfs,
                                            bool agc_suspected,
                                            uint8_t* out_direct_buf,
                                            size_t out_buf_cap,
                                            int32_t* out_written_bytes) {
    if (job_id == 0u || user_pcm_path.empty() || out_direct_buf == nullptr ||
        out_written_bytes == nullptr || !std::isfinite(noise_floor_dbfs)) {
        return MW_ERR_INVALID_ARG;
    }
    *out_written_bytes = 0;

    JobRegistry::Lease lease;
    const MwStatus lease_st = JobRegistry::global().begin_job(job_id, &lease);
    if (lease_st != MW_OK) {
        return lease_st;
    }

    UniqueFd fd(::open(user_pcm_path.c_str(), O_RDONLY | O_CLOEXEC));
    if (!fd.valid()) {
        return MW_ERR_IO_FAILED;
    }
    struct stat st{};
    if (::fstat(fd.get(), &st) != 0 || st.st_size < 0) {
        return MW_ERR_IO_FAILED;
    }
    const uint64_t total_samples = static_cast<uint64_t>(st.st_size) / sizeof(int16_t);
    if (total_samples > kMaxSongSamples48k) {
        return MW_ERR_SONG_TOO_LONG;
    }

    FilePcmReader reader(std::move(fd), 1, static_cast<size_t>(total_samples));
    ExtractConfig cfg{};
    cfg.source_type = MW_SOURCE_USER_TAKE;
    cfg.noise_floor_dbfs = noise_floor_dbfs;
    cfg.agc_suspected = agc_suspected;

    OfflineFeatureExtractor extractor;
    ExtractedFeaturesNative feat{};
    const MwStatus ext_st = extractor.extract_streaming(
        reader, cfg, lease.cancel_flag.get(), lease.progress_pct.get(), &feat);
    if (reader.has_io_error()) {
        return MW_ERR_IO_FAILED;
    }
    if (ext_st != MW_OK) {
        return ext_st;
    }

    size_t written = 0u;
    const MwStatus ser_st = RefFeaturesSerializer::write_v2(
        feat, out_direct_buf, out_buf_cap, &written, false);
    if (ser_st != MW_OK) {
        return ser_st;
    }
    *out_written_bytes = static_cast<int32_t>(written);
    lease.finish(true);
    return MW_OK;
}

// ---------------------------------------------------------------------------
// AudioEngineSession
// ---------------------------------------------------------------------------

void AudioEngineSession::ErrorCallbackAdapter::on_audio_error(uint64_t stream_generation,
                                                              int32_t error_code) noexcept {
    if (auto owner = owner_.lock()) {
        owner->on_backend_error(stream_generation, error_code);
    }
}

AudioEngineSession::AudioEngineSession(int32_t sample_rate_hint,
                                       std::unique_ptr<IAudioBackend> backend)
    : sample_rate_hint_(sample_rate_hint > 0 ? sample_rate_hint : kDefaultAudioSampleRateHz),
      backend_(backend ? std::move(backend) : create_default_audio_backend()),
      hop_ring_2048_(kFrameSizeSamples, 0.0f),
      io_write_buf_(kIoWriteBufferBytes, 0u) {
    frame_frontend_.init();
    pitch_tracker_.init(false);
    input_resampler_.init(PolyphaseResampler::Direction::k44100To48000);
    resampled_48k_buf_.reserve(1024u * 6u + 32u);
}

AudioEngineSession::~AudioEngineSession() {
    // DD-3 §2.2: Destructor must NOT implicitly join() threads.
    // Callers (HandleTable::destroy / tests) must call shutdown() beforehand.
}

MwStatus AudioEngineSession::init() {
    if (backend_ == nullptr) {
        return MW_ERR_AUDIO_OPEN_FAILED;
    }
    control_thread_ = std::thread(&AudioEngineSession::control_thread_main, this);
    dsp_thread_ = std::thread(&AudioEngineSession::dsp_worker_thread_main, this);
    io_thread_ = std::thread(&AudioEngineSession::io_thread_main, this);
    return MW_OK;
}

void AudioEngineSession::shutdown() noexcept {
    if (shutdown_started_.exchange(true, std::memory_order_acq_rel)) {
        return;
    }

    // 1. Stop ControlThread first (closes backend and stops active session cleanly).
    {
        std::lock_guard<std::mutex> lock(cmd_mu_);
        accepting_commands_ = false;
        Command cmd{};
        cmd.type = CmdType::Shutdown;
        cmd_queue_.push_back(std::move(cmd));
    }
    cmd_cv_.notify_one();
    if (control_thread_.joinable()) {
        control_thread_.join();
    }

    // 2. Stop DspWorkerThread.
    worker_stop_.store(true, std::memory_order_release);
    dsp_cv_.notify_all();
    if (dsp_thread_.joinable()) {
        dsp_thread_.join();
    }

    // 3. Stop IoThread last (flushes remaining user.pcm buffer).
    io_stop_.store(true, std::memory_order_release);
    if (io_thread_.joinable()) {
        io_thread_.join();
    }
}

MwStatus AudioEngineSession::submit_sync(Command cmd, std::shared_ptr<CommandResult>* out_result) {
    auto res = std::make_shared<CommandResult>();
    cmd.result = res;
    {
        std::lock_guard<std::mutex> lock(cmd_mu_);
        if (!accepting_commands_) {
            return MW_ERR_INVALID_STATE;
        }
        cmd_queue_.push_back(std::move(cmd));
    }
    cmd_cv_.notify_one();

    std::unique_lock<std::mutex> rlock(res->mu);
    res->cv.wait(rlock, [&res]() { return res->done; });
    if (out_result != nullptr) {
        *out_result = res;
    }
    return res->status;
}

void AudioEngineSession::submit_async(Command cmd) noexcept {
    try {
        {
            std::lock_guard<std::mutex> lock(cmd_mu_);
            cmd_queue_.push_back(std::move(cmd));
        }
        cmd_cv_.notify_one();
    } catch (...) {
        // noexcept safety boundary for RT/error callback notifications.
    }
}

void AudioEngineSession::on_audio_input(const int16_t* mono_pcm, int32_t num_frames) noexcept {
    if (mono_pcm == nullptr || num_frames <= 0) {
        return;
    }
    recording_spsc_.push_samples(mono_pcm, static_cast<size_t>(num_frames));
}

void AudioEngineSession::on_audio_output(int16_t* stereo_lr, int32_t num_frames) noexcept {
    if (stereo_lr == nullptr || num_frames <= 0) {
        return;
    }
    if (playback_active_.load(std::memory_order_acquire)) {
        mixer_.render_stereo_i16(stereo_lr, num_frames);
    } else {
        std::memset(stereo_lr, 0, static_cast<size_t>(num_frames) * 2u * sizeof(int16_t));
    }
    if (metronome_active_.load(std::memory_order_acquire)) {
        metronome_.render_add_stereo_i16(stereo_lr, num_frames);
    }
}

void AudioEngineSession::on_backend_error(uint64_t stream_generation, int32_t error_code) noexcept {
    if (stream_generation != stream_generation_.load(std::memory_order_acquire)) {
        return;
    }
    Command cmd{};
    cmd.type = CmdType::InternalBackendError;
    cmd.i32_a = error_code;
    cmd.i64_a = static_cast<int64_t>(stream_generation);
    submit_async(std::move(cmd));
}

MwStatus AudioEngineSession::apply_calibration(float noise_floor_dbfs, int64_t latency_offset_samples) {
    if (!std::isfinite(noise_floor_dbfs) || noise_floor_dbfs < -120.0f || noise_floor_dbfs > 0.0f ||
        latency_offset_samples < kLatencyOffsetMin || latency_offset_samples > kLatencyOffsetMax) {
        return MW_ERR_INVALID_ARG;
    }
    Command cmd{};
    cmd.type = CmdType::ApplyCalibration;
    cmd.f_a = noise_floor_dbfs;
    cmd.i64_a = latency_offset_samples;
    return submit_sync(std::move(cmd));
}

MwStatus AudioEngineSession::run_calibration_phase(int32_t phase, float out_metrics[11]) {
    if (out_metrics == nullptr || phase < 1 || phase > 4) {
        return MW_ERR_INVALID_ARG;
    }
    Command cmd{};
    cmd.type = CmdType::RunCalibrationPhase;
    cmd.i32_a = phase;
    std::shared_ptr<CommandResult> res;
    const MwStatus st = submit_sync(std::move(cmd), &res);
    if (res != nullptr) {
        std::memcpy(out_metrics, res->cal_metrics.data(), 11u * sizeof(float));
    }
    return st;
}

MwStatus AudioEngineSession::run_calibration_phase_on_control(int32_t phase, float out_metrics[11]) {
    if (session_state() != SessionState::Idle) {
        return MW_ERR_INVALID_STATE;
    }

    const auto cphase = static_cast<CalibrationPhase>(phase);
    size_t target_samples = 0u;
    if (cphase == CalibrationPhase::SILENCE_NOISE_FLOOR) {
        target_samples = kCalibrationNoiseFloorSamples;
    } else if (cphase == CalibrationPhase::LATENCY_LOOPBACK) {
        target_samples = kCalibrationLoopbackPreRollSamples + kCalibrationLoopbackWindowSamples;
    } else {
        target_samples = kCalibrationBaselineSamples;
    }

    std::vector<float> chirp_ref;
    if (cphase == CalibrationPhase::LATENCY_LOOPBACK) {
        chirp_ref.resize(kCalibrationChirpSamples, 0.0f);
        const MwStatus cg = generate_phase2_chirp(chirp_ref.data(), chirp_ref.size());
        if (cg != MW_OK) {
            return cg;
        }
        std::vector<int16_t> chirp_play(kCalibrationLoopbackPreRollSamples + kCalibrationChirpSamples, 0);
        for (size_t i = 0; i < chirp_ref.size(); ++i) {
            chirp_play[kCalibrationLoopbackPreRollSamples + i] = clamp_float_to_i16(chirp_ref[i]);
        }
        mixer_.close_all();
        mixer_.open_track_memory(PlaybackMixer::kRef, std::move(chirp_play), 0);
        mixer_.set_track_gains(1.0f, 0.0f, 0.0f);
        mixer_.set_rms_match_enabled(false);
        mixer_.set_lr_split(false);
        mixer_.request_seek(0);
        mixer_.service_io();
    }

    recording_spsc_.reset();
    session_state_.store(static_cast<uint8_t>(SessionState::Prepared), std::memory_order_release);
    active_mode_.store(static_cast<uint8_t>(ActiveMode::Calibration), std::memory_order_release);

    const uint64_t gen = stream_generation_.fetch_add(1u, std::memory_order_acq_rel) + 1u;
    AudioStreamConfig cfg{};
    cfg.sample_rate_hz = kDefaultAudioSampleRateHz;
    cfg.input_channels = 1;
    cfg.output_channels = 2;
    cfg.enable_input = true;
    cfg.enable_output = (cphase == CalibrationPhase::LATENCY_LOOPBACK);
    cfg.stream_generation = gen;

    auto err_cb = std::make_shared<ErrorCallbackAdapter>(weak_from_this());
    int32_t open_st = backend_->open(cfg, this, cfg.enable_output ? this : nullptr, err_cb);
    if (open_st != MW_OK) {
        mixer_.close_all();
        session_state_.store(static_cast<uint8_t>(SessionState::Idle), std::memory_order_release);
        active_mode_.store(static_cast<uint8_t>(ActiveMode::None), std::memory_order_release);
        return static_cast<MwStatus>(open_st);
    }

    const int32_t actual_in_sr = backend_->actual_input_sample_rate();
    const int32_t actual_out_sr = cfg.enable_output ? backend_->actual_output_sample_rate() : kDefaultAudioSampleRateHz;
    if (actual_in_sr < 8000 || actual_in_sr > 192000 ||
        (cfg.enable_output &&
         (actual_in_sr != kDefaultAudioSampleRateHz || actual_out_sr != kDefaultAudioSampleRateHz))) {
        MW_AUDIO_LOGW("Calibration SR mismatch: req=%d in=%d out=%d enable_out=%d",
                      kDefaultAudioSampleRateHz, actual_in_sr, actual_out_sr,
                      cfg.enable_output ? 1 : 0);
        backend_->close();
        mixer_.close_all();
        session_state_.store(static_cast<uint8_t>(SessionState::Idle), std::memory_order_release);
        active_mode_.store(static_cast<uint8_t>(ActiveMode::None), std::memory_order_release);
        return MW_ERR_AUDIO_OPEN_FAILED;
    }

    playback_active_.store(cfg.enable_output, std::memory_order_release);
    int32_t start_st = backend_->start();
    if (start_st != MW_OK) {
        playback_active_.store(false, std::memory_order_release);
        backend_->close();
        mixer_.close_all();
        session_state_.store(static_cast<uint8_t>(SessionState::Idle), std::memory_order_release);
        active_mode_.store(static_cast<uint8_t>(ActiveMode::None), std::memory_order_release);
        return static_cast<MwStatus>(start_st);
    }

    session_state_.store(static_cast<uint8_t>(SessionState::Running), std::memory_order_release);

    const size_t capture_target_samples =
        (actual_in_sr == kDefaultAudioSampleRateHz)
            ? target_samples
            : static_cast<size_t>(std::ceil(static_cast<double>(target_samples) *
                                            static_cast<double>(actual_in_sr) /
                                            static_cast<double>(kDefaultAudioSampleRateHz)));

    // Collect capture_target_samples from recording_spsc_ with a generous timeout.
    std::vector<float> captured;
    captured.reserve(capture_target_samples);
    std::array<int16_t, 2048> tmp_i16{};
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(8);
    bool timed_out = false;

    while (captured.size() < capture_target_samples &&
           !shutdown_started_.load(std::memory_order_acquire) &&
           backend_->is_running()) {
        const size_t want = std::min(tmp_i16.size(), capture_target_samples - captured.size());
        const size_t got = recording_spsc_.pop_samples(tmp_i16.data(), want);
        if (got > 0u) {
            for (size_t i = 0; i < got; ++i) {
                captured.push_back(static_cast<float>(tmp_i16[i]) * kI16ToFloat);
            }
        } else {
            if (std::chrono::steady_clock::now() >= deadline) {
                timed_out = true;
                break;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(2));
        }
    }

    playback_active_.store(false, std::memory_order_release);
    backend_->stop();
    backend_->close();
    mixer_.close_all();
    session_state_.store(static_cast<uint8_t>(SessionState::Idle), std::memory_order_release);
    active_mode_.store(static_cast<uint8_t>(ActiveMode::None), std::memory_order_release);

    if (shutdown_started_.load(std::memory_order_acquire)) {
        return MW_ERR_CANCELLED;
    }
    if (captured.size() < capture_target_samples) {
        return timed_out ? MW_ERR_AUDIO_TIMEOUT : MW_ERR_AUDIO_DISCONNECTED;
    }

    std::vector<float> analysis_48k;
    const float* analysis_ptr = captured.data();
    size_t analysis_len = captured.size();
    if (actual_in_sr != kDefaultAudioSampleRateHz && !captured.empty()) {
        analysis_48k.resize(target_samples);
        const double ratio = static_cast<double>(actual_in_sr) / static_cast<double>(kDefaultAudioSampleRateHz);
        const size_t max_idx = captured.size() - 1u;
        for (size_t i = 0; i < target_samples; ++i) {
            const double src_pos = static_cast<double>(i) * ratio;
            const size_t idx0 = std::min(static_cast<size_t>(src_pos), max_idx);
            const size_t idx1 = std::min(idx0 + 1u, max_idx);
            const double frac = src_pos - static_cast<double>(idx0);
            analysis_48k[i] = static_cast<float>(
                static_cast<double>(captured[idx0]) * (1.0 - frac) +
                static_cast<double>(captured[idx1]) * frac);
        }
        analysis_ptr = analysis_48k.data();
        analysis_len = analysis_48k.size();
    }

    CalibrationMetrics metrics{};
    MwStatus st = MW_OK;
    if (cphase == CalibrationPhase::SILENCE_NOISE_FLOOR) {
        st = analyze_phase1_noise_floor(analysis_ptr, analysis_len, &metrics);
    } else if (cphase == CalibrationPhase::LATENCY_LOOPBACK) {
        st = analyze_phase2_latency_gcc_phat(
            chirp_ref.data(),
            chirp_ref.size(),
            analysis_ptr + kCalibrationLoopbackPreRollSamples,
            kCalibrationLoopbackWindowSamples,
            &metrics);
    } else {
        st = analyze_phase34_voice_baseline(
            analysis_ptr, analysis_len, cphase, noise_floor_dbfs_, &metrics);
    }
    metrics.to_array(out_metrics);
    return st;
}

MwStatus AudioEngineSession::start_metronome_preview(float bpm) {
    if (!std::isfinite(bpm) || bpm < 40.0f || bpm > 240.0f) {
        return MW_ERR_INVALID_ARG;
    }
    Command cmd{};
    cmd.type = CmdType::StartMetronomePreview;
    cmd.f_a = bpm;
    return submit_sync(std::move(cmd));
}

int32_t AudioEngineSession::poll_engine_event(int32_t* out_event) noexcept {
    if (out_event == nullptr) {
        return MW_ERR_INVALID_ARG;
    }
    int32_t ev = 0;
    if (event_queue_.pop(&ev)) {
        *out_event = ev;
        return 1;
    }
    return 0;
}

MwStatus AudioEngineSession::start_solo(const std::string& out_user_pcm_path) {
    if (out_user_pcm_path.empty()) {
        return MW_ERR_INVALID_ARG;
    }
    Command cmd{};
    cmd.type = CmdType::StartSolo;
    cmd.path_c = out_user_pcm_path;
    return submit_sync(std::move(cmd));
}

MwStatus AudioEngineSession::start_karaoke(const std::string& inst_pcm_path,
                                           const std::string& ref_vocal_pcm_path,
                                           const std::string& out_user_pcm_path,
                                           int64_t start_media_frame) {
    if (inst_pcm_path.empty() || out_user_pcm_path.empty() || start_media_frame < 0) {
        return MW_ERR_INVALID_ARG;
    }
    Command cmd{};
    cmd.type = CmdType::StartKaraoke;
    cmd.path_a = inst_pcm_path;
    cmd.path_b = ref_vocal_pcm_path;
    cmd.path_c = out_user_pcm_path;
    cmd.i64_a = start_media_frame;
    return submit_sync(std::move(cmd));
}

MwStatus AudioEngineSession::stop_and_finalize(int64_t out_counts[4], float out_ratios[6]) {
    if (out_counts == nullptr || out_ratios == nullptr) {
        return MW_ERR_INVALID_ARG;
    }
    Command cmd{};
    cmd.type = CmdType::StopAndFinalize;
    std::shared_ptr<CommandResult> res;
    const MwStatus st = submit_sync(std::move(cmd), &res);
    if (res != nullptr) {
        std::memcpy(out_counts, res->counts.data(), 4u * sizeof(int64_t));
        std::memcpy(out_ratios, res->ratios.data(), 6u * sizeof(float));
    }
    return st;
}

MwStatus AudioEngineSession::start_compare(const std::string& inst_pcm_path,
                                           const std::string& ref_vocal_pcm_path,
                                           const std::string& user_pcm_path,
                                           int64_t start_media_frame,
                                           int64_t user_frame_offset) {
    if (inst_pcm_path.empty() || user_pcm_path.empty() ||
        start_media_frame < 0 || user_frame_offset < 0) {
        return MW_ERR_INVALID_ARG;
    }
    Command cmd{};
    cmd.type = CmdType::StartCompare;
    cmd.path_a = inst_pcm_path;
    cmd.path_b = ref_vocal_pcm_path;
    cmd.path_c = user_pcm_path;
    cmd.i64_a = start_media_frame;
    cmd.i64_b = user_frame_offset;
    return submit_sync(std::move(cmd));
}

MwStatus AudioEngineSession::set_compare_mix(float ref_weight,
                                             float user_weight,
                                             float inst_weight,
                                             bool lr_split) {
    if (!std::isfinite(ref_weight) || ref_weight < 0.0f || ref_weight > 1.0f ||
        !std::isfinite(user_weight) || user_weight < 0.0f || user_weight > 1.0f ||
        !std::isfinite(inst_weight) || inst_weight < 0.0f || inst_weight > 1.0f) {
        return MW_ERR_INVALID_ARG;
    }
    Command cmd{};
    cmd.type = CmdType::SetCompareMix;
    cmd.f_a = ref_weight;
    cmd.f_b = user_weight;
    cmd.f_c = inst_weight;
    cmd.b_a = lr_split;
    return submit_sync(std::move(cmd));
}

MwStatus AudioEngineSession::seek_media_frame(int64_t media_frame) {
    if (media_frame < 0) {
        return MW_ERR_INVALID_ARG;
    }
    Command cmd{};
    cmd.type = CmdType::SeekMediaFrame;
    cmd.i64_a = media_frame;
    return submit_sync(std::move(cmd));
}

int32_t AudioEngineSession::poll_realtime_frame(int64_t* out_longs, float* out_floats) noexcept {
    if (out_longs == nullptr || out_floats == nullptr) {
        return MW_ERR_INVALID_ARG;
    }
    RealtimeFrameSnapshot snap{};
    if (!realtime_tb_.read(&snap)) {
        return 0;
    }
    out_longs[0] = snap.media_frame_pos;
    out_longs[1] = snap.dsp_frame_seq;
    out_floats[0] = snap.current_f0_midi;
    out_floats[1] = snap.smoothed_f0_midi;
    out_floats[2] = snap.pitch_confidence;
    out_floats[3] = snap.voiced_flag;
    out_floats[4] = snap.rms_dbfs;
    out_floats[5] = snap.clipping_flag;
    out_floats[6] = snap.discontinuity_flag;
    return 1;
}

bool AudioEngineSession::take_pending_accumulator(const std::string& user_pcm_path,
                                                  std::unique_ptr<IncrementalTakeAccumulator>* out_acc,
                                                  uint32_t* out_total_samples) {
    if (out_acc == nullptr || out_total_samples == nullptr) {
        return false;
    }
    std::lock_guard<std::mutex> lock(pending_mu_);
    if (!pending_take_.frozen || pending_take_.accumulator == nullptr ||
        pending_take_.user_pcm_path != user_pcm_path) {
        return false;
    }
    *out_acc = std::move(pending_take_.accumulator);
    *out_total_samples = pending_take_.total_samples;
    pending_take_.frozen = false;
    pending_take_.user_pcm_path.clear();
    pending_take_.total_samples = 0;
    return true;
}

MwStatus AudioEngineSession::extract_user_take_features(uint64_t job_id,
                                                        const std::string& user_pcm_path,
                                                        float noise_floor_dbfs,
                                                        bool agc_suspected,
                                                        uint8_t* out_direct_buf,
                                                        size_t out_buf_cap,
                                                        int32_t* out_written_bytes) {
    if (job_id == 0u || user_pcm_path.empty() || out_direct_buf == nullptr ||
        out_written_bytes == nullptr || !std::isfinite(noise_floor_dbfs)) {
        return MW_ERR_INVALID_ARG;
    }
    *out_written_bytes = 0;

    std::unique_ptr<IncrementalTakeAccumulator> acc;
    uint32_t total_samples = 0u;
    if (take_pending_accumulator(user_pcm_path, &acc, &total_samples)) {
        JobRegistry::Lease lease;
        const MwStatus lease_st = JobRegistry::global().begin_job(job_id, &lease);
        if (lease_st != MW_OK) {
            return lease_st;
        }
        ExtractConfig cfg{};
        cfg.source_type = MW_SOURCE_USER_TAKE;
        cfg.noise_floor_dbfs = noise_floor_dbfs;
        cfg.agc_suspected = agc_suspected;

        ExtractedFeaturesNative feat{};
        const MwStatus fin_st = acc->finalize(
            cfg, total_samples, lease.cancel_flag.get(), lease.progress_pct.get(), &feat);
        if (fin_st != MW_OK) {
            return fin_st;
        }
        size_t written = 0u;
        const MwStatus ser_st = RefFeaturesSerializer::write_v2(
            feat, out_direct_buf, out_buf_cap, &written, false);
        if (ser_st != MW_OK) {
            return ser_st;
        }
        *out_written_bytes = static_cast<int32_t>(written);
        lease.finish(true);
        return MW_OK;
    }

    return extract_user_take_features_offline(
        job_id, user_pcm_path, noise_floor_dbfs, agc_suspected,
        out_direct_buf, out_buf_cap, out_written_bytes);
}

// ---------------------------------------------------------------------------
// ControlThread
// ---------------------------------------------------------------------------

void AudioEngineSession::control_thread_main() {
    while (true) {
        Command cmd{};
        {
            std::unique_lock<std::mutex> lock(cmd_mu_);
            cmd_cv_.wait(lock, [this]() { return !cmd_queue_.empty(); });
            cmd = std::move(cmd_queue_.front());
            cmd_queue_.pop_front();
        }

        if (cmd.type == CmdType::Shutdown) {
            if (session_state() != SessionState::Idle) {
                int64_t dummy_counts[4]{};
                float dummy_ratios[6]{};
                stop_active_session_internal(dummy_counts, dummy_ratios, true);
            }
            if (cmd.result != nullptr) {
                std::lock_guard<std::mutex> rlock(cmd.result->mu);
                cmd.result->status = MW_OK;
                cmd.result->done = true;
                cmd.result->cv.notify_one();
            }
            // Drain any remaining queued commands and complete their waiters with MW_ERR_INVALID_STATE.
            std::deque<Command> leftover;
            {
                std::lock_guard<std::mutex> lock(cmd_mu_);
                leftover.swap(cmd_queue_);
            }
            for (auto& rem : leftover) {
                if (rem.result != nullptr) {
                    std::lock_guard<std::mutex> rlock(rem.result->mu);
                    rem.result->status = MW_ERR_INVALID_STATE;
                    rem.result->done = true;
                    rem.result->cv.notify_one();
                }
            }
            break;
        }

        const MwStatus st = handle_command(cmd);
        if (cmd.result != nullptr) {
            std::lock_guard<std::mutex> rlock(cmd.result->mu);
            cmd.result->status = st;
            cmd.result->done = true;
            cmd.result->cv.notify_one();
        }
    }
}

MwStatus AudioEngineSession::handle_command(const Command& cmd) {
    switch (cmd.type) {
        case CmdType::ApplyCalibration: {
            noise_floor_dbfs_ = cmd.f_a;
            latency_offset_samples_ = cmd.i64_a;
            return MW_OK;
        }

        case CmdType::RunCalibrationPhase: {
            float metrics[11]{};
            const MwStatus st = run_calibration_phase_on_control(cmd.i32_a, metrics);
            if (cmd.result != nullptr) {
                std::memcpy(cmd.result->cal_metrics.data(), metrics, sizeof(metrics));
            }
            return st;
        }

        case CmdType::StartMetronomePreview: {
            if (session_state() != SessionState::Idle) {
                return MW_ERR_INVALID_STATE;
            }
            const MwStatus cfg_st = metronome_.configure(cmd.f_a, kDefaultAudioSampleRateHz);
            if (cfg_st != MW_OK) {
                return cfg_st;
            }
            has_pending_finalized_stats_ = false;
            session_state_.store(static_cast<uint8_t>(SessionState::Prepared), std::memory_order_release);
            active_mode_.store(static_cast<uint8_t>(ActiveMode::MetronomePreview), std::memory_order_release);

            const uint64_t gen = stream_generation_.fetch_add(1u, std::memory_order_acq_rel) + 1u;
            AudioStreamConfig scfg{};
            scfg.sample_rate_hz = kDefaultAudioSampleRateHz;
            scfg.enable_input = false;
            scfg.enable_output = true;
            scfg.stream_generation = gen;

            auto err_cb = std::make_shared<ErrorCallbackAdapter>(weak_from_this());
            const int32_t open_st = backend_->open(scfg, nullptr, this, err_cb);
            if (open_st != MW_OK) {
                session_state_.store(static_cast<uint8_t>(SessionState::Idle), std::memory_order_release);
                active_mode_.store(static_cast<uint8_t>(ActiveMode::None), std::memory_order_release);
                return static_cast<MwStatus>(open_st);
            }
            playback_active_.store(false, std::memory_order_release);
            metronome_active_.store(true, std::memory_order_release);
            const int32_t start_st = backend_->start();
            if (start_st != MW_OK) {
                metronome_active_.store(false, std::memory_order_release);
                backend_->close();
                session_state_.store(static_cast<uint8_t>(SessionState::Idle), std::memory_order_release);
                active_mode_.store(static_cast<uint8_t>(ActiveMode::None), std::memory_order_release);
                return static_cast<MwStatus>(start_st);
            }
            session_state_.store(static_cast<uint8_t>(SessionState::Running), std::memory_order_release);
            return MW_OK;
        }

        case CmdType::StartSolo:
        case CmdType::StartKaraoke: {
            if (session_state() != SessionState::Idle) {
                return MW_ERR_INVALID_STATE;
            }
            const bool is_karaoke = (cmd.type == CmdType::StartKaraoke);
            has_pending_finalized_stats_ = false;
            zero_silence_notified_.store(false, std::memory_order_release);
            io_failed_.store(false, std::memory_order_release);

            if (!open_user_pcm_file(cmd.path_c)) {
                return MW_ERR_IO_FAILED;
            }

            if (is_karaoke) {
                mixer_.close_all();
                if (mixer_.open_track_file(PlaybackMixer::kInst, cmd.path_a.c_str(), 0) != MW_OK) {
                    close_user_pcm_file(false);
                    return MW_ERR_IO_FAILED;
                }
                if (!cmd.path_b.empty()) {
                    if (mixer_.open_track_file(PlaybackMixer::kRef, cmd.path_b.c_str(), 0) != MW_OK) {
                        mixer_.close_all();
                        close_user_pcm_file(false);
                        return MW_ERR_IO_FAILED;
                    }
                    mixer_.set_track_gains(0.35f, 0.0f, 1.0f);
                } else {
                    mixer_.set_track_gains(0.0f, 0.0f, 1.0f);
                }
                mixer_.set_lr_split(false);
                mixer_.set_rms_match_enabled(false);
                mixer_.request_seek(static_cast<uint64_t>(cmd.i64_a));
                mixer_.service_io();
            }

            // Reset DSP & ring buffers while DspWorkerThread is quiescent.
            recording_spsc_.reset();
            user_pcm_spsc_.reset();
            realtime_tb_.reset();
            frame_frontend_.reset_state();
            pitch_tracker_.reset();
            input_resampler_.reset();
            lin_resample_phase_ = 0.0;
            lin_resample_prev_ = 0.0f;
            lin_resample_has_prev_ = false;
            audio_guard_.reset();
            std::fill(hop_ring_2048_.begin(), hop_ring_2048_.end(), 0.0f);
            hop_fill_ = 0u;
            recorded_samples_48k_ = 0;
            dsp_frame_seq_ = 0;
            discontinuity_samples_48k_ = 0;
            consumed_spsc_cursor_ = 0;
            pending_drop_valid_ = false;
            current_hop_discontinuity_ = false;
            start_media_frame_ = is_karaoke ? cmd.i64_a : 0;
            const int64_t clamped_lat =
                std::clamp<int64_t>(latency_offset_samples_, kLatencyOffsetMin, kLatencyOffsetMax);
            preroll_skip_remaining_ = (is_karaoke && clamped_lat > 0) ? clamped_lat : 0;
            preroll_pad_remaining_ = (is_karaoke && clamped_lat < 0) ? (-clamped_lat) : 0;

            {
                std::lock_guard<std::mutex> lock(pending_mu_);
                active_accumulator_ = std::make_unique<IncrementalTakeAccumulator>();
                active_accumulator_->init(1000u, false);
            }

            session_state_.store(static_cast<uint8_t>(SessionState::Prepared), std::memory_order_release);
            active_mode_.store(
                static_cast<uint8_t>(is_karaoke ? ActiveMode::SingKaraoke : ActiveMode::SingSolo),
                std::memory_order_release);

            const uint64_t gen = stream_generation_.fetch_add(1u, std::memory_order_acq_rel) + 1u;
            AudioStreamConfig scfg{};
            scfg.sample_rate_hz = sample_rate_hint_;
            scfg.enable_input = true;
            scfg.enable_output = is_karaoke;
            scfg.stream_generation = gen;

            auto err_cb = std::make_shared<ErrorCallbackAdapter>(weak_from_this());
            const int32_t open_st =
                backend_->open(scfg, this, is_karaoke ? this : nullptr, err_cb);
            if (open_st != MW_OK) {
                close_user_pcm_file(false);
                mixer_.close_all();
                session_state_.store(static_cast<uint8_t>(SessionState::Idle), std::memory_order_release);
                active_mode_.store(static_cast<uint8_t>(ActiveMode::None), std::memory_order_release);
                return static_cast<MwStatus>(open_st);
            }

            input_sample_rate_ = backend_->actual_input_sample_rate();
            if (input_sample_rate_ < 8000 || input_sample_rate_ > 192000) {
                MW_AUDIO_LOGW("Record input SR out of range: req=%d in=%d",
                              kDefaultAudioSampleRateHz, input_sample_rate_);
                backend_->close();
                close_user_pcm_file(false);
                mixer_.close_all();
                session_state_.store(static_cast<uint8_t>(SessionState::Idle), std::memory_order_release);
                active_mode_.store(static_cast<uint8_t>(ActiveMode::None), std::memory_order_release);
                return MW_ERR_AUDIO_OPEN_FAILED;
            }
            if (is_karaoke && backend_->actual_output_sample_rate() != kDefaultAudioSampleRateHz) {
                MW_AUDIO_LOGW("Karaoke output SR mismatch: req=%d in=%d out=%d",
                              kDefaultAudioSampleRateHz, input_sample_rate_,
                              backend_->actual_output_sample_rate());
                backend_->close();
                close_user_pcm_file(false);
                mixer_.close_all();
                session_state_.store(static_cast<uint8_t>(SessionState::Idle), std::memory_order_release);
                active_mode_.store(static_cast<uint8_t>(ActiveMode::None), std::memory_order_release);
                return MW_ERR_AUDIO_OPEN_FAILED;
            }
            record_to_disk_.store(true, std::memory_order_release);
            playback_active_.store(is_karaoke, std::memory_order_release);
            metronome_active_.store(false, std::memory_order_release);
            dsp_drain_done_.store(false, std::memory_order_release);
            dsp_active_.store(true, std::memory_order_release);
            dsp_cv_.notify_one();

            const int32_t start_st = backend_->start();
            if (start_st != MW_OK) {
                playback_active_.store(false, std::memory_order_release);
                backend_->close();
                dsp_active_.store(false, std::memory_order_release);
                dsp_cv_.notify_all();
                {
                    std::unique_lock<std::mutex> dlock(dsp_mu_);
                    dsp_cv_.wait(dlock, [this]() {
                        return dsp_drain_done_.load(std::memory_order_acquire) ||
                               worker_stop_.load(std::memory_order_acquire);
                    });
                }
                record_to_disk_.store(false, std::memory_order_release);
                close_user_pcm_file(false);
                mixer_.close_all();
                session_state_.store(static_cast<uint8_t>(SessionState::Idle), std::memory_order_release);
                active_mode_.store(static_cast<uint8_t>(ActiveMode::None), std::memory_order_release);
                return static_cast<MwStatus>(start_st);
            }

            session_state_.store(static_cast<uint8_t>(SessionState::Running), std::memory_order_release);
            return MW_OK;
        }

        case CmdType::StartCompare: {
            if (session_state() != SessionState::Idle) {
                return MW_ERR_INVALID_STATE;
            }
            has_pending_finalized_stats_ = false;
            mixer_.close_all();
            if (mixer_.open_track_file(PlaybackMixer::kInst, cmd.path_a.c_str(), 0) != MW_OK) {
                return MW_ERR_IO_FAILED;
            }
            if (!cmd.path_b.empty()) {
                if (mixer_.open_track_file(PlaybackMixer::kRef, cmd.path_b.c_str(), 0) != MW_OK) {
                    mixer_.close_all();
                    return MW_ERR_IO_FAILED;
                }
            }
            if (mixer_.open_track_file(PlaybackMixer::kUser, cmd.path_c.c_str(), cmd.i64_b) != MW_OK) {
                mixer_.close_all();
                return MW_ERR_IO_FAILED;
            }
            mixer_.set_track_gains(cmd.path_b.empty() ? 0.0f : 1.0f, 1.0f, 1.0f);
            mixer_.set_lr_split(false);
            mixer_.set_rms_match_enabled(true);
            mixer_.request_seek(static_cast<uint64_t>(cmd.i64_a));
            mixer_.service_io();

            session_state_.store(static_cast<uint8_t>(SessionState::Prepared), std::memory_order_release);
            active_mode_.store(static_cast<uint8_t>(ActiveMode::Compare), std::memory_order_release);

            const uint64_t gen = stream_generation_.fetch_add(1u, std::memory_order_acq_rel) + 1u;
            AudioStreamConfig scfg{};
            scfg.sample_rate_hz = kDefaultAudioSampleRateHz;
            scfg.enable_input = false;
            scfg.enable_output = true;
            scfg.stream_generation = gen;

            auto err_cb = std::make_shared<ErrorCallbackAdapter>(weak_from_this());
            const int32_t open_st = backend_->open(scfg, nullptr, this, err_cb);
            if (open_st != MW_OK) {
                mixer_.close_all();
                session_state_.store(static_cast<uint8_t>(SessionState::Idle), std::memory_order_release);
                active_mode_.store(static_cast<uint8_t>(ActiveMode::None), std::memory_order_release);
                return static_cast<MwStatus>(open_st);
            }

            if (backend_->actual_output_sample_rate() != kDefaultAudioSampleRateHz) {
                MW_AUDIO_LOGW("Compare output SR mismatch: req=%d out=%d",
                              kDefaultAudioSampleRateHz, backend_->actual_output_sample_rate());
                backend_->close();
                mixer_.close_all();
                session_state_.store(static_cast<uint8_t>(SessionState::Idle), std::memory_order_release);
                active_mode_.store(static_cast<uint8_t>(ActiveMode::None), std::memory_order_release);
                return MW_ERR_AUDIO_OPEN_FAILED;
            }
            playback_active_.store(true, std::memory_order_release);
            metronome_active_.store(false, std::memory_order_release);
            const int32_t start_st = backend_->start();
            if (start_st != MW_OK) {
                playback_active_.store(false, std::memory_order_release);
                backend_->close();
                mixer_.close_all();
                session_state_.store(static_cast<uint8_t>(SessionState::Idle), std::memory_order_release);
                active_mode_.store(static_cast<uint8_t>(ActiveMode::None), std::memory_order_release);
                return static_cast<MwStatus>(start_st);
            }
            session_state_.store(static_cast<uint8_t>(SessionState::Running), std::memory_order_release);
            return MW_OK;
        }

        case CmdType::SetCompareMix: {
            if (session_state() != SessionState::Running || active_mode() != ActiveMode::Compare) {
                return MW_ERR_INVALID_STATE;
            }
            mixer_.set_track_gains(cmd.f_a, cmd.f_b, cmd.f_c);
            mixer_.set_lr_split(cmd.b_a);
            return MW_OK;
        }

        case CmdType::SeekMediaFrame: {
            if (session_state() != SessionState::Running ||
                (active_mode() != ActiveMode::Compare && active_mode() != ActiveMode::SingKaraoke)) {
                return MW_ERR_INVALID_STATE;
            }
            mixer_.request_seek(static_cast<uint64_t>(cmd.i64_a));
            return MW_OK;
        }

        case CmdType::StopAndFinalize: {
            if (session_state() == SessionState::Idle) {
                if (has_pending_finalized_stats_) {
                    // DD-3 §2.2: Auto-stop idempotency.
                    if (cmd.result != nullptr) {
                        cmd.result->counts = last_finalized_counts_;
                        cmd.result->ratios = last_finalized_ratios_;
                    }
                    has_pending_finalized_stats_ = false;
                    return last_finalized_status_;
                }
                return MW_ERR_INVALID_STATE;
            }
            int64_t counts[4]{};
            float ratios[6]{};
            const MwStatus st = stop_active_session_internal(counts, ratios, false);
            if (cmd.result != nullptr) {
                std::memcpy(cmd.result->counts.data(), counts, sizeof(counts));
                std::memcpy(cmd.result->ratios.data(), ratios, sizeof(ratios));
            }
            return st;
        }

        case CmdType::InternalBackendError: {
            if (static_cast<uint64_t>(cmd.i64_a) != stream_generation_.load(std::memory_order_acquire)) {
                return MW_OK;
            }
            if (session_state() != SessionState::Idle) {
                int64_t counts[4]{};
                float ratios[6]{};
                stop_active_session_internal(counts, ratios, true);
                event_queue_.push(cmd.i32_a);
            }
            return MW_OK;
        }

        case CmdType::InternalZeroSilence: {
            if (session_state() == SessionState::Running &&
                (active_mode() == ActiveMode::SingSolo || active_mode() == ActiveMode::SingKaraoke)) {
                int64_t counts[4]{};
                float ratios[6]{};
                stop_active_session_internal(counts, ratios, true);
                event_queue_.push(MW_ERR_AUDIO_ZERO_SILENCE);
            }
            return MW_OK;
        }

        case CmdType::InternalEof: {
            if (session_state() == SessionState::Running &&
                (active_mode() == ActiveMode::Compare || active_mode() == ActiveMode::SingKaraoke)) {
                int64_t counts[4]{};
                float ratios[6]{};
                stop_active_session_internal(counts, ratios, true);
                event_queue_.push(MW_OK);
            }
            return MW_OK;
        }

        case CmdType::Shutdown:
            return MW_OK;
    }
    return MW_ERR_INTERNAL;
}

MwStatus AudioEngineSession::stop_active_session_internal(int64_t out_counts[4],
                                                          float out_ratios[6],
                                                          bool is_auto_stop) {
    std::memset(out_counts, 0, 4u * sizeof(int64_t));
    std::memset(out_ratios, 0, 6u * sizeof(float));

    const ActiveMode mode = active_mode();
    session_state_.store(static_cast<uint8_t>(SessionState::Stopping), std::memory_order_release);

    // 1. Stop RT callbacks first.
    playback_active_.store(false, std::memory_order_release);
    metronome_active_.store(false, std::memory_order_release);
    if (backend_ != nullptr) {
        backend_->stop();
        backend_->close();
    }

    // 2. Wait for DspWorkerThread to finish final drain if recording was active.
    const bool was_recording = (mode == ActiveMode::SingSolo || mode == ActiveMode::SingKaraoke);
    if (was_recording) {
        dsp_active_.store(false, std::memory_order_release);
        dsp_cv_.notify_all();
        std::unique_lock<std::mutex> dlock(dsp_mu_);
        dsp_cv_.wait(dlock, [this]() { return dsp_drain_done_.load(std::memory_order_acquire); });

        // Drain any remaining user.pcm samples and fsync.
        record_to_disk_.store(false, std::memory_order_release);
        {
            std::lock_guard<std::mutex> flock(io_file_mu_);
            std::array<int16_t, 2048> tmp{};
            while (true) {
                const size_t got = user_pcm_spsc_.pop(tmp.data(), tmp.size());
                if (got == 0u) {
                    break;
                }
                const size_t bytes = got * sizeof(int16_t);
                if (io_write_used_ + bytes > io_write_buf_.size()) {
                    flush_user_pcm_buffer_locked(false);
                }
                std::memcpy(io_write_buf_.data() + io_write_used_, tmp.data(), bytes);
                io_write_used_ += bytes;
            }
            flush_user_pcm_buffer_locked(true);
            user_pcm_fd_.reset(-1);
        }

        // Freeze active accumulator into PendingTakeSlot for fast extract_user_take_features.
        {
            std::lock_guard<std::mutex> lock(pending_mu_);
            pending_take_.user_pcm_path = active_user_pcm_path_;
            pending_take_.accumulator = std::move(active_accumulator_);
            pending_take_.total_samples = static_cast<uint32_t>(
                std::min<int64_t>(recorded_samples_48k_, UINT32_MAX));
            pending_take_.frozen = (pending_take_.accumulator != nullptr);
        }

        out_counts[0] = recorded_samples_48k_;
        out_counts[1] = discontinuity_samples_48k_;
        out_counts[2] = static_cast<int64_t>(audio_guard_.non_finite_count());
        out_counts[3] = static_cast<int64_t>(audio_guard_.voiced_frame_count()) * 10;
        audio_guard_.fill_ratios(out_ratios, noise_floor_dbfs_, 0.0f);
    }

    mixer_.close_all();
    active_mode_.store(static_cast<uint8_t>(ActiveMode::None), std::memory_order_release);
    session_state_.store(static_cast<uint8_t>(SessionState::Idle), std::memory_order_release);

    const MwStatus final_st = io_failed_.load(std::memory_order_acquire) ? MW_ERR_IO_FAILED : MW_OK;
    if (is_auto_stop) {
        std::memcpy(last_finalized_counts_.data(), out_counts, 4u * sizeof(int64_t));
        std::memcpy(last_finalized_ratios_.data(), out_ratios, 6u * sizeof(float));
        last_finalized_status_ = final_st;
        has_pending_finalized_stats_ = true;
    } else {
        has_pending_finalized_stats_ = false;
    }

    return final_st;
}

// ---------------------------------------------------------------------------
// DspWorkerThread
// ---------------------------------------------------------------------------

void AudioEngineSession::dsp_worker_thread_main() {
    while (!worker_stop_.load(std::memory_order_acquire)) {
        if (!dsp_active_.load(std::memory_order_acquire) &&
            dsp_drain_done_.load(std::memory_order_acquire)) {
            std::unique_lock<std::mutex> lock(dsp_mu_);
            dsp_cv_.wait_for(lock, std::chrono::milliseconds(5), [this]() {
                return worker_stop_.load(std::memory_order_acquire) ||
                       dsp_active_.load(std::memory_order_acquire) ||
                       !dsp_drain_done_.load(std::memory_order_acquire);
            });
            continue;
        }

        while (dsp_active_.load(std::memory_order_acquire) &&
               !worker_stop_.load(std::memory_order_acquire)) {
            drain_input_spsc_to_dsp(false);
            if (recording_spsc_.available_read() == 0u) {
                std::this_thread::sleep_for(std::chrono::milliseconds(2));
            }
        }

        // Final drain after backend stopped.
        drain_input_spsc_to_dsp(true);
        {
            std::lock_guard<std::mutex> lock(dsp_mu_);
            dsp_drain_done_.store(true, std::memory_order_release);
        }
        dsp_cv_.notify_all();
    }
}

void AudioEngineSession::drain_input_spsc_to_dsp(bool final_drain) {
    std::array<int16_t, 1024> raw_i16{};
    std::array<float, 1024> raw_f32{};
    std::array<float, 512> zero_f32{};

    auto inject_zero_silence = [&](uint32_t dropped_native) {
        size_t rem = std::min<size_t>(dropped_native, 48000u);
        while (rem > 0u) {
            const size_t chunk = std::min(rem, zero_f32.size());
            if (input_sample_rate_ == 44100) {
                resampled_48k_buf_.clear();
                input_resampler_.process(zero_f32.data(), chunk, resampled_48k_buf_);
                if (!resampled_48k_buf_.empty()) {
                    process_48k_samples(resampled_48k_buf_.data(), resampled_48k_buf_.size(), true);
                }
            } else {
                process_48k_samples(zero_f32.data(), chunk, true);
            }
            rem -= chunk;
        }
    };

    while (true) {
        const size_t got = recording_spsc_.pop_samples(raw_i16.data(), raw_i16.size());
        if (got == 0u) {
            break;
        }

        // Check for SPSC overrun drop records aligned to consumed_spsc_cursor_.
        bool had_drop = false;
        while (true) {
            if (!pending_drop_valid_) {
                pending_drop_valid_ = recording_spsc_.pop_drop(&pending_drop_);
                if (!pending_drop_valid_) {
                    break;
                }
            }
            if (pending_drop_.sample_cursor <= consumed_spsc_cursor_ + got) {
                const uint64_t sr = static_cast<uint64_t>(std::max(input_sample_rate_, 1));
                const uint64_t dropped_48k =
                    (sr == static_cast<uint64_t>(kSampleRateHz))
                        ? static_cast<uint64_t>(pending_drop_.dropped_samples)
                        : (static_cast<uint64_t>(pending_drop_.dropped_samples) *
                               static_cast<uint64_t>(kSampleRateHz) +
                           sr / 2u) /
                              sr;
                discontinuity_samples_48k_ += static_cast<int64_t>(dropped_48k);
                if (input_sample_rate_ == 44100) {
                    inject_zero_silence(pending_drop_.dropped_samples);
                } else {
                    lin_resample_prev_ = 0.0f;
                    inject_zero_silence(dropped_48k);
                }
                had_drop = true;
                pending_drop_valid_ = false;
            } else {
                break;
            }
        }
        consumed_spsc_cursor_ += got;

        audio_guard_.observe_raw_samples(raw_i16.data(), got);
        if (audio_guard_.is_mic_silent() &&
            !zero_silence_notified_.exchange(true, std::memory_order_acq_rel)) {
            Command cmd{};
            cmd.type = CmdType::InternalZeroSilence;
            submit_async(std::move(cmd));
        }

        for (size_t i = 0; i < got; ++i) {
            raw_f32[i] = static_cast<float>(raw_i16[i]) * kI16ToFloat;
        }

        if (input_sample_rate_ == kSampleRateHz) {
            process_48k_samples(raw_f32.data(), got, had_drop);
        } else if (input_sample_rate_ == 44100) {
            resampled_48k_buf_.clear();
            input_resampler_.process(raw_f32.data(), got, resampled_48k_buf_);
            if (!resampled_48k_buf_.empty()) {
                process_48k_samples(resampled_48k_buf_.data(), resampled_48k_buf_.size(), had_drop);
            }
        } else {
            // Arbitrary supported input rate (e.g. 16kHz BT HFP, 32kHz, 96kHz) -> 48kHz linear interpolation
            // using pre-reserved resampled_48k_buf_ without per-block heap growth.
            resampled_48k_buf_.clear();
            const double step = static_cast<double>(input_sample_rate_) / static_cast<double>(kSampleRateHz);
            if (!lin_resample_has_prev_ && got > 0u) {
                lin_resample_prev_ = raw_f32[0];
                lin_resample_has_prev_ = true;
            }
            const double max_idx = static_cast<double>(got);
            while (lin_resample_phase_ < max_idx) {
                const int64_t idx = static_cast<int64_t>(std::floor(lin_resample_phase_));
                const float frac = static_cast<float>(lin_resample_phase_ - static_cast<double>(idx));
                const float s0 = (idx <= 0) ? lin_resample_prev_ : raw_f32[static_cast<size_t>(idx - 1)];
                const float s1 = raw_f32[static_cast<size_t>(std::min<int64_t>(idx, static_cast<int64_t>(got) - 1))];
                resampled_48k_buf_.push_back(s0 + (s1 - s0) * frac);
                lin_resample_phase_ += step;
            }
            lin_resample_phase_ -= max_idx;
            if (got > 0u) {
                lin_resample_prev_ = raw_f32[got - 1u];
            }
            if (!resampled_48k_buf_.empty()) {
                process_48k_samples(resampled_48k_buf_.data(), resampled_48k_buf_.size(), had_drop);
            }
        }
    }

    if (final_drain) {
        // Drain any trailing drop records left when producer hit full SPSC.
        while (pending_drop_valid_ || recording_spsc_.pop_drop(&pending_drop_)) {
            const uint64_t sr = static_cast<uint64_t>(std::max(input_sample_rate_, 1));
            const uint64_t dropped_48k =
                (sr == static_cast<uint64_t>(kSampleRateHz))
                    ? static_cast<uint64_t>(pending_drop_.dropped_samples)
                    : (static_cast<uint64_t>(pending_drop_.dropped_samples) *
                           static_cast<uint64_t>(kSampleRateHz) +
                       sr / 2u) /
                          sr;
            discontinuity_samples_48k_ += static_cast<int64_t>(dropped_48k);
            pending_drop_valid_ = false;
        }
        if (input_sample_rate_ == 44100) {
            resampled_48k_buf_.clear();
            input_resampler_.flush(resampled_48k_buf_);
            if (!resampled_48k_buf_.empty()) {
                process_48k_samples(resampled_48k_buf_.data(), resampled_48k_buf_.size(), false);
            }
        }
    }
}

void AudioEngineSession::process_48k_samples(const float* samples, size_t count, bool discontinuity) {
    if (samples == nullptr || count == 0u) {
        return;
    }

    if (preroll_pad_remaining_ > 0) {
        std::array<float, 512> zeros{};
        while (preroll_pad_remaining_ > 0) {
            const size_t batch = static_cast<size_t>(
                std::min<int64_t>(preroll_pad_remaining_, static_cast<int64_t>(zeros.size())));
            if (record_to_disk_.load(std::memory_order_acquire)) {
                int wait_spins = 0;
                while (user_pcm_spsc_.available_write() < batch &&
                       !io_stop_.load(std::memory_order_acquire) &&
                       !worker_stop_.load(std::memory_order_acquire) &&
                       wait_spins < 50) {
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                    ++wait_spins;
                }
            }
            emit_48k_samples(zeros.data(), batch, false);
            preroll_pad_remaining_ -= static_cast<int64_t>(batch);
        }
    }

    size_t offset = 0u;
    if (preroll_skip_remaining_ > 0) {
        const size_t skip = static_cast<size_t>(std::min<int64_t>(
            preroll_skip_remaining_, static_cast<int64_t>(count)));
        preroll_skip_remaining_ -= static_cast<int64_t>(skip);
        offset += skip;
        if (offset >= count) {
            return;
        }
    }

    emit_48k_samples(samples + offset, count - offset, discontinuity);
}

void AudioEngineSession::emit_48k_samples(const float* ptr, size_t n, bool discontinuity) {

    // Push 48kHz mono I16 to IoThread SPSC for user.pcm persistence.
    if (record_to_disk_.load(std::memory_order_acquire)) {
        std::array<int16_t, 512> chunk_i16{};
        size_t pos = 0u;
        while (pos < n) {
            const size_t batch = std::min(chunk_i16.size(), n - pos);
            for (size_t i = 0; i < batch; ++i) {
                chunk_i16[i] = clamp_float_to_i16(ptr[pos + i]);
            }
            const size_t pushed = user_pcm_spsc_.push(chunk_i16.data(), batch);
            if (pushed < batch) {
                discontinuity_samples_48k_ += static_cast<int64_t>(batch - pushed);
                current_hop_discontinuity_ = true;
            }
            pos += batch;
        }
    }

    if (discontinuity) {
        current_hop_discontinuity_ = true;
    }

    for (size_t i = 0; i < n; ++i) {
        hop_ring_2048_[hop_fill_++] = ptr[i];
        ++recorded_samples_48k_;

        if (hop_fill_ == kFrameSizeSamples) {
            // Single-FFT execution per hop (DD-3 §1.3).
            frame_frontend_.process_frame(
                hop_ring_2048_.data(), current_hop_discontinuity_, true, &frontend_out_);

            RealtimePitchFrame rt_pitch{};
            pitch_tracker_.process_frontend_output(frontend_out_, &rt_pitch);

            if (active_accumulator_ != nullptr) {
                active_accumulator_->push_frontend_output(frontend_out_);
            }

            if ((rt_pitch.flags & FLAG_VOICED) != 0u) {
                frontend_out_.flags |= FLAG_VOICED;
            }
            audio_guard_.observe_frame(frontend_out_, nullptr, kHopSamples);

            ++dsp_frame_seq_;

            RealtimeFrameSnapshot snap{};
            snap.media_frame_pos = start_media_frame_ + recorded_samples_48k_;
            snap.dsp_frame_seq = dsp_frame_seq_;
            snap.current_f0_midi = rt_pitch.raw_f0_midi;
            snap.smoothed_f0_midi = rt_pitch.smoothed_f0_midi;
            snap.pitch_confidence = rt_pitch.pitch_confidence;
            snap.voiced_flag = ((rt_pitch.flags & FLAG_VOICED) != 0u) ? 1.0f : 0.0f;
            snap.rms_dbfs = rt_pitch.rms_dbfs;
            snap.clipping_flag = ((rt_pitch.flags & FLAG_CLIPPED) != 0u) ? 1.0f : 0.0f;
            snap.discontinuity_flag = current_hop_discontinuity_ ? 1.0f : 0.0f;
            realtime_tb_.write(snap);

            current_hop_discontinuity_ = false;
            std::memmove(hop_ring_2048_.data(),
                         hop_ring_2048_.data() + kHopSamples,
                         (kFrameSizeSamples - kHopSamples) * sizeof(float));
            hop_fill_ = kFrameSizeSamples - kHopSamples;
        }
    }
}

// ---------------------------------------------------------------------------
// IoThread
// ---------------------------------------------------------------------------

bool AudioEngineSession::open_user_pcm_file(const std::string& path) {
    std::lock_guard<std::mutex> lock(io_file_mu_);
    UniqueFd fd(::open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600));
    if (!fd.valid()) {
        return false;
    }
    user_pcm_fd_ = std::move(fd);
    active_user_pcm_path_ = path;
    io_write_used_ = 0u;
    io_failed_.store(false, std::memory_order_release);
    return true;
}

void AudioEngineSession::close_user_pcm_file(bool do_fsync) noexcept {
    std::lock_guard<std::mutex> lock(io_file_mu_);
    flush_user_pcm_buffer_locked(do_fsync);
    user_pcm_fd_.reset(-1);
}

void AudioEngineSession::flush_user_pcm_buffer_locked(bool do_fsync) noexcept {
    if (!user_pcm_fd_.valid()) {
        io_write_used_ = 0u;
        return;
    }
    if (io_write_used_ > 0u) {
        if (!write_all_fd(user_pcm_fd_.get(), io_write_buf_.data(), io_write_used_)) {
            io_failed_.store(true, std::memory_order_release);
        }
        io_write_used_ = 0u;
    }
    if (do_fsync) {
        if (::fsync(user_pcm_fd_.get()) != 0) {
            io_failed_.store(true, std::memory_order_release);
        }
    }
}

void AudioEngineSession::io_thread_main() {
    std::array<int16_t, 2048> tmp{};
    bool eof_notified = false;
    bool io_error_notified = false;

    while (!io_stop_.load(std::memory_order_acquire)) {
        bool did_work = false;

        if (playback_active_.load(std::memory_order_acquire)) {
            mixer_.service_io();
            if (mixer_.has_io_error()) {
                if (!io_error_notified) {
                    io_error_notified = true;
                    Command cmd{};
                    cmd.type = CmdType::InternalBackendError;
                    cmd.i32_a = MW_ERR_IO_FAILED;
                    cmd.i64_a = static_cast<int64_t>(stream_generation_.load(std::memory_order_acquire));
                    submit_async(std::move(cmd));
                }
            } else {
                io_error_notified = false;
                if (mixer_.is_eof()) {
                    if (!eof_notified) {
                        eof_notified = true;
                        Command cmd{};
                        cmd.type = CmdType::InternalEof;
                        submit_async(std::move(cmd));
                    }
                } else {
                    eof_notified = false;
                }
            }
        } else {
            eof_notified = false;
            io_error_notified = false;
        }

        if (record_to_disk_.load(std::memory_order_acquire)) {
            std::lock_guard<std::mutex> lock(io_file_mu_);
            if (record_to_disk_.load(std::memory_order_acquire) && user_pcm_fd_.valid()) {
                const size_t got = user_pcm_spsc_.pop(tmp.data(), tmp.size());
                if (got > 0u) {
                    did_work = true;
                    const size_t bytes = got * sizeof(int16_t);
                    if (io_write_used_ + bytes > io_write_buf_.size()) {
                        flush_user_pcm_buffer_locked(false);
                    }
                    std::memcpy(io_write_buf_.data() + io_write_used_, tmp.data(), bytes);
                    io_write_used_ += bytes;
                    if (io_write_used_ >= io_write_buf_.size()) {
                        flush_user_pcm_buffer_locked(false);
                    }
                }
            }
        }

        if (!did_work) {
            std::this_thread::sleep_for(std::chrono::milliseconds(5));
        }
    }
}

// ---------------------------------------------------------------------------
// HandleTable (DD-1 §4.1, DD-3 §2.2)
// ---------------------------------------------------------------------------

HandleTable& HandleTable::global() noexcept {
    static HandleTable instance;
    return instance;
}

uint64_t HandleTable::create(int32_t sample_rate_hint, std::unique_ptr<IAudioBackend> backend) {
    auto session = std::make_shared<AudioEngineSession>(sample_rate_hint, std::move(backend));
    if (session->init() != MW_OK) {
        return 0u;
    }
    std::lock_guard<std::mutex> lock(mu_);
    if (next_handle_ == 0u) {
        next_handle_ = 1u;
    }
    while (map_.find(next_handle_) != map_.end()) {
        ++next_handle_;
        if (next_handle_ == 0u) {
            next_handle_ = 1u;
        }
    }
    const uint64_t handle = next_handle_++;
    map_.emplace(handle, std::move(session));
    return handle;
}

std::shared_ptr<AudioEngineSession> HandleTable::get(uint64_t handle) const {
    if (handle == 0u) {
        return nullptr;
    }
    std::lock_guard<std::mutex> lock(mu_);
    const auto it = map_.find(handle);
    return (it != map_.end()) ? it->second : nullptr;
}

void HandleTable::destroy(uint64_t handle) noexcept {
    if (handle == 0u) {
        return;
    }
    std::shared_ptr<AudioEngineSession> victim;
    {
        std::lock_guard<std::mutex> lock(mu_);
        const auto it = map_.find(handle);
        if (it == map_.end()) {
            return;
        }
        victim = std::move(it->second);
        map_.erase(it);
    }
    // Call shutdown() strictly OUTSIDE HandleTable lock to prevent deadlocks.
    if (victim != nullptr) {
        victim->shutdown();
    }
}

}  // namespace miswolf
