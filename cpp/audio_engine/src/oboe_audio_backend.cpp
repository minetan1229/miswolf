#ifdef __ANDROID__

#include "miswolf/audio_backend.h"

#include <oboe/Oboe.h>

#include <atomic>
#include <chrono>
#include <cstring>
#include <memory>
#include <thread>

namespace miswolf {

namespace {

int32_t map_oboe_error(oboe::Result result) noexcept {
    if (result == oboe::Result::ErrorDisconnected) {
        return MW_ERR_AUDIO_DISCONNECTED;
    }
    return MW_ERR_AUDIO_OPEN_FAILED;
}

// Shared lock-free callback state owned by both OboeAudioBackend and Oboe callbacks.
// Prevents dangling `this` pointers if Oboe invokes a callback concurrently with close().
struct CallbackState {
    std::atomic<bool> active{false};
    std::atomic<bool> running{false};
    std::atomic<int32_t> inflight_callbacks{0};
    std::atomic<IAudioInputCallback*> input_cb{nullptr};
    std::atomic<IAudioOutputCallback*> output_cb{nullptr};
};

class OboeAudioBackend final : public IAudioBackend {
public:
    OboeAudioBackend() : cb_state_(std::make_shared<CallbackState>()) {}
    ~OboeAudioBackend() override { close(); }

    OboeAudioBackend(const OboeAudioBackend&) = delete;
    OboeAudioBackend& operator=(const OboeAudioBackend&) = delete;

    int32_t open(const AudioStreamConfig& config,
                 IAudioInputCallback* input_cb,
                 IAudioOutputCallback* output_cb,
                 std::shared_ptr<IAudioErrorCallback> error_cb) noexcept override {
        if (config.sample_rate_hz <= 0 || config.frames_per_burst <= 0) {
            return MW_ERR_INVALID_ARG;
        }
        if (is_open_.load(std::memory_order_acquire)) {
            return MW_ERR_INVALID_STATE;
        }

        config_ = config;
        cb_state_ = std::make_shared<CallbackState>();
        cb_state_->input_cb.store(input_cb, std::memory_order_release);
        cb_state_->output_cb.store(output_cb, std::memory_order_release);
        cb_state_->running.store(false, std::memory_order_release);
        cb_state_->active.store(true, std::memory_order_seq_cst);

        if (config.enable_output) {
            out_data_cb_ = std::make_shared<OutputDataCallback>(cb_state_);
            out_err_cb_ = std::make_shared<StreamErrorCallback>(cb_state_, config.stream_generation, error_cb);

            oboe::AudioStreamBuilder out_builder;
            out_builder.setDirection(oboe::Direction::Output)
                ->setAudioApi(oboe::AudioApi::Unspecified)
                ->setPerformanceMode(config.low_latency ? oboe::PerformanceMode::LowLatency
                                                        : oboe::PerformanceMode::None)
                ->setSharingMode(config.exclusive_mode ? oboe::SharingMode::Exclusive
                                                       : oboe::SharingMode::Shared)
                ->setFormat(oboe::AudioFormat::I16)
                ->setChannelCount(oboe::ChannelCount::Stereo)
                ->setSampleRate(config.sample_rate_hz)
                ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
                ->setUsage(oboe::Usage::Media)
                ->setContentType(oboe::ContentType::Music)
                ->setDataCallback(out_data_cb_)
                ->setErrorCallback(out_err_cb_);

            oboe::Result r = out_builder.openStream(output_stream_);
            if (r != oboe::Result::OK || output_stream_ == nullptr) {
                close();
                return MW_ERR_AUDIO_OPEN_FAILED;
            }
            if (output_stream_->getSampleRate() != config.sample_rate_hz && config.low_latency) {
                output_stream_->close();
                output_stream_.reset();
                out_builder.setPerformanceMode(oboe::PerformanceMode::None)
                    ->setSharingMode(oboe::SharingMode::Shared);
                r = out_builder.openStream(output_stream_);
                if (r != oboe::Result::OK || output_stream_ == nullptr) {
                    close();
                    return MW_ERR_AUDIO_OPEN_FAILED;
                }
            }
            actual_out_sr_.store(output_stream_->getSampleRate(), std::memory_order_relaxed);
        }

        if (config.enable_input) {
            in_data_cb_ = std::make_shared<InputDataCallback>(cb_state_);
            in_err_cb_ = std::make_shared<StreamErrorCallback>(cb_state_, config.stream_generation, error_cb);

            oboe::AudioStreamBuilder in_builder;
            in_builder.setDirection(oboe::Direction::Input)
                ->setAudioApi(oboe::AudioApi::Unspecified)
                ->setPerformanceMode(config.low_latency ? oboe::PerformanceMode::LowLatency
                                                        : oboe::PerformanceMode::None)
                ->setSharingMode(config.exclusive_mode ? oboe::SharingMode::Exclusive
                                                       : oboe::SharingMode::Shared)
                ->setFormat(oboe::AudioFormat::I16)
                ->setChannelCount(oboe::ChannelCount::Mono)
                ->setSampleRate(config.sample_rate_hz)
                ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
                ->setInputPreset(oboe::InputPreset::Unprocessed)
                ->setDataCallback(in_data_cb_)
                ->setErrorCallback(in_err_cb_);

            oboe::Result r = in_builder.openStream(input_stream_);
            if (r != oboe::Result::OK) {
                in_builder.setInputPreset(oboe::InputPreset::VoiceRecognition);
                r = in_builder.openStream(input_stream_);
                if (r != oboe::Result::OK || input_stream_ == nullptr) {
                    close();
                    return MW_ERR_AUDIO_OPEN_FAILED;
                }
            }
            // DD-3 §1.1: mono input channel is mandatory.
            if (input_stream_->getChannelCount() != oboe::ChannelCount::Mono) {
                close();
                return MW_ERR_AUDIO_OPEN_FAILED;
            }
            actual_in_sr_.store(input_stream_->getSampleRate(), std::memory_order_relaxed);
        }

        is_open_.store(true, std::memory_order_release);
        return MW_OK;
    }

