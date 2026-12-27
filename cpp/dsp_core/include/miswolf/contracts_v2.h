#ifndef MISWOLF_CONTRACTS_V2_H
#define MISWOLF_CONTRACTS_V2_H

#include <cstddef>
#include <cstdint>
#include <limits>
#include <type_traits>
#include <vector>

namespace miswolf {

constexpr uint32_t kFormatVersionV2 = 2u;
constexpr uint32_t kHeaderSizeV2 = 128u;
constexpr uint32_t kDspAlgoVersionCurrent = 1u;
constexpr uint32_t kSampleRateHz = 48000u;
constexpr uint16_t kFrameSizeSamples = 2048u;
constexpr uint16_t kHopSamples = 480u;
constexpr uint16_t kWindowCenterOffset = 1024u;
constexpr uint16_t kNumChannels = 12u;
constexpr uint8_t kLayoutChannelMajorSoaF32Le = 1u;

constexpr uint32_t kMaxFrames = 60000u;
constexpr uint32_t kMaxTotalSamples = 28800000u;
constexpr uint32_t kMaxPhrases = 2048u;
constexpr uint32_t kMaxGuideNotes = 8192u;
constexpr uint32_t kMaxVibratoSpans = 2048u;
constexpr uint32_t kMaxScoopSpans = 8192u;
constexpr size_t kMinBinaryBytes = 132u;
constexpr size_t kMaxTheoreticalBinaryBytes = 3292388u;
constexpr size_t kDirectBufferCapacityBytes = 3407872u;

enum MwStatus : int32_t {
    MW_OK = 0,
    MW_ERR_INVALID_ARG = -101,
    MW_ERR_INVALID_STATE = -102,
    MW_ERR_BUFFER_TOO_SMALL = -103,
    MW_ERR_SONG_TOO_LONG = -104,
    MW_ERR_CANCELLED = -105,
    MW_ERR_BUSY = -106,
    MW_ERR_AUDIO_OPEN_FAILED = -201,
    MW_ERR_AUDIO_DISCONNECTED = -202,
    MW_ERR_AUDIO_FOCUS_LOST = -203,
    MW_ERR_AUDIO_ZERO_SILENCE = -204,
    MW_ERR_CALIBRATION_LOW_SNR = -205,
    MW_ERR_AUDIO_TIMEOUT = -206,
    MW_ERR_CRC_MISMATCH = -301,
    MW_ERR_VERSION_MISMATCH = -302,
    MW_ERR_NON_FINITE_DETECTED = -303,
    MW_ERR_FORMAT_CORRUPT = -304,
    MW_ERR_IO_FAILED = -401,
    MW_ERR_OUT_OF_MEMORY = -402,
    MW_ERR_DISK_FULL = -403,
    MW_ERR_INTERNAL = -500,
};

static_assert(MW_ERR_BUSY != MW_ERR_INVALID_STATE, "MwStatus codes must be unique");
static_assert(MW_ERR_AUDIO_TIMEOUT != MW_ERR_CALIBRATION_LOW_SNR, "MwStatus codes must be unique");
static_assert(MW_ERR_DISK_FULL != MW_ERR_OUT_OF_MEMORY, "MwStatus codes must be unique");

enum MwRealtimePitchSlot : uint32_t {
    MW_RT_F0_MIDI = 0,
    MW_RT_SMOOTHED_F0_MIDI = 1,
    MW_RT_PITCH_CONFIDENCE = 2,
    MW_RT_VOICED_FLAG = 3,
    MW_RT_RMS_DBFS = 4,
    MW_RT_CLIPPING_FLAG = 5,
    MW_RT_DISCONTINUITY_FLAG = 6,
    MW_RT_FLOAT_COUNT = 7,
};

enum MwChannel : uint32_t {
    MW_CH_F0_MIDI = 0,
    MW_CH_PITCH_CONF = 1,
    MW_CH_VOICED_MASK = 2,
    MW_CH_RMS_DBFS = 3,
    MW_CH_HNR_DB = 4,
    MW_CH_CPP_DB = 5,
    MW_CH_SPECTRAL_FLUX = 6,
    MW_CH_SINGER_CORE_DB = 7,
    MW_CH_CENTROID_HZ = 8,
    MW_CH_H1_H2_DB = 9,
    MW_CH_JITTER_PCT = 10,
    MW_CH_SHIMMER_PCT = 11,
};

enum MwFrameFlags : uint8_t {
    FLAG_VOICED = 0x01u,
    FLAG_H1_H2_VALID = 0x02u,
    FLAG_JITTER_SHIMMER_VALID = 0x04u,
    FLAG_CLIPPED = 0x08u,
    FLAG_DISCONTINUITY = 0x10u,
    FLAG_GAP_FILLED = 0x20u,
    FLAG_RESERVED_MASK = 0xC0u,
};

enum MwSourceType : uint8_t {
    MW_SOURCE_UMXHQ_VOCALS = 1u,
    MW_SOURCE_HTDEMUCS_VOCALS = 2u,
    MW_SOURCE_USER_TAKE = 3u,
};

constexpr uint8_t kSourceMaskRef = (1u << MW_SOURCE_UMXHQ_VOCALS) | (1u << MW_SOURCE_HTDEMUCS_VOCALS);
constexpr uint8_t kSourceMaskUser = (1u << MW_SOURCE_USER_TAKE);

constexpr uint32_t kGlobalFlagTuningEstimated = 0x01u;
constexpr uint32_t kGlobalFlagNuanceExtracted = 0x02u;
constexpr uint32_t kGlobalFlagAllowedMask = 0x03u;

constexpr uint16_t kNoteFlagHighConfNuanceEligible = 0x01u;
constexpr uint16_t kNoteFlagAllowedMask = 0x01u;

struct MwSectionDesc {
    uint32_t offset_bytes;
    uint32_t count;
    uint32_t stride_bytes;
};

struct MwRefHeaderV2 {
    char magic[4];
    uint16_t format_version;
    uint16_t header_size;
    uint32_t dsp_algo_version;
    uint32_t sample_rate;
    uint16_t frame_size;
    uint16_t hop_samples;
    uint16_t window_center_offset;
    uint16_t num_channels;
    uint8_t layout;
    uint8_t source_type;
    uint16_t reserved0;
    uint32_t frame_count;
    uint32_t global_valid_flags;
    float tuning_offset_cent;
    MwSectionDesc sec_soa_features;
    MwSectionDesc sec_frame_flags;
    MwSectionDesc sec_phrase_boundaries;
    MwSectionDesc sec_guide_notes;
    MwSectionDesc sec_ref_vibrato_spans;
    MwSectionDesc sec_ref_scoop_spans;
    uint32_t payload_total_bytes;
    uint32_t total_samples;
    uint32_t reserved1[2];
};

struct MwPhraseBoundary {
    uint32_t start_frame;
    uint32_t end_frame;
};

struct MwGuideNote {
    uint32_t start_frame;
    uint32_t end_frame;
    int16_t target_midi_q;
    uint16_t note_flags;
    float median_midi_f32;
    float mean_pitch_conf;
};

struct MwVibratoSpan {
    uint32_t note_index;
    uint32_t start_frame;
    uint32_t end_frame;
    float rate_hz;
    float extent_cent;
};

struct MwScoopSpan {
    uint32_t note_index;
    uint32_t start_frame;
    uint32_t end_frame;
    float depth_cent;
};

// ABI and layout guarantees required by DD-1 §3.2.
static_assert(sizeof(float) == 4 && std::numeric_limits<float>::is_iec559,
              "IEEE-754 32-bit float required");
static_assert(sizeof(MwSectionDesc) == 12 && alignof(MwSectionDesc) == 4, "MwSectionDesc layout");
static_assert(sizeof(MwRefHeaderV2) == 128 && alignof(MwRefHeaderV2) == 4, "MwRefHeaderV2 layout");
static_assert(sizeof(MwPhraseBoundary) == 8 && alignof(MwPhraseBoundary) == 4, "MwPhraseBoundary layout");
static_assert(sizeof(MwGuideNote) == 20 && alignof(MwGuideNote) == 4, "MwGuideNote layout");
static_assert(sizeof(MwVibratoSpan) == 20 && alignof(MwVibratoSpan) == 4, "MwVibratoSpan layout");
static_assert(sizeof(MwScoopSpan) == 16 && alignof(MwScoopSpan) == 4, "MwScoopSpan layout");

static_assert(offsetof(MwRefHeaderV2, magic) == 0x00, "offset magic");
static_assert(offsetof(MwRefHeaderV2, format_version) == 0x04, "offset format_version");
static_assert(offsetof(MwRefHeaderV2, header_size) == 0x06, "offset header_size");
static_assert(offsetof(MwRefHeaderV2, dsp_algo_version) == 0x08, "offset dsp_algo_version");
static_assert(offsetof(MwRefHeaderV2, sample_rate) == 0x0C, "offset sample_rate");
static_assert(offsetof(MwRefHeaderV2, frame_size) == 0x10, "offset frame_size");
static_assert(offsetof(MwRefHeaderV2, hop_samples) == 0x12, "offset hop_samples");
static_assert(offsetof(MwRefHeaderV2, window_center_offset) == 0x14, "offset window_center_offset");
static_assert(offsetof(MwRefHeaderV2, num_channels) == 0x16, "offset num_channels");
static_assert(offsetof(MwRefHeaderV2, layout) == 0x18, "offset layout");
static_assert(offsetof(MwRefHeaderV2, source_type) == 0x19, "offset source_type");
static_assert(offsetof(MwRefHeaderV2, reserved0) == 0x1A, "offset reserved0");
static_assert(offsetof(MwRefHeaderV2, frame_count) == 0x1C, "offset frame_count");
static_assert(offsetof(MwRefHeaderV2, global_valid_flags) == 0x20, "offset global_valid_flags");
static_assert(offsetof(MwRefHeaderV2, tuning_offset_cent) == 0x24, "offset tuning_offset_cent");
static_assert(offsetof(MwRefHeaderV2, sec_soa_features) == 0x28, "offset sec_soa_features");
static_assert(offsetof(MwRefHeaderV2, sec_frame_flags) == 0x34, "offset sec_frame_flags");
static_assert(offsetof(MwRefHeaderV2, sec_phrase_boundaries) == 0x40, "offset sec_phrase_boundaries");
static_assert(offsetof(MwRefHeaderV2, sec_guide_notes) == 0x4C, "offset sec_guide_notes");
static_assert(offsetof(MwRefHeaderV2, sec_ref_vibrato_spans) == 0x58, "offset sec_ref_vibrato_spans");
static_assert(offsetof(MwRefHeaderV2, sec_ref_scoop_spans) == 0x64, "offset sec_ref_scoop_spans");
static_assert(offsetof(MwRefHeaderV2, payload_total_bytes) == 0x70, "offset payload_total_bytes");
static_assert(offsetof(MwRefHeaderV2, total_samples) == 0x74, "offset total_samples");
static_assert(offsetof(MwRefHeaderV2, reserved1) == 0x78, "offset reserved1");

static_assert(std::is_trivially_copyable_v<MwSectionDesc> && std::is_standard_layout_v<MwSectionDesc>);
static_assert(std::is_trivially_copyable_v<MwRefHeaderV2> && std::is_standard_layout_v<MwRefHeaderV2>);
static_assert(std::is_trivially_copyable_v<MwPhraseBoundary> && std::is_standard_layout_v<MwPhraseBoundary>);
static_assert(std::is_trivially_copyable_v<MwGuideNote> && std::is_standard_layout_v<MwGuideNote>);
static_assert(std::is_trivially_copyable_v<MwVibratoSpan> && std::is_standard_layout_v<MwVibratoSpan>);
static_assert(std::is_trivially_copyable_v<MwScoopSpan> && std::is_standard_layout_v<MwScoopSpan>);

struct ExtractedFeaturesNative {
    uint8_t source_type = MW_SOURCE_UMXHQ_VOCALS;
    uint32_t frame_count = 0;
    uint32_t total_samples = 0;
    uint32_t global_valid_flags = 0;
    float tuning_offset_cent = 0.0f;
    std::vector<float> soa_features;
    std::vector<uint8_t> frame_flags;
    std::vector<MwPhraseBoundary> phrase_boundaries;
    std::vector<MwGuideNote> guide_notes;
    std::vector<MwVibratoSpan> vibrato_spans;
    std::vector<MwScoopSpan> scoop_spans;
};

uint32_t crc32_ieee(const uint8_t* data, size_t len) noexcept;

MwStatus serialize_ref_features_v2(const ExtractedFeaturesNative& feat,
                                   uint8_t* dst,
                                   size_t cap,
                                   size_t* out_written,
                                   bool include_crc32) noexcept;

MwStatus parse_ref_features_v2(const uint8_t* src,
                               size_t len,
                               uint8_t expected_source_mask,
                               bool verify_crc32,
                               ExtractedFeaturesNative* out) noexcept;

}  // namespace miswolf

#endif  // MISWOLF_CONTRACTS_V2_H
