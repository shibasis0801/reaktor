#include "RffiJni.hpp"

#include <exception>
#include <fbjni/fbjni.h>
#include <reaktor/interop/Runtime.hpp>

namespace jni = facebook::jni;
using reaktor::interop::Runtime;

using InvokeHostMethod = jni::JMethod<
    jni::local_ref<jni::JString>(
        jni::alias_ref<jni::JString>,
        jni::alias_ref<jni::JString>,
        jni::alias_ref<jni::JString>
    )
>;

struct Owner {
    jni::global_ref<jni::JObject> host;
    InvokeHostMethod invokeHostMethod;
    Runtime runtime;

    explicit Owner(jni::alias_ref<jni::JObject> hostObj)
        : host(jni::make_global(hostObj)),
          invokeHostMethod(hostObj->getClass()->getMethod<
              jni::local_ref<jni::JString>(
                  jni::alias_ref<jni::JString>,
                  jni::alias_ref<jni::JString>,
                  jni::alias_ref<jni::JString>
              )>("invokeHost")),
          runtime([this](std::string_view module, std::string_view operation, std::string_view request) {
              return invokeHostMethod(
                  this->host,
                  jni::make_jstring(std::string(module)),
                  jni::make_jstring(std::string(operation)),
                  jni::make_jstring(std::string(request))
              )->toStdString();
          }) {}
};

struct JRuntime : jni::JavaClass<JRuntime> {
    static constexpr auto kJavaDescriptor = "Ldev/shibasis/reaktor/ffi/interop/kernel/AndroidKernel;";

    static Owner& owner(jlong handle) {
        if (!handle) throw std::invalid_argument("Interop runtime is closed");
        return *reinterpret_cast<Owner*>(handle);
    }

    static jlong create(jni::alias_ref<JRuntime> self) { return reinterpret_cast<jlong>(new Owner(self)); }

    static void destroy(jni::alias_ref<JRuntime>, jlong handle) {
        owner(handle).runtime.checkCanClose();
        delete &owner(handle);
    }

    static jni::local_ref<jni::JString> nativeCall(
        jni::alias_ref<JRuntime>,
        jlong handle,
        jni::alias_ref<jni::JString> module,
        jni::alias_ref<jni::JString> operation,
        jni::alias_ref<jni::JString> request
    ) {
        return jni::make_jstring(owner(handle).runtime.callNative(
            module->toStdString(), operation->toStdString(), request->toStdString()));
    }

    static jni::local_ref<jni::JString> typescriptCall(
        jni::alias_ref<JRuntime>,
        jlong handle,
        jni::alias_ref<jni::JString> module,
        jni::alias_ref<jni::JString> operation,
        jni::alias_ref<jni::JString> request
    ) {
        return jni::make_jstring(owner(handle).runtime.callTypeScript(
            module->toStdString(), operation->toStdString(), request->toStdString()));
    }

    static void evaluateSource(
        jni::alias_ref<JRuntime>,
        jlong handle,
        jni::alias_ref<jni::JString> source,
        jni::alias_ref<jni::JString> name
    ) {
        owner(handle).runtime.evaluate(source->toStdString(), name->toStdString());
    }

    static void evaluateBytesNative(
        jni::alias_ref<JRuntime>,
        jlong handle,
        jni::alias_ref<jni::JArrayByte> bytes,
        jni::alias_ref<jni::JString> name
    ) {
        auto pinned = bytes->pin();
        owner(handle).runtime.evaluateBytes(
            reinterpret_cast<const uint8_t*>(pinned.get()),
            static_cast<size_t>(pinned.size()),
            name->toStdString()
        );
    }

    static void evaluateFileNative(
        jni::alias_ref<JRuntime>,
        jlong handle,
        jni::alias_ref<jni::JString> filePath,
        jni::alias_ref<jni::JString> name
    ) {
        owner(handle).runtime.evaluateFile(filePath->toStdString(), name->toStdString());
    }

    static jlong rffiHandleNative(jni::alias_ref<JRuntime>, jlong handle) {
        return static_cast<jlong>(owner(handle).runtime.rffiHandle());
    }

    static void attachRffiNative(jni::alias_ref<JRuntime>, jlong handle, jlong rffiHandle) {
        owner(handle).runtime.attachRffiRuntime(static_cast<uint64_t>(rffiHandle));
    }

    static jni::local_ref<jni::JArrayLong> heapStatsNative(jni::alias_ref<JRuntime>, jlong handle) {
        const auto stats = owner(handle).runtime.heapStats();
        auto arr = jni::JArrayLong::newArray(6);
        const jlong values[6] = {
            static_cast<jlong>(stats.allocatedBytes),
            static_cast<jlong>(stats.heapSizeBytes),
            static_cast<jlong>(stats.externalBytes),
            static_cast<jlong>(stats.totalAllocatedBytes),
            static_cast<jlong>(stats.vaBytes),
            static_cast<jlong>(stats.numCollections),
        };
        arr->setRegion(0, 6, values);
        return arr;
    }

    static jint bytecodeVersionNative(jni::alias_ref<JRuntime>) {
        return static_cast<jint>(Runtime::bytecodeVersion());
    }

    static jboolean isHermesBytecodeNative(jni::alias_ref<JRuntime>, jni::alias_ref<jni::JArrayByte> bytes) {
        auto pinned = bytes->pin();
        return Runtime::isHermesBytecode(
            reinterpret_cast<const uint8_t*>(pinned.get()),
            static_cast<size_t>(pinned.size())
        ) ? JNI_TRUE : JNI_FALSE;
    }

    static void trimMemoryNative(jni::alias_ref<JRuntime>, jlong handle, jni::alias_ref<jni::JString> cause) {
        owner(handle).runtime.trimMemory(cause->toStdString());
    }

    static void registerNatives() {
        javaClassStatic()->registerNatives({
            makeNativeMethod("create", create),
            makeNativeMethod("destroy", destroy),
            makeNativeMethod("nativeCall", nativeCall),
            makeNativeMethod("typescriptCall", typescriptCall),
            makeNativeMethod("evaluateSource", evaluateSource),
            makeNativeMethod("evaluateBytesNative", evaluateBytesNative),
            makeNativeMethod("evaluateFileNative", evaluateFileNative),
            makeNativeMethod("rffiHandleNative", rffiHandleNative),
            makeNativeMethod("attachRffiNative", attachRffiNative),
            makeNativeMethod("heapStatsNative", heapStatsNative),
            makeNativeMethod("bytecodeVersionNative", bytecodeVersionNative),
            makeNativeMethod("isHermesBytecodeNative", isHermesBytecodeNative),
            makeNativeMethod("trimMemoryNative", trimMemoryNative),
        });
    }
};

jint JNI_OnLoad(JavaVM* vm, void*) {
    return jni::initialize(vm, [vm] {
        JRuntime::registerNatives();
        JNIEnv* env = nullptr;
        if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK && env) {
            reaktor::ffi::android::registerRffiNatives(env);
        }
    });
}