    int32_t start() noexcept override {
        if (!is_open_.load(std::memory_order_acquire)) {
            return MW_ERR_INVALID_STATE;
        }
        cb_state_->active.store(true, std::memory_order_seq_cst);
        if (output_stream_ != nullptr) {
            const oboe::Result r = output_stream_->requestStart();
            if (r != oboe::Result::OK) {
                cb_state_->active.store(false, std::memory_order_seq_cst);
                return map_oboe_error(r);
            }
        }
        if (input_stream_ != nullptr) {
            const oboe::Result r = input_stream_->requestStart();
            if (r != oboe::Result::OK) {
                cb_state_->active.store(false, std::memory_order_seq_cst);
                if (output_stream_ != nullptr) {
                    output_stream_->requestStop();
                }
                return map_oboe_error(r);
            }
        }
        cb_state_->running.store(true, std::memory_order_release);
        return MW_OK;
    }

    int32_t stop() noexcept override {
        cb_state_->running.store(false, std::memory_order_release);
        if (input_stream_ != nullptr) {
            input_stream_->requestStop();
        }
        if (output_stream_ != nullptr) {
            output_stream_->requestStop();
        }
        return MW_OK;
    }

    void close() noexcept override {
        // Gate off RT callbacks before closing Oboe streams.
        cb_state_->active.store(false, std::memory_order_seq_cst);
        cb_state_->running.store(false, std::memory_order_release);
        is_open_.store(false, std::memory_order_release);

        if (input_stream_ != nullptr) {
            input_stream_->close();
            input_stream_.reset();
        }
        if (output_stream_ != nullptr) {
            output_stream_->close();
            output_stream_.reset();
        }

        // Wait on non-RT thread for any in-flight RT callback to drain before clearing raw pointers.
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(500);
        int spin_count = 0;
        while (cb_state_->inflight_callbacks.load(std::memory_order_seq_cst) > 0 &&
               std::chrono::steady_clock::now() < deadline) {
            if (spin_count < 16) {
                ++spin_count;
                std::this_thread::yield();
            } else {
                std::this_thread::sleep_for(std::chrono::microseconds(200));
            }
        }

        cb_state_->input_cb.store(nullptr, std::memory_order_release);
        cb_state_->output_cb.store(nullptr, std::memory_order_release);

        in_data_cb_.reset();
        out_data_cb_.reset();
        in_err_cb_.reset();
        out_err_cb_.reset();
    }

    bool is_running() const noexcept override {
        return cb_state_->running.load(std::memory_order_acquire);
    }
    int32_t actual_input_sample_rate() const noexcept override {
        return actual_in_sr_.load(std::memory_order_relaxed);
    }
    int32_t actual_output_sample_rate() const noexcept override {
        return actual_out_sr_.load(std::memory_order_relaxed);
    }
    uint64_t input_xrun_count() const noexcept override {
        if (input_stream_ == nullptr) {
            return 0u;
        }
        const auto res = input_stream_->getXRunCount();
        return res ? static_cast<uint64_t>(res.value()) : 0u;
    }
    uint64_t output_xrun_count() const noexcept override {
        if (output_stream_ == nullptr) {
            return 0u;
        }
        const auto res = output_stream_->getXRunCount();
        return res ? static_cast<uint64_t>(res.value()) : 0u;
    }
    double latency_ms() const noexcept override {
        if (output_stream_ == nullptr) {
            return 0.0;
        }
        const auto res = output_stream_->calculateLatencyMillis();
        return res ? res.value() : 0.0;
    }

private:
    class InputDataCallback final : public oboe::AudioStreamDataCallback {
    public:
        explicit InputDataCallback(std::shared_ptr<CallbackState> state) noexcept
            : state_(std::move(state)) {}

