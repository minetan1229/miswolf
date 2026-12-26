#ifndef MISWOLF_AUDIO_BACKEND_H
#define MISWOLF_AUDIO_BACKEND_H

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <memory>
#include <type_traits>

#include "miswolf/contracts_v2.h"
#include "miswolf/spsc_ring_buffer.h"

namespace miswolf {

constexpr size_t kAudioSpscSampleCapacity = 65536u;
constexpr size_t kAudioSpscDropCapacity = 256u;
constexpr int32_t kDefaultAudioSampleRateHz = static_cast<int32_t>(kSampleRateHz);
constexpr int32_t kDefaultFramesPerBurst = 192;

struct AudioStreamConfig {
    int32_t sample_rate_hz = kDefaultAudioSampleRateHz;
    int32_t input_channels = 1;
    int32_t output_channels = 2;
    int32_t frames_per_burst = kDefaultFramesPerBurst;
    bool enable_input = true;
    bool enable_output = true;
    bool low_latency = true;
    bool exclusive_mode = true;
    uint64_t stream_generation = 0;
};

struct XrunDropRecord {
    uint64_t sample_cursor = 0;
    uint32_t dropped_samples = 0;
    uint32_t pad = 0;
};

static_assert(sizeof(XrunDropRecord) == 16, "XrunDropRecord must be 16 bytes");
static_assert(std::is_trivially_copyable_v<XrunDropRecord> && std::is_standard_layout_v<XrunDropRecord>,
              "XrunDropRecord must be trivially copyable and standard layout");

// Lock-free SPSC audio capture ring buffer composed directly from miswolf::SpscRingBuffer.
// Producer: RT audio input callback. Consumer: DspWorkerThread.
class AudioSpscRingBuffer {
public:
    static constexpr size_t kSampleCapacity = kAudioSpscSampleCapacity;
    static constexpr size_t kDropCapacity = kAudioSpscDropCapacity;

    AudioSpscRingBuffer() noexcept = default;

    // Must only be called when both producer and consumer are quiescent (stopped/joined).
    void reset() noexcept {
        samples_.reset();
        drops_.reset();
        total_dropped_samples_.store(0, std::memory_order_relaxed);
        drop_record_overflows_.store(0, std::memory_order_relaxed);
    }

    size_t push_samples(const int16_t* src, size_t count) noexcept {
        if (src == nullptr || count == 0u) {
            return 0u;
        }
        const size_t written = samples_.push(src, count);
        if (written < count) {
            const size_t dropped = count - written;
            const uint64_t cursor = samples_.write_cursor();
            size_t remaining = dropped;
            while (remaining > 0u) {
                const uint32_t chunk = (remaining > UINT32_MAX) ? UINT32_MAX : static_cast<uint32_t>(remaining);
                const XrunDropRecord rec{cursor, chunk, 0u};
                if (drops_.push(&rec, 1u) == 0u) {
                    drop_record_overflows_.fetch_add(1u, std::memory_order_relaxed);
                    break;
                }
                remaining -= chunk;
            }
            total_dropped_samples_.fetch_add(dropped, std::memory_order_relaxed);
        }
        return written;
    }

    size_t pop_samples(int16_t* dst, size_t count) noexcept {
        return samples_.pop(dst, count);
    }

    bool pop_drop(XrunDropRecord* out) noexcept {
        if (out == nullptr) {
            return false;
        }
        return drops_.pop(out, 1u) == 1u;
    }

