#include <reaktor/interop/Runtime.hpp>
#include <kernel/RuntimeKernel.hpp>
#ifdef REAKTOR_INTEROP_EXPORTS_HEADER
#include REAKTOR_INTEROP_EXPORTS_HEADER
#endif

namespace reaktor::interop {
Runtime::Runtime(Dispatch host, MemoryConfig memory)
    : kernel_(std::make_unique<kernel::RuntimeKernel>(std::move(host), std::move(memory))) {
#ifdef REAKTOR_INTEROP_EXPORTS_HEADER
    generated::install(*this);
#endif
}
Runtime::~Runtime() = default;
void Runtime::exportFunction(std::string module, std::string operation, Function function) {
    kernel_->exportFunction(std::move(module), std::move(operation), std::move(function));
}
std::string Runtime::callNative(std::string_view module, std::string_view operation, std::string_view request) {
    return kernel_->callNative(module, operation, request);
}
std::string Runtime::callTypeScript(std::string_view module, std::string_view operation, std::string_view request) {
    return kernel_->callTypeScript(module, operation, request);
}
void Runtime::evaluate(std::string_view source, std::string_view sourceName) { kernel_->evaluate(source, sourceName); }
void Runtime::evaluateBytes(const uint8_t* bytes, size_t length, std::string_view sourceName) {
    kernel_->evaluateBytes(bytes, length, sourceName);
}
void Runtime::evaluateFile(std::string_view filePath, std::string_view sourceName) {
    kernel_->evaluateFile(filePath, sourceName);
}
uint64_t Runtime::rffiHandle() { return kernel_->rffiHandle(); }
void Runtime::attachRffiRuntime(uint64_t handle) { kernel_->attachRffiRuntime(handle); }
void Runtime::trimMemory(std::string_view cause) { kernel_->trimMemory(cause); }
HeapStats Runtime::heapStats() const { return kernel_->heapStats(); }
const MemoryConfig& Runtime::memoryConfig() const { return kernel_->memoryConfig(); }
bool Runtime::isHermesBytecode(const uint8_t* bytes, size_t length) {
    return kernel::RuntimeKernel::isHermesBytecode(bytes, length);
}
uint32_t Runtime::bytecodeVersion() { return kernel::RuntimeKernel::bytecodeVersion(); }
void Runtime::checkCanClose() const { kernel_->checkCanClose(); }
}
