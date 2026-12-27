#include "miswolf/contracts_v2.h"

#include <cmath>
#include <cstring>

namespace miswolf {
namespace {

constexpr uint64_t align4(uint64_t n) noexcept {
    return (n + 3ull) & ~3ull;
}

inline void write_u16_le(uint8_t* dst, uint16_t v) noexcept {
    dst[0] = static_cast<uint8_t>(v & 0xFFu);
    dst[1] = static_cast<uint8_t>((v >> 8u) & 0xFFu);
}

inline void write_i16_le(uint8_t* dst, int16_t v) noexcept {
    write_u16_le(dst, static_cast<uint16_t>(v));
}

inline void write_u32_le(uint8_t* dst, uint32_t v) noexcept {
    dst[0] = static_cast<uint8_t>(v & 0xFFu);
    dst[1] = static_cast<uint8_t>((v >> 8u) & 0xFFu);
    dst[2] = static_cast<uint8_t>((v >> 16u) & 0xFFu);
    dst[3] = static_cast<uint8_t>((v >> 24u) & 0xFFu);
}

inline void write_f32_le(uint8_t* dst, float v) noexcept {
    uint32_t bits = 0;
    std::memcpy(&bits, &v, sizeof(bits));
    write_u32_le(dst, bits);
}

inline uint16_t read_u16_le(const uint8_t* src) noexcept {
    return static_cast<uint16_t>(src[0]) | (static_cast<uint16_t>(src[1]) << 8u);
}

inline int16_t read_i16_le(const uint8_t* src) noexcept {
    return static_cast<int16_t>(read_u16_le(src));
}

inline uint32_t read_u32_le(const uint8_t* src) noexcept {
    return static_cast<uint32_t>(src[0]) | (static_cast<uint32_t>(src[1]) << 8u) |
           (static_cast<uint32_t>(src[2]) << 16u) | (static_cast<uint32_t>(src[3]) << 24u);
}

inline float read_f32_le(const uint8_t* src) noexcept {
    const uint32_t bits = read_u32_le(src);
    float v = 0.0f;
    std::memcpy(&v, &bits, sizeof(v));
    return v;
}

inline void write_section_desc(uint8_t* dst, const MwSectionDesc& s) noexcept {
    write_u32_le(dst + 0, s.offset_bytes);
    write_u32_le(dst + 4, s.count);
    write_u32_le(dst + 8, s.stride_bytes);
}

inline MwSectionDesc read_section_desc(const uint8_t* src) noexcept {
    MwSectionDesc s{};
    s.offset_bytes = read_u32_le(src + 0);
    s.count = read_u32_le(src + 4);
    s.stride_bytes = read_u32_le(src + 8);
    return s;
}

bool channel_value_valid(uint32_t ch, float v, uint8_t flags) noexcept {
    if (!std::isfinite(v)) {
        return false;
    }
    const bool voiced = (flags & FLAG_VOICED) != 0u;
    switch (ch) {
        case MW_CH_F0_MIDI:
            return voiced ? (v >= 36.0f && v <= 96.0f) : (v == 0.0f);
        case MW_CH_PITCH_CONF:
            return v >= 0.0f && v <= 1.0f;
        case MW_CH_VOICED_MASK:
            return v == (voiced ? 1.0f : 0.0f);
        case MW_CH_RMS_DBFS:
            return v >= -120.0f && v <= 0.0f;
        case MW_CH_HNR_DB:
            return voiced ? (v >= -20.0f && v <= 40.0f) : (v == 0.0f);
        case MW_CH_CPP_DB:
            return voiced ? (v >= 0.0f && v <= 30.0f) : (v == 0.0f);
        case MW_CH_SPECTRAL_FLUX:
            return v >= 0.0f && v <= 1e6f;
        case MW_CH_SINGER_CORE_DB:
            return voiced ? (v >= -40.0f && v <= 20.0f) : (v == 0.0f);
        case MW_CH_CENTROID_HZ:
            return voiced ? (v >= 0.0f && v <= 24000.0f) : (v == 0.0f);
        case MW_CH_H1_H2_DB:
            return ((flags & FLAG_H1_H2_VALID) != 0u) ? (v >= -30.0f && v <= 30.0f) : (v == 0.0f);
        case MW_CH_JITTER_PCT:
            return ((flags & FLAG_JITTER_SHIMMER_VALID) != 0u) ? (v >= 0.0f && v <= 20.0f) : (v == 0.0f);
        case MW_CH_SHIMMER_PCT:
            return ((flags & FLAG_JITTER_SHIMMER_VALID) != 0u) ? (v >= 0.0f && v <= 30.0f) : (v == 0.0f);
        default:
            return false;
    }
}

MwStatus validate_features_content(const ExtractedFeaturesNative& feat) noexcept {
    if (feat.frame_count < 1u || feat.frame_count > kMaxFrames) {
        return MW_ERR_FORMAT_CORRUPT;
    }
    if (feat.total_samples < 1u || feat.total_samples > kMaxTotalSamples) {
        return MW_ERR_FORMAT_CORRUPT;
    }
    if (feat.source_type < MW_SOURCE_UMXHQ_VOCALS || feat.source_type > MW_SOURCE_USER_TAKE) {
        return MW_ERR_FORMAT_CORRUPT;
    }
    if ((feat.global_valid_flags & ~kGlobalFlagAllowedMask) != 0u) {
        return MW_ERR_FORMAT_CORRUPT;
    }
    if (!std::isfinite(feat.tuning_offset_cent)) {
        return MW_ERR_NON_FINITE_DETECTED;
    }
    if (feat.tuning_offset_cent < -50.0f || feat.tuning_offset_cent > 50.0f) {
        return MW_ERR_FORMAT_CORRUPT;
    }
    if (feat.source_type == MW_SOURCE_USER_TAKE &&
        (feat.tuning_offset_cent != 0.0f || (feat.global_valid_flags & kGlobalFlagTuningEstimated) != 0u)) {
        return MW_ERR_FORMAT_CORRUPT;
    }
    if (feat.soa_features.size() != static_cast<size_t>(feat.frame_count) * kNumChannels) {
        return MW_ERR_FORMAT_CORRUPT;
    }
    if (feat.frame_flags.size() != static_cast<size_t>(feat.frame_count)) {
        return MW_ERR_FORMAT_CORRUPT;
    }
    if (feat.phrase_boundaries.size() > kMaxPhrases ||
        feat.guide_notes.size() > kMaxGuideNotes ||
        feat.vibrato_spans.size() > kMaxVibratoSpans ||
        feat.scoop_spans.size() > kMaxScoopSpans) {
        return MW_ERR_FORMAT_CORRUPT;
    }

    for (uint32_t f = 0; f < feat.frame_count; ++f) {
        const uint8_t fl = feat.frame_flags[f];
        if ((fl & FLAG_RESERVED_MASK) != 0u) {
            return MW_ERR_FORMAT_CORRUPT;
        }
        const bool voiced = (fl & FLAG_VOICED) != 0u;
        const bool clean = (fl & (FLAG_CLIPPED | FLAG_DISCONTINUITY)) == 0u;
        if ((fl & FLAG_H1_H2_VALID) != 0u) {
            if (feat.source_type != MW_SOURCE_USER_TAKE || !voiced || !clean) {
                return MW_ERR_FORMAT_CORRUPT;
            }
        }
        if ((fl & FLAG_JITTER_SHIMMER_VALID) != 0u) {
            if (!voiced || !clean) {
                return MW_ERR_FORMAT_CORRUPT;
            }
        }
    }
    for (uint32_t ch = 0; ch < kNumChannels; ++ch) {
        const size_t base = static_cast<size_t>(ch) * feat.frame_count;
        for (uint32_t f = 0; f < feat.frame_count; ++f) {
            const float v = feat.soa_features[base + f];
            if (!std::isfinite(v)) {
                return MW_ERR_NON_FINITE_DETECTED;
            }
            if (!channel_value_valid(ch, v, feat.frame_flags[f])) {
                return MW_ERR_FORMAT_CORRUPT;
            }
        }
    }

    uint32_t prev_end = 0;
    for (const auto& p : feat.phrase_boundaries) {
        if (p.start_frame < prev_end || p.start_frame >= p.end_frame || p.end_frame > feat.frame_count) {
            return MW_ERR_FORMAT_CORRUPT;
        }
        prev_end = p.end_frame;
    }
    for (const auto& g : feat.guide_notes) {
        if (g.start_frame >= g.end_frame || g.end_frame > feat.frame_count) {
            return MW_ERR_FORMAT_CORRUPT;
        }
        if (g.target_midi_q < 36 || g.target_midi_q > 96) {
            return MW_ERR_FORMAT_CORRUPT;
        }
        if ((g.note_flags & ~kNoteFlagAllowedMask) != 0u) {
            return MW_ERR_FORMAT_CORRUPT;
        }
        if (!std::isfinite(g.median_midi_f32) || !std::isfinite(g.mean_pitch_conf)) {
            return MW_ERR_NON_FINITE_DETECTED;
        }
        if (g.median_midi_f32 < 36.0f || g.median_midi_f32 > 96.0f ||
            g.mean_pitch_conf < 0.0f || g.mean_pitch_conf > 1.0f) {
            return MW_ERR_FORMAT_CORRUPT;
        }
    }
    const uint32_t note_count = static_cast<uint32_t>(feat.guide_notes.size());
    for (size_t i = 0; i < feat.vibrato_spans.size(); ++i) {
        const auto& v = feat.vibrato_spans[i];
        if (v.note_index >= note_count || v.start_frame >= v.end_frame || v.end_frame > feat.frame_count) {
            return MW_ERR_FORMAT_CORRUPT;
        }
        if (!std::isfinite(v.rate_hz) || !std::isfinite(v.extent_cent)) {
            return MW_ERR_NON_FINITE_DETECTED;
        }
        if (v.rate_hz < 4.5f || v.rate_hz > 7.5f || v.extent_cent < 20.0f || v.extent_cent > 120.0f) {
            return MW_ERR_FORMAT_CORRUPT;
        }
        const auto& g = feat.guide_notes[v.note_index];
        if (v.start_frame < g.start_frame || v.end_frame > g.end_frame) {
            return MW_ERR_FORMAT_CORRUPT;
        }
        if (i > 0u) {
            const auto& prev = feat.vibrato_spans[i - 1u];
            if (v.note_index < prev.note_index ||
                (v.note_index == prev.note_index && v.start_frame < prev.end_frame)) {
                return MW_ERR_FORMAT_CORRUPT;
            }
        }
    }
    for (size_t i = 0; i < feat.scoop_spans.size(); ++i) {
        const auto& s = feat.scoop_spans[i];
        if (s.note_index >= note_count || s.start_frame >= s.end_frame || s.end_frame > feat.frame_count) {
            return MW_ERR_FORMAT_CORRUPT;
        }
        if (!std::isfinite(s.depth_cent)) {
            return MW_ERR_NON_FINITE_DETECTED;
        }
        if (s.depth_cent < -300.0f || s.depth_cent > -80.0f) {
            return MW_ERR_FORMAT_CORRUPT;
        }
        const auto& g = feat.guide_notes[s.note_index];
        if (s.end_frame <= g.start_frame || s.end_frame > g.end_frame ||
            static_cast<uint64_t>(s.start_frame) + 22u < static_cast<uint64_t>(g.start_frame)) {
            return MW_ERR_FORMAT_CORRUPT;
        }
        if (i > 0u) {
            const auto& prev = feat.scoop_spans[i - 1u];
            if (s.note_index <= prev.note_index) {
                return MW_ERR_FORMAT_CORRUPT;
            }
        }
    }
    return MW_OK;
}

}  // namespace

uint32_t crc32_ieee(const uint8_t* data, size_t len) noexcept {
    uint32_t crc = 0xFFFFFFFFu;
    for (size_t i = 0; i < len; ++i) {
        crc ^= static_cast<uint32_t>(data[i]);
        for (int b = 0; b < 8; ++b) {
            const uint32_t mask = -(crc & 1u);
            crc = (crc >> 1u) ^ (0xEDB88320u & mask);
        }
    }
    return ~crc;
}

MwStatus serialize_ref_features_v2(const ExtractedFeaturesNative& feat,
                                   uint8_t* dst,
                                   size_t cap,
                                   size_t* out_written,
                                   bool include_crc32) noexcept {
    if (dst == nullptr || out_written == nullptr) {
        return MW_ERR_INVALID_ARG;
    }
    *out_written = 0;
    const MwStatus valid = validate_features_content(feat);
    if (valid != MW_OK) {
        return valid;
    }

    const uint64_t off0 = kHeaderSizeV2;
    const uint64_t bytes0 = static_cast<uint64_t>(feat.soa_features.size()) * 4ull;
    const uint64_t off1 = align4(off0 + bytes0);
    const uint64_t bytes1 = static_cast<uint64_t>(feat.frame_flags.size());
    const uint64_t off2 = align4(off1 + bytes1);
    const uint64_t bytes2 = static_cast<uint64_t>(feat.phrase_boundaries.size()) * sizeof(MwPhraseBoundary);
    const uint64_t off3 = align4(off2 + bytes2);
    const uint64_t bytes3 = static_cast<uint64_t>(feat.guide_notes.size()) * sizeof(MwGuideNote);
    const uint64_t off4 = align4(off3 + bytes3);
    const uint64_t bytes4 = static_cast<uint64_t>(feat.vibrato_spans.size()) * sizeof(MwVibratoSpan);
    const uint64_t off5 = align4(off4 + bytes4);
    const uint64_t bytes5 = static_cast<uint64_t>(feat.scoop_spans.size()) * sizeof(MwScoopSpan);
    const uint64_t end_payload = align4(off5 + bytes5);
    const uint64_t payload_total = end_payload - kHeaderSizeV2;
    const uint64_t total_size = end_payload + 4ull;

    if (total_size > kDirectBufferCapacityBytes || total_size > cap) {
        return MW_ERR_BUFFER_TOO_SMALL;
    }

    std::memset(dst, 0, static_cast<size_t>(total_size));

    dst[0] = 'M';
    dst[1] = 'W';
    dst[2] = 'R';
    dst[3] = 'F';
    write_u16_le(dst + 0x04, static_cast<uint16_t>(kFormatVersionV2));
    write_u16_le(dst + 0x06, static_cast<uint16_t>(kHeaderSizeV2));
    write_u32_le(dst + 0x08, kDspAlgoVersionCurrent);
    write_u32_le(dst + 0x0C, kSampleRateHz);
    write_u16_le(dst + 0x10, kFrameSizeSamples);
    write_u16_le(dst + 0x12, kHopSamples);
    write_u16_le(dst + 0x14, kWindowCenterOffset);
    write_u16_le(dst + 0x16, kNumChannels);
    dst[0x18] = kLayoutChannelMajorSoaF32Le;
    dst[0x19] = feat.source_type;
    write_u16_le(dst + 0x1A, 0u);
    write_u32_le(dst + 0x1C, feat.frame_count);
    write_u32_le(dst + 0x20, feat.global_valid_flags);
    write_f32_le(dst + 0x24, feat.tuning_offset_cent);

    write_section_desc(dst + 0x28, {static_cast<uint32_t>(off0), static_cast<uint32_t>(feat.soa_features.size()), 4u});
    write_section_desc(dst + 0x34, {static_cast<uint32_t>(off1), static_cast<uint32_t>(feat.frame_flags.size()), 1u});
    write_section_desc(dst + 0x40, {static_cast<uint32_t>(off2), static_cast<uint32_t>(feat.phrase_boundaries.size()), 8u});
    write_section_desc(dst + 0x4C, {static_cast<uint32_t>(off3), static_cast<uint32_t>(feat.guide_notes.size()), 20u});
    write_section_desc(dst + 0x58, {static_cast<uint32_t>(off4), static_cast<uint32_t>(feat.vibrato_spans.size()), 20u});
    write_section_desc(dst + 0x64, {static_cast<uint32_t>(off5), static_cast<uint32_t>(feat.scoop_spans.size()), 16u});

    write_u32_le(dst + 0x70, static_cast<uint32_t>(payload_total));
    write_u32_le(dst + 0x74, feat.total_samples);
    write_u32_le(dst + 0x78, 0u);
    write_u32_le(dst + 0x7C, 0u);

    uint8_t* p = dst + off0;
    for (float v : feat.soa_features) {
        write_f32_le(p, v);
        p += 4;
    }
    if (!feat.frame_flags.empty()) {
        std::memcpy(dst + off1, feat.frame_flags.data(), feat.frame_flags.size());
    }
    p = dst + off2;
    for (const auto& pb : feat.phrase_boundaries) {
        write_u32_le(p + 0, pb.start_frame);
        write_u32_le(p + 4, pb.end_frame);
        p += 8;
    }
    p = dst + off3;
    for (const auto& gn : feat.guide_notes) {
        write_u32_le(p + 0, gn.start_frame);
        write_u32_le(p + 4, gn.end_frame);
        write_i16_le(p + 8, gn.target_midi_q);
        write_u16_le(p + 10, gn.note_flags);
        write_f32_le(p + 12, gn.median_midi_f32);
        write_f32_le(p + 16, gn.mean_pitch_conf);
        p += 20;
    }
    p = dst + off4;
    for (const auto& vs : feat.vibrato_spans) {
        write_u32_le(p + 0, vs.note_index);
        write_u32_le(p + 4, vs.start_frame);
        write_u32_le(p + 8, vs.end_frame);
        write_f32_le(p + 12, vs.rate_hz);
        write_f32_le(p + 16, vs.extent_cent);
        p += 20;
    }
    p = dst + off5;
    for (const auto& ss : feat.scoop_spans) {
        write_u32_le(p + 0, ss.note_index);
        write_u32_le(p + 4, ss.start_frame);
        write_u32_le(p + 8, ss.end_frame);
        write_f32_le(p + 12, ss.depth_cent);
        p += 16;
    }

    const uint32_t trailer = include_crc32 ? crc32_ieee(dst, static_cast<size_t>(end_payload)) : 0u;
    write_u32_le(dst + end_payload, trailer);

    *out_written = static_cast<size_t>(total_size);
    return MW_OK;
}

MwStatus parse_ref_features_v2(const uint8_t* src,
                               size_t len,
                               uint8_t expected_source_mask,
                               bool verify_crc32,
                               ExtractedFeaturesNative* out) noexcept {
    if (src == nullptr || out == nullptr) {
        return MW_ERR_INVALID_ARG;
    }
    if (len < kMinBinaryBytes || len > kDirectBufferCapacityBytes) {
        return MW_ERR_FORMAT_CORRUPT;
    }
    if (verify_crc32) {
        const uint32_t expected_crc = read_u32_le(src + len - 4);
        const uint32_t actual_crc = crc32_ieee(src, len - 4);
        if (actual_crc != expected_crc) {
            return MW_ERR_CRC_MISMATCH;
        }
    }

    if (src[0] != 'M' || src[1] != 'W' || src[2] != 'R' || src[3] != 'F') {
        return MW_ERR_FORMAT_CORRUPT;
    }
    const uint16_t format_ver = read_u16_le(src + 0x04);
    const uint16_t header_sz = read_u16_le(src + 0x06);
    const uint32_t dsp_ver = read_u32_le(src + 0x08);
    if (format_ver != kFormatVersionV2 || dsp_ver != kDspAlgoVersionCurrent) {
        return MW_ERR_VERSION_MISMATCH;
    }
    if (header_sz != kHeaderSizeV2) {
        return MW_ERR_FORMAT_CORRUPT;
    }
    if (read_u32_le(src + 0x0C) != kSampleRateHz ||
        read_u16_le(src + 0x10) != kFrameSizeSamples ||
        read_u16_le(src + 0x12) != kHopSamples ||
        read_u16_le(src + 0x14) != kWindowCenterOffset ||
        read_u16_le(src + 0x16) != kNumChannels ||
        src[0x18] != kLayoutChannelMajorSoaF32Le ||
        read_u16_le(src + 0x1A) != 0u ||
        read_u32_le(src + 0x78) != 0u ||
        read_u32_le(src + 0x7C) != 0u) {
        return MW_ERR_FORMAT_CORRUPT;
    }

    const uint8_t source_type = src[0x19];
    if (source_type >= 8u || ((expected_source_mask & (1u << source_type)) == 0u)) {
        return MW_ERR_FORMAT_CORRUPT;
    }

    const uint32_t frame_count = read_u32_le(src + 0x1C);
    const uint32_t global_valid_flags = read_u32_le(src + 0x20);
    const float tuning_offset_cent = read_f32_le(src + 0x24);
    const MwSectionDesc s0 = read_section_desc(src + 0x28);
    const MwSectionDesc s1 = read_section_desc(src + 0x34);
    const MwSectionDesc s2 = read_section_desc(src + 0x40);
    const MwSectionDesc s3 = read_section_desc(src + 0x4C);
    const MwSectionDesc s4 = read_section_desc(src + 0x58);
    const MwSectionDesc s5 = read_section_desc(src + 0x64);
    const uint32_t payload_total_bytes = read_u32_le(src + 0x70);
    const uint32_t total_samples = read_u32_le(src + 0x74);

    if (frame_count < 1u || frame_count > kMaxFrames ||
        total_samples < 1u || total_samples > kMaxTotalSamples ||
        (payload_total_bytes % 4u) != 0u ||
        (128ull + static_cast<uint64_t>(payload_total_bytes) + 4ull) != static_cast<uint64_t>(len)) {
        return MW_ERR_FORMAT_CORRUPT;
    }

    const uint64_t expected_off0 = 128ull;
    const uint64_t expected_off1 = align4(expected_off0 + static_cast<uint64_t>(frame_count) * kNumChannels * 4ull);
    const uint64_t expected_off2 = align4(expected_off1 + static_cast<uint64_t>(frame_count));
    const uint64_t expected_off3 = align4(expected_off2 + static_cast<uint64_t>(s2.count) * 8ull);
    const uint64_t expected_off4 = align4(expected_off3 + static_cast<uint64_t>(s3.count) * 20ull);
    const uint64_t expected_off5 = align4(expected_off4 + static_cast<uint64_t>(s4.count) * 20ull);
    const uint64_t expected_end = align4(expected_off5 + static_cast<uint64_t>(s5.count) * 16ull);

    if (s0.offset_bytes != expected_off0 || s0.count != frame_count * kNumChannels || s0.stride_bytes != 4u ||
        s1.offset_bytes != expected_off1 || s1.count != frame_count || s1.stride_bytes != 1u ||
        s2.offset_bytes != expected_off2 || s2.count > kMaxPhrases || s2.stride_bytes != 8u ||
        s3.offset_bytes != expected_off3 || s3.count > kMaxGuideNotes || s3.stride_bytes != 20u ||
        s4.offset_bytes != expected_off4 || s4.count > kMaxVibratoSpans || s4.stride_bytes != 20u ||
        s5.offset_bytes != expected_off5 || s5.count > kMaxScoopSpans || s5.stride_bytes != 16u ||
        expected_end != 128ull + static_cast<uint64_t>(payload_total_bytes)) {
        return MW_ERR_FORMAT_CORRUPT;
    }

    // Verify 0x00 padding bytes after sec_frame_flags (DD-1 §3.3 step 4).
    for (uint64_t pad = expected_off1 + frame_count; pad < expected_off2; ++pad) {
        if (src[pad] != 0u) {
            return MW_ERR_FORMAT_CORRUPT;
        }
    }

    ExtractedFeaturesNative parsed{};
    parsed.source_type = source_type;
    parsed.frame_count = frame_count;
    parsed.total_samples = total_samples;
    parsed.global_valid_flags = global_valid_flags;
    parsed.tuning_offset_cent = tuning_offset_cent;

    parsed.soa_features.resize(s0.count);
    const uint8_t* p = src + s0.offset_bytes;
    for (uint32_t i = 0; i < s0.count; ++i) {
        parsed.soa_features[i] = read_f32_le(p + static_cast<size_t>(i) * 4u);
    }

    parsed.frame_flags.assign(src + s1.offset_bytes, src + s1.offset_bytes + s1.count);

    parsed.phrase_boundaries.resize(s2.count);
    p = src + s2.offset_bytes;
    for (uint32_t i = 0; i < s2.count; ++i) {
        parsed.phrase_boundaries[i] = {read_u32_le(p + 0), read_u32_le(p + 4)};
        p += 8;
    }

    parsed.guide_notes.resize(s3.count);
    p = src + s3.offset_bytes;
    for (uint32_t i = 0; i < s3.count; ++i) {
        parsed.guide_notes[i] = {
            read_u32_le(p + 0),
            read_u32_le(p + 4),
            read_i16_le(p + 8),
            read_u16_le(p + 10),
            read_f32_le(p + 12),
            read_f32_le(p + 16),
        };
        p += 20;
    }

    parsed.vibrato_spans.resize(s4.count);
    p = src + s4.offset_bytes;
    for (uint32_t i = 0; i < s4.count; ++i) {
        parsed.vibrato_spans[i] = {
            read_u32_le(p + 0),
            read_u32_le(p + 4),
            read_u32_le(p + 8),
            read_f32_le(p + 12),
            read_f32_le(p + 16),
        };
        p += 20;
    }

    parsed.scoop_spans.resize(s5.count);
    p = src + s5.offset_bytes;
    for (uint32_t i = 0; i < s5.count; ++i) {
        parsed.scoop_spans[i] = {
            read_u32_le(p + 0),
            read_u32_le(p + 4),
            read_u32_le(p + 8),
            read_f32_le(p + 12),
        };
        p += 16;
    }

    const MwStatus valid = validate_features_content(parsed);
    if (valid != MW_OK) {
        return valid;
    }

    *out = std::move(parsed);
    return MW_OK;
}

}  // namespace miswolf
