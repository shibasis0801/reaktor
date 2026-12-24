#include <jni.h>
#include "reaktor_struct/reaktor_struct.h"

#include <cstdint>
#include <cstring>

namespace {

constexpr jint bad_length = 4; // RS_ERR_BAD_LENGTH

const uint8_t* rows(JNIEnv* env, jobject buffer, jint offset, jint count, jint stride) {
    if (!buffer || offset < 0 || count < 0 || stride <= 0) return nullptr;
    const auto capacity = env->GetDirectBufferCapacity(buffer);
    if (offset > capacity || count > (capacity - offset) / stride) return nullptr;
    const auto* base = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
    return base ? base + offset : nullptr;
}

static jint JNICALL rsVerifyBytesDirect(JNIEnv* env, jclass, jobject buffer) {
    if (!buffer) return bad_length;
    const auto capacity = env->GetDirectBufferCapacity(buffer);
    if (capacity < 0) return bad_length;
    const auto* bytes = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
    return rs_verify_bytes(bytes, static_cast<uint64_t>(capacity), nullptr, nullptr);
}

static jdouble JNICALL rsSumF64I32StridedDirect(JNIEnv* env, jclass, jobject buffer, jint offset,
                                               jint count, jint stride, jint f64, jint i32) {
    return rs_sum_f64_i32_strided(rows(env, buffer, offset, count, stride), count, stride, f64, i32);
}

static jlong JNICALL rsCountFilterU8I32Direct(JNIEnv* env, jclass, jobject buffer, jint offset,
                                             jint count, jint stride, jint u8, jint i32, jint threshold) {
    return rs_count_filter_u8_i32(rows(env, buffer, offset, count, stride), count, stride, u8, i32, threshold);
}

static jlong JNICALL rsCountStr16EqDirect(JNIEnv* env, jclass, jobject buffer, jint offset, jint count,
                                         jint stride, jint field, jlong k0, jlong k1) {
    return rs_count_str16_eq(rows(env, buffer, offset, count, stride), count, stride, field, k0, k1);
}

static jint JNICALL rsVerifyBytesArray(JNIEnv* env, jclass, jbyteArray array, jint off, jint len) {
    if (!array || off < 0 || len < 0) return bad_length;
    const jsize size = env->GetArrayLength(array);
    if (off > size || len > size - off) return bad_length;
    jbyte* raw = env->GetByteArrayElements(array, nullptr);
    if (!raw) return bad_length;
    rs_limits limits = rs_default_limits();
    const rs_status st = rs_verify_bytes(
        reinterpret_cast<const uint8_t*>(raw) + off,
        static_cast<uint64_t>(len),
        &limits,
        nullptr
    );
    env->ReleaseByteArrayElements(array, raw, JNI_ABORT);
    return static_cast<jint>(st);
}

static jint JNICALL rsVerifyUtf8Array(JNIEnv* env, jclass, jbyteArray array, jint off, jint len) {
    if (!array || off < 0 || len < 0) return bad_length;
    const jsize size = env->GetArrayLength(array);
    if (off > size || len > size - off) return bad_length;
    jbyte* raw = env->GetByteArrayElements(array, nullptr);
    if (!raw) return bad_length;
    const rs_status st = rs_verify_utf8(
        reinterpret_cast<const uint8_t*>(raw) + off,
        static_cast<uint64_t>(len),
        nullptr
    );
    env->ReleaseByteArrayElements(array, raw, JNI_ABORT);
    return static_cast<jint>(st);
}

static jlong JNICALL rsCountStr16EqArray(
    JNIEnv* env,
    jclass,
    jbyteArray array,
    jint baseOff,
    jint count,
    jint stride,
    jint strOff,
    jlong k0,
    jlong k1
) {
    if (!array || baseOff < 0 || count <= 0 || stride <= 0 || strOff < 0) return 0;
    const jsize size = env->GetArrayLength(array);
    const uint64_t needed = static_cast<uint64_t>(baseOff) +
        static_cast<uint64_t>(count - 1) * static_cast<uint64_t>(stride) +
        static_cast<uint64_t>(strOff) + 16ull;
    if (needed > static_cast<uint64_t>(size) || baseOff > size || count > (size - baseOff) / stride) return 0;
    jbyte* raw = env->GetByteArrayElements(array, nullptr);
    if (!raw) return 0;
    const uint64_t res = rs_count_str16_eq(
        reinterpret_cast<const uint8_t*>(raw) + baseOff,
        static_cast<uint32_t>(count),
        static_cast<uint32_t>(stride),
        static_cast<uint32_t>(strOff),
        static_cast<uint64_t>(k0),
        static_cast<uint64_t>(k1)
    );
    env->ReleaseByteArrayElements(array, raw, JNI_ABORT);
    return static_cast<jlong>(res);
}

static jlong JNICALL rsCountFilterU8I32Array(
    JNIEnv* env,
    jclass,
    jbyteArray array,
    jint baseOff,
    jint count,
    jint stride,
    jint u8Off,
    jint i32Off,
    jint gtThreshold
) {
    if (!array || baseOff < 0 || count <= 0 || stride <= 0 || u8Off < 0 || i32Off < 0) return 0;
    const jsize size = env->GetArrayLength(array);
    const uint64_t tailField = (static_cast<uint64_t>(i32Off) + 4ull > static_cast<uint64_t>(u8Off) + 1ull)
        ? (static_cast<uint64_t>(i32Off) + 4ull)
        : (static_cast<uint64_t>(u8Off) + 1ull);
    const uint64_t needed = static_cast<uint64_t>(baseOff) +
        static_cast<uint64_t>(count - 1) * static_cast<uint64_t>(stride) + tailField;
    if (needed > static_cast<uint64_t>(size) || baseOff > size || count > (size - baseOff) / stride) return 0;
    jbyte* raw = env->GetByteArrayElements(array, nullptr);
    if (!raw) return 0;
    const uint64_t res = rs_count_filter_u8_i32(
        reinterpret_cast<const uint8_t*>(raw) + baseOff,
        static_cast<uint32_t>(count),
        static_cast<uint32_t>(stride),
        static_cast<uint32_t>(u8Off),
        static_cast<uint32_t>(i32Off),
        static_cast<int32_t>(gtThreshold)
    );
    env->ReleaseByteArrayElements(array, raw, JNI_ABORT);
    return static_cast<jlong>(res);
}

#define RS_METHOD(name, sig, fn) {const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn)}
static const JNINativeMethod kMethods[] = {
    RS_METHOD("rsVerifyBytesDirect", "(Ljava/nio/ByteBuffer;)I", rsVerifyBytesDirect),
    RS_METHOD("rsSumF64I32StridedDirect", "(Ljava/nio/ByteBuffer;IIIII)D", rsSumF64I32StridedDirect),
    RS_METHOD("rsCountFilterU8I32Direct", "(Ljava/nio/ByteBuffer;IIIIII)J", rsCountFilterU8I32Direct),
    RS_METHOD("rsCountStr16EqDirect", "(Ljava/nio/ByteBuffer;IIIIJJ)J", rsCountStr16EqDirect),
    RS_METHOD("rsVerifyBytesArray", "([BII)I", rsVerifyBytesArray),
    RS_METHOD("rsVerifyUtf8Array", "([BII)I", rsVerifyUtf8Array),
    RS_METHOD("rsCountStr16EqArray", "([BIIIIJJ)J", rsCountStr16EqArray),
    RS_METHOD("rsCountFilterU8I32Array", "([BIIIIII)J", rsCountFilterU8I32Array),
};
#undef RS_METHOD

} // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }
    jclass cls = env->FindClass("dev/shibasis/reaktor/struct/memory/StructNativeBridge");
    if (!cls) return JNI_ERR;
    if (env->RegisterNatives(cls, kMethods, static_cast<jint>(sizeof(kMethods) / sizeof(kMethods[0]))) != JNI_OK) {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}