    size_t available_read() const noexcept { return samples_.available_read(); }
    size_t available_write() const noexcept { return samples_.available_write(); }
    size_t available_drops() const noexcept { return drops_.available_read(); }
    uint64_t write_cursor() const noexcept { return samples_.write_cursor(); }
    uint64_t total_dropped_samples() const noexcept {
        return total_dropped_samples_.load(std::memory_order_relaxed);
    }
    uint64_t drop_record_overflow_count() const noexcept {
        return drop_record_overflows_.load(std::memory_order_relaxed);
    }

private:
    SpscRingBuffer<int16_t, kAudioSpscSampleCapacity> samples_{};
    SpscRingBuffer<XrunDropRecord, kAudioSpscDropCapacity> drops_{};
    std::atomic<uint64_t> total_dropped_samples_{0};
    std::atomic<uint64_t> drop_record_overflows_{0};
};

class IAudioInputCallback {
public:
    virtual ~IAudioInputCallback() = default;
    virtual void on_audio_input(const int16_t* mono_pcm, int32_t num_frames) noexcept = 0;
};

class IAudioOutputCallback {
public:
    virtual ~IAudioOutputCallback() = default;
    virtual void on_audio_output(int16_t* stereo_lr, int32_t num_frames) noexcept = 0;
};

class IAudioErrorCallback {
public:
    virtual ~IAudioErrorCallback() = default;
    // Must not block or call close() directly inside callback.
    virtual void on_audio_error(uint64_t stream_generation, int32_t error_code) noexcept = 0;
};

class IAudioBackend {
public:
    virtual ~IAudioBackend() = default;

    virtual int32_t open(const AudioStreamConfig& config,
                         IAudioInputCallback* input_cb,
                         IAudioOutputCallback* output_cb,
                         std::shared_ptr<IAudioErrorCallback> error_cb) noexcept = 0;
    virtual int32_t start() noexcept = 0;
    virtual int32_t stop() noexcept = 0;
    virtual void close() noexcept = 0;

    virtual bool is_running() const noexcept = 0;
    virtual int32_t actual_input_sample_rate() const noexcept = 0;
    virtual int32_t actual_output_sample_rate() const noexcept = 0;
    virtual uint64_t input_xrun_count() const noexcept = 0;
    virtual uint64_t output_xrun_count() const noexcept = 0;
    virtual double latency_ms() const noexcept = 0;
};

// Android Oboe factory (implemented in oboe_audio_backend.cpp when __ANDROID__ is defined).
std::unique_ptr<IAudioBackend> create_default_audio_backend();

// Deterministic host-test mock backend for Linux ctest.
class MockAudioBackend final : public IAudioBackend {
public:
    MockAudioBackend() noexcept = default;
    ~MockAudioBackend() override { close(); }

    MockAudioBackend(const MockAudioBackend&) = delete;
    MockAudioBackend& operator=(const MockAudioBackend&) = delete;

    int32_t open(const AudioStreamConfig& config,
                 IAudioInputCallback* input_cb,
                 IAudioOutputCallback* output_cb,
                 std::shared_ptr<IAudioErrorCallback> error_cb) noexcept override {
        if (config.sample_rate_hz <= 0 || config.frames_per_burst <= 0) {
            return MW_ERR_INVALID_ARG;
        }
        if (config.enable_input && config.input_channels != 1) {
            return MW_ERR_INVALID_ARG;
        }
        if (config.enable_output && config.output_channels != 2) {
            return MW_ERR_INVALID_ARG;
        }
        if (is_open_.load(std::memory_order_acquire)) {
            return MW_ERR_INVALID_STATE;
        }
        const int32_t fail_status = fail_open_status_.load(std::memory_order_acquire);
        if (fail_status != MW_OK) {
            return fail_status;
        }
        config_ = config;
        input_cb_ = input_cb;
        output_cb_ = output_cb;
        error_cb_ = std::move(error_cb);
        actual_in_sr_.store(forced_input_sr_ > 0 ? forced_input_sr_ : config.sample_rate_hz,
                            std::memory_order_relaxed);
        actual_out_sr_.store(config.sample_rate_hz, std::memory_order_relaxed);
        input_xruns_.store(0, std::memory_order_relaxed);
        output_xruns_.store(0, std::memory_order_relaxed);
        pump_count_.store(0, std::memory_order_relaxed);
        last_error_.store(MW_OK, std::memory_order_relaxed);
        is_open_.store(true, std::memory_order_release);
        return MW_OK;
    }

    int32_t start() noexcept override {
        if (!is_open_.load(std::memory_order_acquire)) {
            return MW_ERR_INVALID_STATE;
        }
        is_running_.store(true, std::memory_order_release);
        return MW_OK;
    }

