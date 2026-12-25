#include <jni.h>
#include <cstdint>
#include "miswolf/contracts_v2.h"

extern "C" {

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
        if (addr == nullptr || cap < static_cast<jlong>(length)) {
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

}  // extern "C"
