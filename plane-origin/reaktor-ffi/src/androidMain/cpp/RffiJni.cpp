#include "RffiJni.hpp"
#include <reaktor/ffi/RffiAbi.h>

#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace reaktor::ffi::android {
namespace {

// Ordinary JNI only. A handler may allocate, block, make an upcall, or retire another runtime.
constexpr jint invalid = -static_cast<jint>(RFFI_ERR_INVALID_ARG);
constexpr jint drift = -static_cast<jint>(RFFI_ERR_CONTRACT_DRIFT);
constexpr jint unavailable = -static_cast<jint>(RFFI_ERR_UNAVAILABLE);

struct Channel {
    rffi_shm_channel_t* value = nullptr;
    bool unlink = false;
    ~Channel() { if (value) rffi_shm_close(value, unlink ? 1 : 0); }
};

std::mutex channel_mu;
std::unordered_map<jlong, std::shared_ptr<Channel>> channels;
uint64_t next_id = 1;

jlong own(rffi_shm_channel_t* raw, bool created = false) noexcept {
    if (!raw) return 0;
    Channel pending{raw, created};
    try {
        auto channel = std::make_shared<Channel>();
        channel->value = raw;
        channel->unlink = created;
        pending.value = nullptr;
        std::lock_guard lock(channel_mu);
        if (next_id > INT64_MAX) return 0;
        auto id = static_cast<jlong>(next_id++);
        channels.emplace(id, channel);
        return id;
    } catch (...) {
        return 0;
    }
}

std::shared_ptr<Channel> pin(jlong id) {
    std::lock_guard lock(channel_mu);
    auto it = channels.find(id);
    return it == channels.end() ? nullptr : it->second;
}

jint JNICALL abi(JNIEnv*, jclass, jint word) { return static_cast<jint>(rffi_abi_identity(word)); }
jlong JNICALL create(JNIEnv*, jclass) { return static_cast<jlong>(rffi_runtime_create()); }
jint JNICALL closeRuntime(JNIEnv*, jclass, jlong rt) { return rffi_runtime_close(rt); }
jint JNICALL builtins(JNIEnv*, jclass, jlong rt) { return rffi_register_builtin_ops(rt); }

bool bounded(jint size) { return size >= 0 && static_cast<uint32_t>(size) <= RFFI_MAX_CALL_BYTES; }

bool slice(JNIEnv* env, jbyteArray array, jint offset, jint size) {
    return array && offset >= 0 && bounded(size) && offset <= env->GetArrayLength(array) - size;
}

uint8_t* direct(JNIEnv* env, jobject buffer, jint size) {
    if (!buffer || !bounded(size) || env->GetDirectBufferCapacity(buffer) < size) return nullptr;
    return static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
}

template <typename Fn>
jint arrays(JNIEnv* env, jbyteArray req, jint off, jint len, jbyteArray resp, jint dest, jint cap, Fn dispatch) try {
    if (!slice(env, req, off, len) || !slice(env, resp, dest, cap)) return invalid;
    std::vector<uint8_t> input(len), output(cap);
    if (len) env->GetByteArrayRegion(req, off, len, reinterpret_cast<jbyte*>(input.data()));
    if (env->ExceptionCheck()) return invalid;
    const auto n = dispatch(input.data(), output.data());
    if (n > cap) return drift;
    if (n > 0) env->SetByteArrayRegion(resp, dest, n, reinterpret_cast<const jbyte*>(output.data()));
    return env->ExceptionCheck() ? invalid : n;
} catch (...) {
    return unavailable;
}

jint JNICALL callBytes(JNIEnv* env, jclass, jlong rt, jint op, jbyteArray req, jint off, jint len,
                       jbyteArray resp, jint dest, jint cap) {
    return arrays(env, req, off, len, resp, dest, cap, [=](const uint8_t* src, uint8_t* dst) {
        return rffi_call_sync_len(rt, op, src, len, dst, cap);
    });
}

jint JNICALL callDirect(JNIEnv* env, jclass, jlong rt, jint op, jobject req, jint len, jobject resp, jint cap) {
    auto* src = direct(env, req, len);
    auto* dst = direct(env, resp, cap);
    if ((!src && len) || (!dst && cap)) return invalid;
    const auto n = rffi_call_sync_len(rt, op, src, len, dst, cap);
    return n > cap ? drift : n;
}

jint JNICALL verifyDirect(JNIEnv* env, jclass, jobject buffer, jint len) {
    auto* data = direct(env, buffer, len);
    return data ? rffi_verify_struct_block(data, len) : static_cast<jint>(RFFI_ERR_BAD_STRUCT_BLOCK);
}

jint JNICALL getFd(JNIEnv*, jclass, jlong id) {
    auto channel = pin(id);
    return channel ? rffi_shm_get_fd(channel->value) : -1;
}

jlong JNICALL mappedSize(JNIEnv*, jclass, jlong id) {
    auto channel = pin(id);
    size_t size = 0;
    if (channel) rffi_shm_base_ptr(channel->value, &size);
    return static_cast<jlong>(size);
}

struct Utf {
    JNIEnv* env;
    jstring name;
    const char* text;
    Utf(JNIEnv* e, jstring n) : env(e), name(n), text(n ? e->GetStringUTFChars(n, nullptr) : nullptr) {}
    ~Utf() { if (text) env->ReleaseStringUTFChars(name, text); }
};

bool sizes(jint entries, jint bytes) {
    return entries >= 16 && (entries & (entries - 1)) == 0 && entries <= 65536 && bytes >= 65536 && bounded(bytes);
}

jlong JNICALL shmCreate(JNIEnv* env, jclass, jstring name, jint entries, jint bytes) try {
    Utf path(env, name);
    return path.text && sizes(entries, bytes) ? own(rffi_shm_create(path.text, entries, bytes), true) : 0;
} catch (...) { return 0; }

jlong JNICALL shmAttach(JNIEnv* env, jclass, jstring name) try {
    Utf path(env, name);
    return path.text ? own(rffi_shm_attach(path.text)) : 0;
} catch (...) { return 0; }

jlong JNICALL createFd(JNIEnv* env, jclass, jstring name, jint entries, jint bytes) try {
    Utf label(env, name);
    return label.text && sizes(entries, bytes) ? own(rffi_shm_create_fd(label.text, entries, bytes, nullptr)) : 0;
} catch (...) { return 0; }

jlong JNICALL attachFd(JNIEnv*, jclass, jint fd) try {
    return fd >= 0 ? own(rffi_shm_attach_fd(fd)) : 0;
} catch (...) { return 0; }

jbyteArray JNICALL shmIdentity(JNIEnv* env, jclass, jlong id) {
    auto channel = pin(id);
    uint8_t bytes[16];
    if (!channel || rffi_shm_identity(channel->value, bytes)) return nullptr;
    auto result = env->NewByteArray(16);
    if (result) env->SetByteArrayRegion(result, 0, 16, reinterpret_cast<jbyte*>(bytes));
    return result;
}

jlong JNICALL attachVerified(JNIEnv* env, jclass, jint fd, jbyteArray identity) try {
    if (fd < 0 || !identity || env->GetArrayLength(identity) != 16) return 0;
    uint8_t bytes[16];
    env->GetByteArrayRegion(identity, 0, 16, reinterpret_cast<jbyte*>(bytes));
    return env->ExceptionCheck() ? 0 : own(rffi_shm_attach_fd_verified(fd, bytes));
} catch (...) { return 0; }

void JNICALL closeChannel(JNIEnv*, jclass, jlong id, jboolean unlink) {
    std::shared_ptr<Channel> channel;
    {
        std::lock_guard lock(channel_mu);
        auto it = channels.find(id);
        if (it == channels.end()) return;
        channel = std::move(it->second);
        channels.erase(it);
        channel->unlink = unlink && channel->unlink;
    }
    // Removal fences new calls. The last active call releases the mapping.
}

jint JNICALL sendFd(JNIEnv*, jclass, jint socket, jint fd) { return rffi_shm_send_fd(socket, fd); }
jint JNICALL recvFd(JNIEnv*, jclass, jint socket) { return rffi_shm_recv_fd(socket); }

jint JNICALL shmDirect(JNIEnv* env, jclass, jlong id, jint op, jobject req, jint len, jobject resp, jint cap, jint spin, jlong timeout) {
    auto channel = pin(id);
    auto* src = direct(env, req, len);
    auto* dst = direct(env, resp, cap);
    if (!channel || spin < 0 || timeout < 0 || (!src && len) || (!dst && cap)) return invalid;
    const auto n = rffi_shm_call_timeout(channel->value, op, src, len, dst, cap, spin, timeout);
    return n > cap ? drift : n;
}

jint JNICALL shmBytes(JNIEnv* env, jclass, jlong id, jint op, jbyteArray req, jint off, jint len,
                      jbyteArray resp, jint dest, jint cap, jint spin, jlong timeout) {
    auto channel = pin(id);
    if (!channel || spin < 0 || timeout < 0) return invalid;
    return arrays(env, req, off, len, resp, dest, cap, [&](const uint8_t* src, uint8_t* dst) {
        return rffi_shm_call_timeout(channel->value, op, src, len, dst, cap, spin, timeout);
    });
}

jint JNICALL serve(JNIEnv*, jclass, jlong id, jlong rt, jint spin, jint timeout) {
    auto channel = pin(id);
    if (!channel || spin < 0 || timeout < 0) return invalid;
    return rffi_shm_serve_once(channel->value, rt, spin, timeout);
}

#define RFFI_METHOD(name, signature, entry) {const_cast<char*>(name), const_cast<char*>(signature), reinterpret_cast<void*>(entry)}
const JNINativeMethod methods[] = {
    RFFI_METHOD("rffiAbiIdentity", "(I)I", abi),
    RFFI_METHOD("rffiRuntimeCreate", "()J", create),
    RFFI_METHOD("rffiRuntimeClose", "(J)I", closeRuntime),
    RFFI_METHOD("rffiRegisterBuiltins", "(J)I", builtins),
    RFFI_METHOD("rffiCallSyncDirect", "(JILjava/nio/ByteBuffer;ILjava/nio/ByteBuffer;I)I", callDirect),
    RFFI_METHOD("rffiVerifyStructDirect", "(Ljava/nio/ByteBuffer;I)I", verifyDirect),
    RFFI_METHOD("rffiShmGetFd", "(J)I", getFd),
    RFFI_METHOD("rffiShmMappedSize", "(J)J", mappedSize),
    RFFI_METHOD("rffiCallSyncBytes", "(JI[BII[BII)I", callBytes),
    RFFI_METHOD("rffiShmCreate", "(Ljava/lang/String;II)J", shmCreate),
    RFFI_METHOD("rffiShmAttach", "(Ljava/lang/String;)J", shmAttach),
    RFFI_METHOD("rffiShmCreateFd", "(Ljava/lang/String;II)J", createFd),
    RFFI_METHOD("rffiShmIdentity", "(J)[B", shmIdentity),
    RFFI_METHOD("rffiShmAttachVerified", "(I[B)J", attachVerified),
    RFFI_METHOD("rffiShmAttachFd", "(I)J", attachFd),
    RFFI_METHOD("rffiShmClose", "(JZ)V", closeChannel),
    RFFI_METHOD("rffiShmSendFd", "(II)I", sendFd),
    RFFI_METHOD("rffiShmRecvFd", "(I)I", recvFd),
    RFFI_METHOD("rffiShmCallDirect", "(JILjava/nio/ByteBuffer;ILjava/nio/ByteBuffer;IIJ)I", shmDirect),
    RFFI_METHOD("rffiShmCallBytes", "(JI[BII[BIIIJ)I", shmBytes),
    RFFI_METHOD("rffiShmServeOnce", "(JJII)I", serve),
};
#undef RFFI_METHOD
} // namespace

void registerRffiNatives(JNIEnv* env) {
    auto cls = env->FindClass("dev/shibasis/reaktor/ffi/tier1/AndroidFfiNative");
    if (!cls) return;
    env->RegisterNatives(cls, methods, static_cast<jint>(sizeof(methods) / sizeof(methods[0])));
    env->DeleteLocalRef(cls);
}
} // namespace reaktor::ffi::android