    int32_t stop() noexcept override {
        is_running_.store(false, std::memory_order_release);
        return MW_OK;
    }

    void close() noexcept override {
        is_running_.store(false, std::memory_order_release);
        is_open_.store(false, std::memory_order_release);
        input_cb_ = nullptr;
        output_cb_ = nullptr;
        error_cb_.reset();
    }

    bool is_running() const noexcept override { return is_running_.load(std::memory_order_acquire); }
    int32_t actual_input_sample_rate() const noexcept override {
        return actual_in_sr_.load(std::memory_order_relaxed);
    }
    int32_t actual_output_sample_rate() const noexcept override {
        return actual_out_sr_.load(std::memory_order_relaxed);
    }
    uint64_t input_xrun_count() const noexcept override { return input_xruns_.load(std::memory_order_relaxed); }
    uint64_t output_xrun_count() const noexcept override { return output_xruns_.load(std::memory_order_relaxed); }
    double latency_ms() const noexcept override { return latency_ms_.load(std::memory_order_relaxed); }

    int32_t pump_duplex(const int16_t* mic_in, int16_t* out_stereo_lr, int32_t num_frames) noexcept {
        if (num_frames < 0) {
            return MW_ERR_INVALID_ARG;
        }
        if (!is_running_.load(std::memory_order_acquire)) {
            return MW_ERR_INVALID_STATE;
        }
        if (num_frames == 0) {
            return MW_OK;
        }
        if (config_.enable_output && output_cb_ != nullptr && out_stereo_lr != nullptr) {
            output_cb_->on_audio_output(out_stereo_lr, num_frames);
        } else if (out_stereo_lr != nullptr) {
            std::memset(out_stereo_lr, 0, static_cast<size_t>(num_frames) * 2u * sizeof(int16_t));
        }
        if (config_.enable_input && input_cb_ != nullptr && mic_in != nullptr) {
            input_cb_->on_audio_input(mic_in, num_frames);
        }
        pump_count_.fetch_add(1u, std::memory_order_relaxed);
        return MW_OK;
    }

    void inject_error(int32_t err) noexcept {
        last_error_.store(err, std::memory_order_release);
        if (err == MW_ERR_AUDIO_DISCONNECTED || err == MW_ERR_AUDIO_FOCUS_LOST) {
            is_running_.store(false, std::memory_order_release);
        }
        auto cb = error_cb_;
        if (cb != nullptr) {
            cb->on_audio_error(config_.stream_generation, err);
        }
    }

    void set_fail_open_status(int32_t status) noexcept { fail_open_status_.store(status, std::memory_order_release); }
    void set_forced_input_sample_rate(int32_t sr) noexcept { forced_input_sr_ = sr; }
    void set_latency_ms(double ms) noexcept { latency_ms_.store(ms, std::memory_order_relaxed); }
    bool is_open() const noexcept { return is_open_.load(std::memory_order_acquire); }
    uint64_t pump_count() const noexcept { return pump_count_.load(std::memory_order_relaxed); }
    const AudioStreamConfig& config() const noexcept { return config_; }

private:
    AudioStreamConfig config_{};
    IAudioInputCallback* input_cb_ = nullptr;
    IAudioOutputCallback* output_cb_ = nullptr;
    std::shared_ptr<IAudioErrorCallback> error_cb_;
    int32_t forced_input_sr_ = 0;
    std::atomic<bool> is_open_{false};
    std::atomic<bool> is_running_{false};
    std::atomic<int32_t> fail_open_status_{MW_OK};
    std::atomic<int32_t> last_error_{MW_OK};
    std::atomic<int32_t> actual_in_sr_{kDefaultAudioSampleRateHz};
    std::atomic<int32_t> actual_out_sr_{kDefaultAudioSampleRateHz};
    std::atomic<uint64_t> input_xruns_{0};
    std::atomic<uint64_t> output_xruns_{0};
    std::atomic<uint64_t> pump_count_{0};
    std::atomic<double> latency_ms_{0.0};
};

}  // namespace miswolf

#endif  // MISWOLF_AUDIO_BACKEND_H
