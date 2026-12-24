#include <jni.h>
#include <reaktor/ffi/RffiAbi.h>
#include <reaktor/interop/Runtime.hpp>

#include <cstdio>
#include <cstring>
#include <string>

// Forward-declare codepush_host main renamed via -Dmain=codepush_host_main
extern int codepush_host_main(int argc, char** argv);

// Optional fbjni initializer symbol exported by libfbjni.so
namespace facebook::jni {
void initialize(JavaVM* vm, std::function<void()>&& init);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    facebook::jni::initialize(vm, [] {});
    return JNI_VERSION_1_6;
}

extern "C" {

JNIEXPORT jlong JNICALL Java_AndroidArtBench_nativeInit(JNIEnv*, jclass) {
    uint64_t rt = rffi_runtime_create();
    if (rt != 0) rffi_register_builtin_ops(rt);
    return static_cast<jlong>(rt);
}

JNIEXPORT void JNICALL Java_AndroidArtBench_nativeClose(JNIEnv*, jclass, jlong rt) {
    if (rt != 0) rffi_runtime_close(static_cast<uint64_t>(rt));
}

JNIEXPORT jint JNICALL Java_AndroidArtBench_nativeCallDirect(
    JNIEnv* env, jclass, jlong rt, jint opId, jobject reqBuf, jint reqLen, jobject respBuf, jint respCap
) {
    const auto* req = static_cast<const uint8_t*>(env->GetDirectBufferAddress(reqBuf));
    auto* resp = static_cast<uint8_t*>(env->GetDirectBufferAddress(respBuf));
    return rffi_call_sync_len(static_cast<uint64_t>(rt), static_cast<uint32_t>(opId),
                              req, static_cast<uint32_t>(reqLen), resp, static_cast<uint32_t>(respCap));
}

JNIEXPORT jint JNICALL Java_AndroidArtBench_nativeCallCritical(
    JNIEnv* env, jclass, jlong rt, jint opId, jbyteArray reqArr, jint reqLen, jbyteArray respArr, jint respCap
) {
    auto* req = static_cast<const uint8_t*>(env->GetPrimitiveArrayCritical(reqArr, nullptr));
    auto* resp = static_cast<uint8_t*>(env->GetPrimitiveArrayCritical(respArr, nullptr));
    int32_t n = -1;
    if (req && resp) {
        n = rffi_call_sync_len(static_cast<uint64_t>(rt), static_cast<uint32_t>(opId),
                               req, static_cast<uint32_t>(reqLen), resp, static_cast<uint32_t>(respCap));
    }
    if (resp) env->ReleasePrimitiveArrayCritical(respArr, resp, 0);
    if (req) env->ReleasePrimitiveArrayCritical(reqArr, const_cast<uint8_t*>(req), JNI_ABORT);
    return n;
}

JNIEXPORT jint JNICALL Java_AndroidArtBench_nativeBatchDirect(
    JNIEnv* env, jclass, jlong rt, jint opId, jint count, jint reqStride, jobject reqBuf, jint respStride, jobject respBuf
) {
    if (count > 256) return -1;
    const auto* req = static_cast<const uint8_t*>(env->GetDirectBufferAddress(reqBuf));
    auto* resp = static_cast<uint8_t*>(env->GetDirectBufferAddress(respBuf));
    rffi_batch_item_t items[256];
    for (int i = 0; i < count; ++i) {
        items[i] = rffi_batch_item_t{static_cast<uint32_t>(opId), static_cast<uint32_t>(i * reqStride),
                                     static_cast<uint32_t>(reqStride), 0u, 0u, RFFI_OK};
    }
    uint32_t rc = rffi_batch_call(static_cast<uint64_t>(rt), items, static_cast<uint32_t>(count),
                                  req, static_cast<uint32_t>(count * reqStride),
                                  resp, static_cast<uint32_t>(count * respStride));
    if (rc != RFFI_OK) return -static_cast<jint>(rc);
    int ok = 0;
    for (int i = 0; i < count; ++i) if (items[i].status == RFFI_OK) ++ok;
    return ok;
}

JNIEXPORT jstring JNICALL Java_AndroidArtBench_nativeJsonReduce(JNIEnv* env, jclass, jstring reqStr) {
    const char* s = env->GetStringUTFChars(reqStr, nullptr);
    uint64_t sum = 0, cur = 0;
    bool inNum = false;
    if (s) {
        for (const char* p = s; *p; ++p) {
            if (*p >= '0' && *p <= '9') { cur = cur * 10 + static_cast<uint64_t>(*p - '0'); inNum = true; }
            else if (inNum) { sum += cur; cur = 0; inNum = false; }
        }
        if (inNum) sum += cur;
        env->ReleaseStringUTFChars(reqStr, s);
    }
    char out[64];
    std::snprintf(out, sizeof(out), "{\"sum\":%llu}", static_cast<unsigned long long>(sum));
    return env->NewStringUTF(out);
}

JNIEXPORT jint JNICALL Java_AndroidArtBench_nativeRunHermesCodePush(JNIEnv* env, jclass, jstring jsPathJ, jstring hbcPathJ) {
    const char* jsC = env->GetStringUTFChars(jsPathJ, nullptr);
    const char* hbcC = env->GetStringUTFChars(hbcPathJ, nullptr);
    std::string arg0 = "android_hermes_codepush";
    std::string arg1 = jsC ? jsC : "";
    std::string arg2 = hbcC ? hbcC : "";
    if (jsC) env->ReleaseStringUTFChars(jsPathJ, jsC);
    if (hbcC) env->ReleaseStringUTFChars(hbcPathJ, hbcC);
    char* argv[3] = {arg0.data(), arg1.data(), arg2.data()};
    return codepush_host_main(3, argv);
}

} // extern "C"
