#include <jni.h>

#include <cstdint>
#include <string>

#include "miswolf/audio_engine_session.h"
#include "miswolf/contracts_v2.h"

namespace {

bool clear_jni_exception(JNIEnv* env) noexcept {
    if (env != nullptr && env->ExceptionCheck() == JNI_TRUE) {
        env->ExceptionClear();
        return true;
    }
    return false;
}

// DD-1 §4.1: RAII UTF-16 -> standard UTF-8 converter (avoids Modified UTF-8 issues).
class ScopedJStringChars {
public:
    ScopedJStringChars(JNIEnv* env, jstring jstr) noexcept
        : env_(env), jstr_(jstr), chars_(nullptr) {
        if (env_ != nullptr && jstr_ != nullptr) {
            chars_ = env_->GetStringChars(jstr_, nullptr);
        }
    }
    ~ScopedJStringChars() noexcept {
        if (env_ != nullptr && jstr_ != nullptr && chars_ != nullptr) {
            env_->ReleaseStringChars(jstr_, chars_);
        }
    }
    ScopedJStringChars(const ScopedJStringChars&) = delete;
    ScopedJStringChars& operator=(const ScopedJStringChars&) = delete;

    const jchar* get() const noexcept { return chars_; }

private:
    JNIEnv* env_;
    jstring jstr_;
    const jchar* chars_;
};

bool jstring_to_utf8(JNIEnv* env, jstring jstr, std::string* out) {
    if (env == nullptr || out == nullptr) {
        return false;
    }
    out->clear();
    if (jstr == nullptr) {
        return true;
    }
    const jsize len = env->GetStringLength(jstr);
    if (clear_jni_exception(env) || len < 0) {
        return false;
    }
    if (len == 0) {
        return true;
    }
    ScopedJStringChars scoped(env, jstr);
    if (clear_jni_exception(env) || scoped.get() == nullptr) {
        return false;
    }

    const jchar* u16 = scoped.get();
    out->reserve(static_cast<size_t>(len));
    for (jsize i = 0; i < len; ++i) {
        uint32_t cp = static_cast<uint32_t>(u16[i]);
        if (cp == 0u) {
            out->clear();
            return false;
        }
        if (cp >= 0xD800u && cp <= 0xDBFFu) {
            if ((i + 1) >= len) {
                out->clear();
                return false;
            }
            const uint32_t lo = static_cast<uint32_t>(u16[i + 1]);
            if (lo < 0xDC00u || lo > 0xDFFFu) {
                out->clear();
                return false;
            }
            cp = 0x10000u + (((cp - 0xD800u) << 10) | (lo - 0xDC00u));
            ++i;
        } else if (cp >= 0xDC00u && cp <= 0xDFFFu) {
            out->clear();
            return false;
        }
        if (cp <= 0x7Fu) {
            out->push_back(static_cast<char>(cp));
        } else if (cp <= 0x7FFu) {
            out->push_back(static_cast<char>(0xC0u | (cp >> 6)));
            out->push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else if (cp <= 0xFFFFu) {
            out->push_back(static_cast<char>(0xE0u | (cp >> 12)));
            out->push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out->push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else {
            out->push_back(static_cast<char>(0xF0u | (cp >> 18)));
            out->push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
            out->push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out->push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        }
    }
    return true;
}

std::shared_ptr<miswolf::AudioEngineSession> resolve_session(jlong handle) {
    if (handle <= 0) {
        return nullptr;
    }
    return miswolf::HandleTable::global().get(static_cast<uint64_t>(handle));
}

}  // namespace

extern "C" {

// ---------------------------------------------------------------------------
// Existing 3 JNI functions (preserved verbatim from M0-02)
// ---------------------------------------------------------------------------

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeGetFormatVersion(JNIEnv* /*env*/, jclass /*clazz*/) {
    return static_cast<jint>(miswolf::kFormatVersionV2);
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeGetDspAlgoVersion(JNIEnv* /*env*/, jclass /*clazz*/) {
    return static_cast<jint>(miswolf::kDspAlgoVersionCurrent);
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeVerifyDirectBufferV2(
    JNIEnv* env,
    jclass /*clazz*/,
    jobject direct_buf,
    jint length,
    jint expected_source_mask,
    jboolean verify_crc32) {
    try {
        if (direct_buf == nullptr || length <= 0) {
            return miswolf::MW_ERR_INVALID_ARG;
        }
        auto* addr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(direct_buf));
        const jlong cap = env->GetDirectBufferCapacity(direct_buf);
        if (clear_jni_exception(env) || addr == nullptr || cap < static_cast<jlong>(length)) {
            return miswolf::MW_ERR_BUFFER_TOO_SMALL;
        }
        miswolf::ExtractedFeaturesNative parsed{};
        return static_cast<jint>(miswolf::parse_ref_features_v2(
            addr,
            static_cast<size_t>(length),
            static_cast<uint8_t>(expected_source_mask & 0xFF),
            verify_crc32 == JNI_TRUE,
            &parsed));
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

// ---------------------------------------------------------------------------
// M1-02: 18 JNI functions (DD-1 §4.3)
// ---------------------------------------------------------------------------

JNIEXPORT jlong JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeCreate(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jint sample_rate_hint) {
    try {
        return static_cast<jlong>(
            miswolf::HandleTable::global().create(static_cast<int32_t>(sample_rate_hint)));
    } catch (...) {
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeDestroy(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong handle) {
    try {
        if (handle > 0) {
            miswolf::HandleTable::global().destroy(static_cast<uint64_t>(handle));
        }
    } catch (...) {
    }
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeApplyCalibration(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong handle,
    jfloat noise_floor_dbfs,
    jlong latency_offset_samples) {
    try {
        auto session = resolve_session(handle);
        if (session == nullptr) {
            return miswolf::MW_ERR_INVALID_STATE;
        }
        return static_cast<jint>(session->apply_calibration(
            static_cast<float>(noise_floor_dbfs),
            static_cast<int64_t>(latency_offset_samples)));
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeRunCalibrationPhase(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jint phase,
    jfloatArray out_metrics) {
    try {
        if (out_metrics == nullptr || env->GetArrayLength(out_metrics) < 11) {
            clear_jni_exception(env);
            return miswolf::MW_ERR_BUFFER_TOO_SMALL;
        }
        auto session = resolve_session(handle);
        if (session == nullptr) {
            return miswolf::MW_ERR_INVALID_STATE;
        }
        jfloat metrics[11]{};
        const miswolf::MwStatus st =
            session->run_calibration_phase(static_cast<int32_t>(phase), metrics);
        env->SetFloatArrayRegion(out_metrics, 0, 11, metrics);
        if (clear_jni_exception(env)) {
            return miswolf::MW_ERR_INTERNAL;
        }
        return static_cast<jint>(st);
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeStartMetronomePreview(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong handle,
    jfloat bpm) {
    try {
        auto session = resolve_session(handle);
        if (session == nullptr) {
            return miswolf::MW_ERR_INVALID_STATE;
        }
        return static_cast<jint>(session->start_metronome_preview(static_cast<float>(bpm)));
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativePollEngineEvent(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jintArray out_event) {
    try {
        if (out_event == nullptr || env->GetArrayLength(out_event) < 1) {
            clear_jni_exception(env);
            return miswolf::MW_ERR_BUFFER_TOO_SMALL;
        }
        auto session = resolve_session(handle);
        if (session == nullptr) {
            return miswolf::MW_ERR_INVALID_STATE;
        }
        jint ev = 0;
        const int32_t rc = session->poll_engine_event(&ev);
        if (rc == 1) {
            env->SetIntArrayRegion(out_event, 0, 1, &ev);
            if (clear_jni_exception(env)) {
                return miswolf::MW_ERR_INTERNAL;
            }
        }
        return static_cast<jint>(rc);
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeStartSolo(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jstring out_user_pcm_path) {
    try {
        if (out_user_pcm_path == nullptr) {
            return miswolf::MW_ERR_INVALID_ARG;
        }
        auto session = resolve_session(handle);
        if (session == nullptr) {
            return miswolf::MW_ERR_INVALID_STATE;
        }
        std::string user_path;
        if (!jstring_to_utf8(env, out_user_pcm_path, &user_path)) {
            return miswolf::MW_ERR_INVALID_ARG;
        }
        return static_cast<jint>(session->start_solo(user_path));
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeStartKaraoke(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jstring inst_pcm_path,
    jstring ref_vocal_pcm_path,
    jstring out_user_pcm_path,
    jlong start_media_frame) {
    try {
        if (inst_pcm_path == nullptr || out_user_pcm_path == nullptr) {
            return miswolf::MW_ERR_INVALID_ARG;
        }
        auto session = resolve_session(handle);
        if (session == nullptr) {
            return miswolf::MW_ERR_INVALID_STATE;
        }
        std::string inst_path;
        std::string ref_path;
        std::string user_path;
        if (!jstring_to_utf8(env, inst_pcm_path, &inst_path) ||
            !jstring_to_utf8(env, ref_vocal_pcm_path, &ref_path) ||
            !jstring_to_utf8(env, out_user_pcm_path, &user_path)) {
            return miswolf::MW_ERR_INVALID_ARG;
        }
        return static_cast<jint>(session->start_karaoke(
            inst_path, ref_path, user_path, static_cast<int64_t>(start_media_frame)));
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeStopAndFinalize(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jlongArray out_counts,
    jfloatArray out_ratios) {
    try {
        if (out_counts == nullptr || out_ratios == nullptr ||
            env->GetArrayLength(out_counts) < 4 || env->GetArrayLength(out_ratios) < 6) {
            clear_jni_exception(env);
            return miswolf::MW_ERR_BUFFER_TOO_SMALL;
        }
        auto session = resolve_session(handle);
        if (session == nullptr) {
            return miswolf::MW_ERR_INVALID_STATE;
        }
        int64_t counts[4]{};
        float ratios[6]{};
        const miswolf::MwStatus st = session->stop_and_finalize(counts, ratios);
        const jlong jcounts[4]{counts[0], counts[1], counts[2], counts[3]};
        const jfloat jratios[6]{ratios[0], ratios[1], ratios[2], ratios[3], ratios[4], ratios[5]};
        env->SetLongArrayRegion(out_counts, 0, 4, jcounts);
        if (clear_jni_exception(env)) {
            return miswolf::MW_ERR_INTERNAL;
        }
        env->SetFloatArrayRegion(out_ratios, 0, 6, jratios);
        if (clear_jni_exception(env)) {
            return miswolf::MW_ERR_INTERNAL;
        }
        return static_cast<jint>(st);
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeStartCompare(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jstring inst_pcm_path,
    jstring ref_vocal_pcm_path,
    jstring user_pcm_path,
    jlong start_media_frame,
    jlong user_frame_offset) {
    try {
        if (inst_pcm_path == nullptr || user_pcm_path == nullptr) {
            return miswolf::MW_ERR_INVALID_ARG;
        }
        auto session = resolve_session(handle);
        if (session == nullptr) {
            return miswolf::MW_ERR_INVALID_STATE;
        }
        std::string inst_path;
        std::string ref_path;
        std::string user_path;
        if (!jstring_to_utf8(env, inst_pcm_path, &inst_path) ||
            !jstring_to_utf8(env, ref_vocal_pcm_path, &ref_path) ||
            !jstring_to_utf8(env, user_pcm_path, &user_path)) {
            return miswolf::MW_ERR_INVALID_ARG;
        }
        return static_cast<jint>(session->start_compare(
            inst_path,
            ref_path,
            user_path,
            static_cast<int64_t>(start_media_frame),
            static_cast<int64_t>(user_frame_offset)));
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeSetCompareMix(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong handle,
    jfloat ref_weight,
    jfloat user_weight,
    jfloat inst_weight,
    jboolean lr_split) {
    try {
        auto session = resolve_session(handle);
        if (session == nullptr) {
            return miswolf::MW_ERR_INVALID_STATE;
        }
        return static_cast<jint>(session->set_compare_mix(
            static_cast<float>(ref_weight),
            static_cast<float>(user_weight),
            static_cast<float>(inst_weight),
            lr_split == JNI_TRUE));
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeSeekMediaFrame(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong handle,
    jlong media_frame) {
    try {
        auto session = resolve_session(handle);
        if (session == nullptr) {
            return miswolf::MW_ERR_INVALID_STATE;
        }
        return static_cast<jint>(session->seek_media_frame(static_cast<int64_t>(media_frame)));
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

// Zero-alloc JNI draw-phase poll: stack arrays + SetLongArrayRegion/SetFloatArrayRegion ONLY.
JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativePollRealtimeFrame(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jlongArray out_media_frame,
    jfloatArray out_pitch) {
    try {
        if (out_media_frame == nullptr || out_pitch == nullptr ||
            env->GetArrayLength(out_media_frame) < 2 || env->GetArrayLength(out_pitch) < 7) {
            clear_jni_exception(env);
            return miswolf::MW_ERR_BUFFER_TOO_SMALL;
        }
        auto session = resolve_session(handle);
        if (session == nullptr) {
            return miswolf::MW_ERR_INVALID_STATE;
        }
        int64_t longs[2]{};
        float floats[7]{};
        const int32_t rc = session->poll_realtime_frame(longs, floats);
        if (rc == 1) {
            const jlong jlongs[2]{longs[0], longs[1]};
            const jfloat jfloats[7]{
                floats[0], floats[1], floats[2], floats[3], floats[4], floats[5], floats[6]};
            env->SetLongArrayRegion(out_media_frame, 0, 2, jlongs);
            if (clear_jni_exception(env)) {
                return miswolf::MW_ERR_INTERNAL;
            }
            env->SetFloatArrayRegion(out_pitch, 0, 7, jfloats);
            if (clear_jni_exception(env)) {
                return miswolf::MW_ERR_INTERNAL;
            }
        }
        return static_cast<jint>(rc);
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeBuildRefFeaturesBin(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong job_id,
    jstring vocal_pcm_path,
    jint sample_format,
    jint source_type,
    jstring out_bin_path) {
    try {
        if (job_id <= 0 || vocal_pcm_path == nullptr || out_bin_path == nullptr) {
            return miswolf::MW_ERR_INVALID_ARG;
        }
        std::string in_path;
        std::string out_path;
        if (!jstring_to_utf8(env, vocal_pcm_path, &in_path) ||
            !jstring_to_utf8(env, out_bin_path, &out_path)) {
            return miswolf::MW_ERR_INVALID_ARG;
        }
        return static_cast<jint>(miswolf::build_ref_features_bin(
            static_cast<uint64_t>(job_id),
            in_path,
            static_cast<int32_t>(sample_format),
            static_cast<int32_t>(source_type),
            out_path));
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeFinalizeSeparatedStems(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong job_id,
    jstring orig_44k_path,
    jstring vocals_44k_path,
    jstring no_vocals_44k_path,
    jint source_type,
    jdouble corr_lr,
    jstring out_dir_path,
    jlongArray out_total_samples_48k) {
    try {
        if (job_id <= 0 || vocals_44k_path == nullptr || out_dir_path == nullptr) {
            return miswolf::MW_ERR_INVALID_ARG;
        }
        if (out_total_samples_48k == nullptr || env->GetArrayLength(out_total_samples_48k) < 1) {
            clear_jni_exception(env);
            return miswolf::MW_ERR_BUFFER_TOO_SMALL;
        }
        std::string orig_path;
        std::string vocals_path;
        std::string no_vocals_path;
        std::string out_dir;
        if (!jstring_to_utf8(env, orig_44k_path, &orig_path) ||
            !jstring_to_utf8(env, vocals_44k_path, &vocals_path) ||
            !jstring_to_utf8(env, no_vocals_44k_path, &no_vocals_path) ||
            !jstring_to_utf8(env, out_dir_path, &out_dir)) {
            return miswolf::MW_ERR_INVALID_ARG;
        }
        int64_t total_48k = 0;
        const miswolf::MwStatus st = miswolf::finalize_separated_stems(
            static_cast<uint64_t>(job_id),
            orig_path,
            vocals_path,
            no_vocals_path,
            static_cast<int32_t>(source_type),
            static_cast<double>(corr_lr),
            out_dir,
            &total_48k);
        const jlong jtotal = static_cast<jlong>(total_48k);
        env->SetLongArrayRegion(out_total_samples_48k, 0, 1, &jtotal);
        if (clear_jni_exception(env)) {
            return miswolf::MW_ERR_INTERNAL;
        }
        return static_cast<jint>(st);
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

JNIEXPORT void JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeCancelJob(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong job_id) {
    try {
        if (job_id > 0) {
            miswolf::JobRegistry::global().cancel_job(static_cast<uint64_t>(job_id));
        }
    } catch (...) {
    }
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeGetJobProgress(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong job_id) {
    try {
        if (job_id <= 0) {
            return -1;
        }
        return static_cast<jint>(
            miswolf::JobRegistry::global().get_progress(static_cast<uint64_t>(job_id)));
    } catch (...) {
        return -1;
    }
}

JNIEXPORT jint JNICALL
Java_com_miswolf_app_nativebridge_NativeBridge_nativeExtractUserTakeFeatures(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jlong job_id,
    jstring user_pcm_path,
    jfloat noise_floor_dbfs,
    jboolean agc_suspected,
    jobject out_direct_buf,
    jintArray out_written_bytes) {
    try {
        if (job_id <= 0 || user_pcm_path == nullptr || out_direct_buf == nullptr) {
            return miswolf::MW_ERR_INVALID_ARG;
        }
        if (out_written_bytes == nullptr || env->GetArrayLength(out_written_bytes) < 1) {
            clear_jni_exception(env);
            return miswolf::MW_ERR_BUFFER_TOO_SMALL;
        }
        auto* addr = static_cast<uint8_t*>(env->GetDirectBufferAddress(out_direct_buf));
        const jlong cap = env->GetDirectBufferCapacity(out_direct_buf);
        if (clear_jni_exception(env) || addr == nullptr || cap <= 0) {
            return miswolf::MW_ERR_BUFFER_TOO_SMALL;
        }
        std::string user_path;
        if (!jstring_to_utf8(env, user_pcm_path, &user_path)) {
            return miswolf::MW_ERR_INVALID_ARG;
        }

        int32_t written = 0;
        miswolf::MwStatus st = miswolf::MW_OK;
        if (handle == 0) {
            st = miswolf::extract_user_take_features_offline(
                static_cast<uint64_t>(job_id),
                user_path,
                static_cast<float>(noise_floor_dbfs),
                agc_suspected == JNI_TRUE,
                addr,
                static_cast<size_t>(cap),
                &written);
        } else {
            auto session = resolve_session(handle);
            if (session == nullptr) {
                return miswolf::MW_ERR_INVALID_STATE;
            }
            st = session->extract_user_take_features(
                static_cast<uint64_t>(job_id),
                user_path,
                static_cast<float>(noise_floor_dbfs),
                agc_suspected == JNI_TRUE,
                addr,
                static_cast<size_t>(cap),
                &written);
        }

        const jint jwritten = static_cast<jint>(written);
        env->SetIntArrayRegion(out_written_bytes, 0, 1, &jwritten);
        if (clear_jni_exception(env)) {
            return miswolf::MW_ERR_INTERNAL;
        }
        return static_cast<jint>(st);
    } catch (...) {
        return miswolf::MW_ERR_INTERNAL;
    }
}

}  // extern "C"