        oboe::DataCallbackResult onAudioReady(oboe::AudioStream* /*stream*/,
                                              void* audio_data,
                                              int32_t num_frames) override {
            state_->inflight_callbacks.fetch_add(1, std::memory_order_seq_cst);
            oboe::DataCallbackResult result = oboe::DataCallbackResult::Continue;
            if (!state_->active.load(std::memory_order_seq_cst)) {
                result = oboe::DataCallbackResult::Stop;
            } else if (audio_data != nullptr && num_frames > 0) {
                IAudioInputCallback* cb = state_->input_cb.load(std::memory_order_acquire);
                if (cb != nullptr) {
                    cb->on_audio_input(static_cast<const int16_t*>(audio_data), num_frames);
                }
            }
            state_->inflight_callbacks.fetch_sub(1, std::memory_order_seq_cst);
            return result;
        }

    private:
        std::shared_ptr<CallbackState> state_;
    };

    class OutputDataCallback final : public oboe::AudioStreamDataCallback {
    public:
        explicit OutputDataCallback(std::shared_ptr<CallbackState> state) noexcept
            : state_(std::move(state)) {}

        oboe::DataCallbackResult onAudioReady(oboe::AudioStream* /*stream*/,
                                              void* audio_data,
                                              int32_t num_frames) override {
            state_->inflight_callbacks.fetch_add(1, std::memory_order_seq_cst);
            oboe::DataCallbackResult result = oboe::DataCallbackResult::Continue;
            if (!state_->active.load(std::memory_order_seq_cst)) {
                if (audio_data != nullptr && num_frames > 0) {
                    std::memset(audio_data, 0, static_cast<size_t>(num_frames) * 2u * sizeof(int16_t));
                }
                result = oboe::DataCallbackResult::Stop;
            } else if (audio_data != nullptr && num_frames > 0) {
                auto* dst = static_cast<int16_t*>(audio_data);
                IAudioOutputCallback* cb = state_->output_cb.load(std::memory_order_acquire);
                if (cb != nullptr) {
                    cb->on_audio_output(dst, num_frames);
                } else {
                    std::memset(dst, 0, static_cast<size_t>(num_frames) * 2u * sizeof(int16_t));
                }
            }
            state_->inflight_callbacks.fetch_sub(1, std::memory_order_seq_cst);
            return result;
        }

    private:
        std::shared_ptr<CallbackState> state_;
    };

    // DD-3 §1.2: shared_ptr lifetime safety + onErrorBeforeClose / onErrorAfterClose separation.
    class StreamErrorCallback final : public oboe::AudioStreamErrorCallback {
    public:
        StreamErrorCallback(std::shared_ptr<CallbackState> state,
                            uint64_t stream_generation,
                            std::shared_ptr<IAudioErrorCallback> error_cb) noexcept
            : state_(std::move(state)),
              stream_generation_(stream_generation),
              error_cb_(std::move(error_cb)) {}

        bool onError(oboe::AudioStream* /*stream*/, oboe::Result /*error*/) override {
            return false;  // Let Oboe invoke onErrorBeforeClose -> close -> onErrorAfterClose.
        }

        void onErrorBeforeClose(oboe::AudioStream* /*stream*/, oboe::Result /*error*/) override {
            if (state_ != nullptr) {
                state_->active.store(false, std::memory_order_seq_cst);
                state_->running.store(false, std::memory_order_release);
            }
        }

        void onErrorAfterClose(oboe::AudioStream* /*stream*/, oboe::Result error) override {
            if (error_cb_ != nullptr) {
                error_cb_->on_audio_error(stream_generation_, map_oboe_error(error));
            }
        }

    private:
        std::shared_ptr<CallbackState> state_;
        uint64_t stream_generation_;
        std::shared_ptr<IAudioErrorCallback> error_cb_;
    };

    AudioStreamConfig config_{};
    std::shared_ptr<CallbackState> cb_state_;
    std::shared_ptr<oboe::AudioStream> input_stream_;
    std::shared_ptr<oboe::AudioStream> output_stream_;
    std::shared_ptr<InputDataCallback> in_data_cb_;
    std::shared_ptr<OutputDataCallback> out_data_cb_;
    std::shared_ptr<StreamErrorCallback> in_err_cb_;
    std::shared_ptr<StreamErrorCallback> out_err_cb_;
    std::atomic<bool> is_open_{false};
    std::atomic<int32_t> actual_in_sr_{kDefaultAudioSampleRateHz};
    std::atomic<int32_t> actual_out_sr_{kDefaultAudioSampleRateHz};
};

}  // namespace

std::unique_ptr<IAudioBackend> create_default_audio_backend() {
    return std::make_unique<OboeAudioBackend>();
}

}  // namespace miswolf

#endif  // __ANDROID__
