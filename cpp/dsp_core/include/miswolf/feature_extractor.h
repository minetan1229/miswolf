#ifndef MISWOLF_FEATURE_EXTRACTOR_H
#define MISWOLF_FEATURE_EXTRACTOR_H

#include <array>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <vector>

#include "miswolf/contracts_v2.h"
#include "miswolf/frame_frontend.h"

namespace miswolf {

struct ExtractConfig {
    uint8_t source_type = MW_SOURCE_UMXHQ_VOCALS;
    float noise_floor_dbfs = -75.0f;
    bool agc_suspected = false;
    const uint8_t* discontinuity_mask = nullptr;
    size_t discontinuity_mask_len = 0;
};

// Streaming PCM reader interface for OfflineFeatureExtractor (avoids 110 MiB full-song expansion).
class PcmReader {
public:
    virtual ~PcmReader() = default;
    virtual size_t read(float* dst, size_t max_samples) = 0;
    virtual size_t total_samples_hint() const { return 0; }
};

class MemoryPcmReader final : public PcmReader {
public:
    MemoryPcmReader(const float* data, size_t count) noexcept : data_(data), count_(count), pos_(0) {}

    size_t read(float* dst, size_t max_samples) override;
    size_t total_samples_hint() const override { return count_; }

private:
    const float* data_ = nullptr;
    size_t count_ = 0;
    size_t pos_ = 0;
};

// Incremental per-frame accumulator for recording worker thread (DD-2 §1 & §2).
// Uses a 64-frame L1-resident AoS staging buffer (3 KiB) before flushing to 12ch SoA.
class IncrementalTakeAccumulator {
public:
    IncrementalTakeAccumulator() = default;

    void init(uint32_t expected_frames_hint = 0, bool allocate_frontend = true);
    void reset() noexcept;

    // Standalone convenience entry point (runs internal FrameFrontend).
    MwStatus push_frame(const float* samples_2048,
                        bool discontinuity,
                        bool compute_h1_h2_candidate = true);

    // Single-FFT seam for DspWorkerThread (DD-3 §1.3): consumes an already-computed FrameFrontendOutput.
    MwStatus push_frontend_output(const FrameFrontendOutput& fe);

    MwStatus finalize(const ExtractConfig& cfg,
                      uint32_t total_samples,
                      const std::atomic<bool>* cancel_flag,
                      std::atomic<int32_t>* progress_pct,
                      ExtractedFeaturesNative* out,
                      uint32_t* out_non_finite_count = nullptr);

    uint32_t frame_count() const noexcept { return frame_count_; }
    uint32_t non_finite_count() const noexcept { return non_finite_count_; }
    uint32_t clipped_frame_count() const noexcept { return clipped_frame_count_; }
    uint32_t provisional_voiced_frame_count() const noexcept { return provisional_voiced_frame_count_; }
    uint32_t provisional_voiced_clipped_count() const noexcept { return provisional_voiced_clipped_count_; }

private:
    static constexpr size_t kStagingFrames = 64u;

    void flush_staging();

    FrameFrontend frontend_;
    FrameFrontendOutput frame_out_{};

    std::array<std::array<float, kNumChannels>, kStagingFrames> staging_aos_{};
    std::array<uint8_t, kStagingFrames> staging_flags_{};
    std::array<FrameYinCandidates, kStagingFrames> staging_yin_{};
    std::array<float, kStagingFrames> staging_h1_h2_ref_f0_{};
    size_t staging_count_ = 0;

    std::array<std::vector<float>, kNumChannels> soa_channels_{};
    std::vector<uint8_t> frame_flags_;
    std::vector<FrameYinCandidates> yin_candidates_;
    std::vector<float> h1_h2_ref_f0_midi_;
    uint32_t frame_count_ = 0;
    uint32_t non_finite_count_ = 0;
    uint32_t clipped_frame_count_ = 0;
    uint32_t provisional_voiced_frame_count_ = 0;
    uint32_t provisional_voiced_clipped_count_ = 0;
    bool initialized_ = false;
};

// Offline streaming feature extractor (1-second chunks: 48,000 + 2,048 overlap).
// Completely re-entrant (no global/static mutable state).
class OfflineFeatureExtractor {
public:
    OfflineFeatureExtractor() = default;

    MwStatus extract_streaming(PcmReader& reader,
                               const ExtractConfig& cfg,
                               const std::atomic<bool>* cancel_flag,
                               std::atomic<int32_t>* progress_pct,
                               ExtractedFeaturesNative* out,
                               uint32_t* out_non_finite_count = nullptr);
};

// Convenience serializer wrapper matching DD-2 §2 naming.
class RefFeaturesSerializer {
public:
    static MwStatus write_v2(const ExtractedFeaturesNative& feat,
                             uint8_t* dst,
                             size_t cap,
                             size_t* out_written,
                             bool include_crc32) noexcept {
        return serialize_ref_features_v2(feat, dst, cap, out_written, include_crc32);
    }
};

}  // namespace miswolf

#endif  // MISWOLF_FEATURE_EXTRACTOR_H
