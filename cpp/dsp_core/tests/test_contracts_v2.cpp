#include "miswolf/contracts_v2.h"

#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <limits>
#include <string>
#include <thread>
#include <vector>

namespace {

using namespace miswolf;

#define EXPECT_TRUE(cond)                                                              \
    do {                                                                               \
        if (!(cond)) {                                                                 \
            std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond);       \
            std::exit(1);                                                              \
        }                                                                              \
    } while (0)

#define EXPECT_EQ(a, b)                                                                \
    do {                                                                               \
        if ((a) != (b)) {                                                              \
            std::fprintf(stderr, "FAIL %s:%d: %s != %s\n", __FILE__, __LINE__, #a, #b);\
            std::exit(1);                                                              \
        }                                                                              \
    } while (0)

// Deterministic 10-frame golden fixture with non-4-aligned frame_count (10 % 4 == 2)
// so 2-byte zero padding after sec_frame_flags is explicitly exercised.
ExtractedFeaturesNative build_golden_features() {
    ExtractedFeaturesNative f{};
    f.source_type = MW_SOURCE_UMXHQ_VOCALS;
    f.frame_count = 10u;
    f.total_samples = 2048u + 9u * 480u;  // 6368 samples
    f.global_valid_flags = kGlobalFlagTuningEstimated | kGlobalFlagNuanceExtracted;
    f.tuning_offset_cent = 12.5f;

    f.soa_features.assign(static_cast<size_t>(f.frame_count) * kNumChannels, 0.0f);
    f.frame_flags.assign(f.frame_count, 0u);

    for (uint32_t i = 0; i < f.frame_count; ++i) {
        const bool voiced = (i >= 1u && i <= 8u);
        f.frame_flags[i] = voiced ? static_cast<uint8_t>(FLAG_VOICED) : static_cast<uint8_t>(0u);
        f.soa_features[MW_CH_F0_MIDI * f.frame_count + i] = voiced ? (69.0f + 0.125f * static_cast<float>(i - 1u)) : 0.0f;
        f.soa_features[MW_CH_PITCH_CONF * f.frame_count + i] = voiced ? 0.92f : 0.10f;
        f.soa_features[MW_CH_VOICED_MASK * f.frame_count + i] = voiced ? 1.0f : 0.0f;
        f.soa_features[MW_CH_RMS_DBFS * f.frame_count + i] = voiced ? -18.5f : -72.0f;
        f.soa_features[MW_CH_HNR_DB * f.frame_count + i] = voiced ? 21.25f : 0.0f;
        f.soa_features[MW_CH_CPP_DB * f.frame_count + i] = voiced ? 15.5f : 0.0f;
        f.soa_features[MW_CH_SPECTRAL_FLUX * f.frame_count + i] = 0.25f * static_cast<float>(i);
        f.soa_features[MW_CH_SINGER_CORE_DB * f.frame_count + i] = voiced ? -8.75f : 0.0f;
        f.soa_features[MW_CH_CENTROID_HZ * f.frame_count + i] = voiced ? 2150.0f : 0.0f;
        f.soa_features[MW_CH_H1_H2_DB * f.frame_count + i] = 0.0f;
        f.soa_features[MW_CH_JITTER_PCT * f.frame_count + i] = 0.0f;
        f.soa_features[MW_CH_SHIMMER_PCT * f.frame_count + i] = 0.0f;
    }

    f.phrase_boundaries = {{1u, 9u}};
    f.guide_notes = {{1u, 9u, 69, kNoteFlagHighConfNuanceEligible, 69.375f, 0.92f}};
    f.vibrato_spans = {{0u, 4u, 9u, 5.5f, 42.0f}};
    f.scoop_spans = {{0u, 1u, 3u, -140.0f}};
    return f;
}

void write_golden_files(const std::string& golden_dir) {
    const ExtractedFeaturesNative f = build_golden_features();
    std::vector<uint8_t> buf(4096, 0u);
    size_t written = 0;
    EXPECT_EQ(serialize_ref_features_v2(f, buf.data(), buf.size(), &written, true), MW_OK);

    const std::string bin_path = golden_dir + "/ref_features_v2.bin";
    std::ofstream out_bin(bin_path, std::ios::binary | std::ios::trunc);
    EXPECT_TRUE(out_bin.good());
    out_bin.write(reinterpret_cast<const char*>(buf.data()), static_cast<std::streamsize>(written));
    out_bin.close();

    const uint32_t crc = crc32_ieee(buf.data(), written - 4u);
    const std::string json_path = golden_dir + "/ref_features_v2_expected.json";
    std::ofstream out_json(json_path, std::ios::trunc);
    EXPECT_TRUE(out_json.good());
    out_json << "{\n"
             << "  \"byte_size\": " << written << ",\n"
             << "  \"crc32_u32\": " << crc << ",\n"
             << "  \"source_type\": " << static_cast<int>(f.source_type) << ",\n"
             << "  \"frame_count\": " << f.frame_count << ",\n"
             << "  \"total_samples\": " << f.total_samples << ",\n"
             << "  \"global_valid_flags\": " << f.global_valid_flags << ",\n"
             << "  \"tuning_offset_cent\": " << f.tuning_offset_cent << ",\n"
             << "  \"phrase_count\": " << f.phrase_boundaries.size() << ",\n"
             << "  \"guide_note_count\": " << f.guide_notes.size() << ",\n"
             << "  \"vibrato_span_count\": " << f.vibrato_spans.size() << ",\n"
             << "  \"scoop_span_count\": " << f.scoop_spans.size() << "\n"
             << "}\n";
    out_json.close();
    std::printf("Generated golden binary (%zu bytes, crc32=%u)\n", written, crc);
}

void test_golden_roundtrip() {
    const ExtractedFeaturesNative expected = build_golden_features();
    std::vector<uint8_t> generated(4096, 0u);
    size_t written = 0;
    EXPECT_EQ(serialize_ref_features_v2(expected, generated.data(), generated.size(), &written, true), MW_OK);
    generated.resize(written);

    const std::string bin_path = std::string(MISWOLF_REPO_ROOT) + "/contracts/v1/golden/ref_features_v2.bin";
    std::ifstream in(bin_path, std::ios::binary);
    EXPECT_TRUE(in.good());
    std::vector<uint8_t> committed((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    EXPECT_EQ(committed.size(), generated.size());
    EXPECT_TRUE(std::memcmp(committed.data(), generated.data(), committed.size()) == 0);

    ExtractedFeaturesNative parsed{};
    EXPECT_EQ(parse_ref_features_v2(committed.data(), committed.size(), kSourceMaskRef, true, &parsed), MW_OK);
    EXPECT_EQ(parsed.source_type, expected.source_type);
    EXPECT_EQ(parsed.frame_count, expected.frame_count);
    EXPECT_EQ(parsed.total_samples, expected.total_samples);
    EXPECT_EQ(parsed.global_valid_flags, expected.global_valid_flags);
    EXPECT_EQ(parsed.tuning_offset_cent, expected.tuning_offset_cent);
    EXPECT_EQ(parsed.soa_features, expected.soa_features);
    EXPECT_EQ(parsed.frame_flags, expected.frame_flags);
    EXPECT_EQ(parsed.phrase_boundaries.size(), expected.phrase_boundaries.size());
    EXPECT_EQ(parsed.guide_notes.size(), expected.guide_notes.size());
    EXPECT_EQ(parsed.vibrato_spans.size(), expected.vibrato_spans.size());
    EXPECT_EQ(parsed.scoop_spans.size(), expected.scoop_spans.size());

    // Concurrent read-only parse under TSan to verify zero shared mutable state.
    std::thread t1([&]() {
        ExtractedFeaturesNative p1{};
        EXPECT_EQ(parse_ref_features_v2(committed.data(), committed.size(), kSourceMaskRef, true, &p1), MW_OK);
    });
    std::thread t2([&]() {
        ExtractedFeaturesNative p2{};
        EXPECT_EQ(parse_ref_features_v2(committed.data(), committed.size(), kSourceMaskRef, true, &p2), MW_OK);
    });
    t1.join();
    t2.join();
}

void test_negative_corrupt_cases() {
    const ExtractedFeaturesNative base = build_golden_features();
    std::vector<uint8_t> valid_buf(4096, 0u);
    size_t written = 0;
    EXPECT_EQ(serialize_ref_features_v2(base, valid_buf.data(), valid_buf.size(), &written, true), MW_OK);
    valid_buf.resize(written);

    auto recompute_crc = [](std::vector<uint8_t>& b) {
        const uint32_t c = crc32_ieee(b.data(), b.size() - 4u);
        b[b.size() - 4u] = static_cast<uint8_t>(c & 0xFFu);
        b[b.size() - 3u] = static_cast<uint8_t>((c >> 8u) & 0xFFu);
        b[b.size() - 2u] = static_cast<uint8_t>((c >> 16u) & 0xFFu);
        b[b.size() - 1u] = static_cast<uint8_t>((c >> 24u) & 0xFFu);
    };

    ExtractedFeaturesNative out{};

    // 1. CRC mismatch
    {
        auto b = valid_buf;
        b[0x24] ^= 0x01u;
        EXPECT_EQ(parse_ref_features_v2(b.data(), b.size(), kSourceMaskRef, true, &out), MW_ERR_CRC_MISMATCH);
    }

    // 2. Bad magic
    {
        auto b = valid_buf;
        b[0] = 'X';
        recompute_crc(b);
        EXPECT_EQ(parse_ref_features_v2(b.data(), b.size(), kSourceMaskRef, true, &out), MW_ERR_FORMAT_CORRUPT);
    }

    // 3. Version mismatch
    {
        auto b = valid_buf;
        b[0x04] = 1u;
        recompute_crc(b);
        EXPECT_EQ(parse_ref_features_v2(b.data(), b.size(), kSourceMaskRef, true, &out), MW_ERR_VERSION_MISMATCH);
    }

    // 4. Non-zero padding byte after sec_frame_flags (offset 128 + 120*4 + 10 = 618)
    {
        auto b = valid_buf;
        b[128u + 120u * 4u + 10u] = 0xAAu;
        recompute_crc(b);
        EXPECT_EQ(parse_ref_features_v2(b.data(), b.size(), kSourceMaskRef, true, &out), MW_ERR_FORMAT_CORRUPT);
    }

    // 5. Reserved frame_flags bit set
    {
        auto b = valid_buf;
        b[128u + 120u * 4u + 1u] |= 0x40u;
        recompute_crc(b);
        EXPECT_EQ(parse_ref_features_v2(b.data(), b.size(), kSourceMaskRef, true, &out), MW_ERR_FORMAT_CORRUPT);
    }

    // 6. NaN injected into soa_features
    {
        auto b = valid_buf;
        const float qnan = std::numeric_limits<float>::quiet_NaN();
        std::memcpy(b.data() + 128u, &qnan, sizeof(qnan));
        recompute_crc(b);
        EXPECT_EQ(parse_ref_features_v2(b.data(), b.size(), kSourceMaskRef, true, &out), MW_ERR_NON_FINITE_DETECTED);
    }

    // 7. Source mask mismatch (expecting user_take on ref binary)
    {
        EXPECT_EQ(parse_ref_features_v2(valid_buf.data(), valid_buf.size(), kSourceMaskUser, true, &out),
                  MW_ERR_FORMAT_CORRUPT);
    }

    // 8. Buffer too small on serialize
    {
        std::vector<uint8_t> tiny(64, 0u);
        size_t w = 0;
        EXPECT_EQ(serialize_ref_features_v2(base, tiny.data(), tiny.size(), &w, true), MW_ERR_BUFFER_TOO_SMALL);
    }

    // 9. P3-2: Vibrato span outside guide note bounds rejected
    {
        auto bad = base;
        if (!bad.guide_notes.empty()) {
            const auto& g = bad.guide_notes[0];
            bad.vibrato_spans.clear();
            bad.vibrato_spans.push_back(MwVibratoSpan{0u, g.start_frame, g.end_frame + 1u, 5.5f, 40.0f});
            std::vector<uint8_t> tmp(65536, 0u);
            size_t w = 0;
            EXPECT_EQ(serialize_ref_features_v2(bad, tmp.data(), tmp.size(), &w, true), MW_ERR_FORMAT_CORRUPT);
        }
    }

    // 10. P3-2: Unsorted/overlapping vibrato spans rejected
    {
        auto bad = base;
        if (!bad.guide_notes.empty() && bad.guide_notes[0].end_frame - bad.guide_notes[0].start_frame >= 4u) {
            const auto& g = bad.guide_notes[0];
            bad.vibrato_spans.clear();
            bad.vibrato_spans.push_back(MwVibratoSpan{0u, g.start_frame + 1u, g.start_frame + 3u, 5.5f, 40.0f});
            bad.vibrato_spans.push_back(MwVibratoSpan{0u, g.start_frame + 2u, g.start_frame + 4u, 5.5f, 40.0f});
            std::vector<uint8_t> tmp(65536, 0u);
            size_t w = 0;
            EXPECT_EQ(serialize_ref_features_v2(bad, tmp.data(), tmp.size(), &w, true), MW_ERR_FORMAT_CORRUPT);
        }
    }

    // 11. P3-2: Duplicate-note scoop spans rejected
    {
        auto bad = base;
        if (!bad.guide_notes.empty() && bad.guide_notes[0].end_frame - bad.guide_notes[0].start_frame >= 4u) {
            const auto& g = bad.guide_notes[0];
            bad.scoop_spans.clear();
            bad.scoop_spans.push_back(MwScoopSpan{0u, g.start_frame, g.start_frame + 2u, -120.0f});
            bad.scoop_spans.push_back(MwScoopSpan{0u, g.start_frame + 2u, g.start_frame + 4u, -120.0f});
            std::vector<uint8_t> tmp(65536, 0u);
            size_t w = 0;
            EXPECT_EQ(serialize_ref_features_v2(bad, tmp.data(), tmp.size(), &w, true), MW_ERR_FORMAT_CORRUPT);
        }
    }
}

}  // namespace

int main(int argc, char** argv) {
    if (argc == 3 && std::string(argv[1]) == "--generate-golden") {
        write_golden_files(argv[2]);
        return 0;
    }
    test_golden_roundtrip();
    test_negative_corrupt_cases();
    std::printf("test_contracts_v2: ALL PASS\n");
    return 0;
}
