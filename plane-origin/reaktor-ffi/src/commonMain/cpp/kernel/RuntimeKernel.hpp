#pragma once

#include <reaktor/interop/Runtime.hpp>
#include <hermes/hermes.h>
#include <map>
#include <thread>

namespace reaktor::interop::kernel {
class RuntimeKernel final {
public:
    explicit RuntimeKernel(Dispatch host, MemoryConfig memory = {})
        : host_(std::move(host)), memory_(std::move(memory)), owner_(std::this_thread::get_id()) {}
    ~RuntimeKernel();
    void exportFunction(std::string module, std::string operation, Function function);
    std::string callNative(std::string_view module, std::string_view operation, std::string_view request);
    std::string callTypeScript(std::string_view module, std::string_view operation, std::string_view request);
    void evaluate(std::string_view source, std::string_view sourceName);
    void evaluateBytes(const uint8_t* bytes, size_t length, std::string_view sourceName);
    void evaluateFile(std::string_view filePath, std::string_view sourceName);
    uint64_t rffiHandle();
    void attachRffiRuntime(uint64_t handle);
    void trimMemory(std::string_view cause = "memory_pressure");
    HeapStats heapStats() const;
    const MemoryConfig& memoryConfig() const noexcept { return memory_; }
    static bool isHermesBytecode(const uint8_t* bytes, size_t length);
    static uint32_t bytecodeVersion();
    void checkCanClose() const;
private:
    Dispatch host_;
    MemoryConfig memory_;
    std::thread::id owner_;
    unsigned activeCalls_ = 0;
    uint64_t rffiHandle_ = 0;
    bool ownsRffiHandle_ = false;
    std::map<std::pair<std::string, std::string>, Function> functions_;
    std::unique_ptr<facebook::hermes::HermesRuntime> javascript_;
    facebook::hermes::HermesRuntime& javascript();
    void checkThread() const;
    class Call;
};
}
