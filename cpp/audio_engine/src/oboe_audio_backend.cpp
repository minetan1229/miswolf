#ifdef __ANDROID__

#include "miswolf/audio_backend.h"

#include <oboe/Oboe.h>

#include <atomic>
#include <cstring>
#include <memory>

namespace miswolf {

namespace {

int32_t map_oboe_error(oboe::Result result) noexcept {
    if (result == oboe::Result::ErrorDisconnected) {
        return MW_ERR_AUDIO_DISCONNECTED;
    }
    return MW_ERR_AUDIO_OPEN_FAILED;
}

class OboeAudioBackend final : public IAudioBackend {
public:
    OboeAudioBackend() = default;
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
        input_cb_ = input_cb;
        output_cb_ = output_cb;

        if (config.enable_output) {
            out_data_cb_ = std::make_shared<OutputDataCallback>(this);
            out_err_cb_ = std::make_shared<StreamErrorCallback>(&is_running_, config.stream_generation, error_cb);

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
                ->setUsage(oboe::Usage::Media)
                ->setContentType(oboe::ContentType::Music)
                ->setDataCallback(out_data_cb_)
                ->setErrorCallback(out_err_cb_);

            oboe::Result r = out_builder.openStream(output_stream_);
            if (r != oboe::Result::OK || output_stream_ == nullptr) {
                close();
                return MW_ERR_AUDIO_OPEN_FAILED;
            }
            actual_out_sr_.store(output_stream_->getSampleRate(), std::memory_order_relaxed);
        }

        if (config.enable_input) {
            in_data_cb_ = std::make_shared<InputDataCallback>(this);
            in_err_cb_ = std::make_shared<StreamErrorCallback>(&is_running_, config.stream_generation, error_cb);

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
        if (output_stream_ != nullptr) {
            const oboe::Result r = output_stream_->requestStart();
            if (r != oboe::Result::OK) {
                return map_oboe_error(r);
            }
        }
        if (input_stream_ != nullptr) {
            const oboe::Result r = input_stream_->requestStart();
            if (r != oboe::Result::OK) {
                if (output_stream_ != nullptr) {
                    output_stream_->requestStop();
                }
                return map_oboe_error(r);
            }
        }
        is_running_.store(true, std::memory_order_release);
        return MW_OK;
    }

    int32_t stop() noexcept override {
        is_running_.store(false, std::memory_order_release);
        if (input_stream_ != nullptr) {
            input_stream_->requestStop();
        }
        if (output_stream_ != nullptr) {
            output_stream_->requestStop();
        }
        return MW_OK;
    }

    void close() noexcept override {
        is_running_.store(false, std::memory_order_release);
        is_open_.store(false, std::memory_order_release);
        if (input_stream_ != nullptr) {
            input_stream_->close();
            input_stream_.reset();
        }
        if (output_stream_ != nullptr) {
            output_stream_->close();
            output_stream_.reset();
        }
        in_data_cb_.reset();
        out_data_cb_.reset();
        in_err_cb_.reset();
        out_err_cb_.reset();
        input_cb_ = nullptr;
        output_cb_ = nullptr;
    }

    bool is_running() const noexcept override { return is_running_.load(std::memory_order_acquire); }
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
        explicit InputDataCallback(OboeAudioBackend* owner) noexcept : owner_(owner) {}
        oboe::DataCallbackResult onAudioReady(oboe::AudioStream* /*stream*/,
                                              void* audio_data,
                                              int32_t num_frames) override {
            if (owner_->input_cb_ != nullptr && audio_data != nullptr && num_frames > 0) {
                owner_->input_cb_->on_audio_input(static_cast<const int16_t*>(audio_data), num_frames);
            }
            return oboe::DataCallbackResult::Continue;
        }

    private:
        OboeAudioBackend* owner_;
    };

    class OutputDataCallback final : public oboe::AudioStreamDataCallback {
    public:
        explicit OutputDataCallback(OboeAudioBackend* owner) noexcept : owner_(owner) {}
        oboe::DataCallbackResult onAudioReady(oboe::AudioStream* /*stream*/,
                                              void* audio_data,
                                              int32_t num_frames) override {
            if (audio_data != nullptr && num_frames > 0) {
                auto* dst = static_cast<int16_t*>(audio_data);
                if (owner_->output_cb_ != nullptr) {
                    owner_->output_cb_->on_audio_output(dst, num_frames);
                } else {
                    std::memset(dst, 0, static_cast<size_t>(num_frames) * 2u * sizeof(int16_t));
                }
            }
            return oboe::DataCallbackResult::Continue;
        }

    private:
        OboeAudioBackend* owner_;
    };

    // DD-3 §1.2: shared_ptr lifetime safety + onErrorBeforeClose / onErrorAfterClose separation.
    class StreamErrorCallback final : public oboe::AudioStreamErrorCallback {
    public:
        StreamErrorCallback(std::atomic<bool>* running_flag,
                            uint64_t stream_generation,
                            std::shared_ptr<IAudioErrorCallback> error_cb) noexcept
            : running_flag_(running_flag),
              stream_generation_(stream_generation),
              error_cb_(std::move(error_cb)) {}

        bool onError(oboe::AudioStream* /*stream*/, oboe::Result /*error*/) override {
            return false;  // Let Oboe invoke onErrorBeforeClose -> close -> onErrorAfterClose.
        }

        void onErrorBeforeClose(oboe::AudioStream* /*stream*/, oboe::Result /*error*/) override {
            if (running_flag_ != nullptr) {
                running_flag_->store(false, std::memory_order_release);
            }
        }

        void onErrorAfterClose(oboe::AudioStream* /*stream*/, oboe::Result error) override {
            if (error_cb_ != nullptr) {
                error_cb_->on_audio_error(stream_generation_, map_oboe_error(error));
            }
        }

    private:
        std::atomic<bool>* running_flag_;
        uint64_t stream_generation_;
        std::shared_ptr<IAudioErrorCallback> error_cb_;
    };

    AudioStreamConfig config_{};
    IAudioInputCallback* input_cb_ = nullptr;
    IAudioOutputCallback* output_cb_ = nullptr;
    std::shared_ptr<oboe::AudioStream> input_stream_;
    std::shared_ptr<oboe::AudioStream> output_stream_;
    std::shared_ptr<InputDataCallback> in_data_cb_;
    std::shared_ptr<OutputDataCallback> out_data_cb_;
    std::shared_ptr<StreamErrorCallback> in_err_cb_;
    std::shared_ptr<StreamErrorCallback> out_err_cb_;
    std::atomic<bool> is_open_{false};
    std::atomic<bool> is_running_{false};
    std::atomic<int32_t> actual_in_sr_{kDefaultAudioSampleRateHz};
    std::atomic<int32_t> actual_out_sr_{kDefaultAudioSampleRateHz};
};

}  // namespace

std::unique_ptr<IAudioBackend> create_default_audio_backend() {
    return std::make_unique<OboeAudioBackend>();
}

}  // namespace miswolf

#endif  // __ANDROID__
