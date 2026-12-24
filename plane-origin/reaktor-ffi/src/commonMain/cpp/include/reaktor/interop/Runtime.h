#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct ReaktorInteropRuntime ReaktorInteropRuntime;
typedef struct ReaktorInteropResult ReaktorInteropResult;
typedef ReaktorInteropResult* (*ReaktorHostDispatch)(void* context, const char* module, const char* operation, const char* request);

/* Each result is caller-owned. Callbacks transfer their result to the runtime. */
ReaktorInteropResult* ReaktorInterop_success(const char* value);
ReaktorInteropResult* ReaktorInterop_failure(const char* error);
const char* ReaktorInterop_value(const ReaktorInteropResult* result);
const char* ReaktorInterop_error(const ReaktorInteropResult* result);
void ReaktorInterop_release(ReaktorInteropResult* result);

typedef struct ReaktorInteropMemoryConfig {
    size_t initHeapBytes;
    size_t maxHeapBytes;
    double occupancyTarget;
    int releaseUnusedYoungOnFull;
    int recordGcStats;
} ReaktorInteropMemoryConfig;

typedef struct ReaktorInteropHeapStats {
    uint64_t allocatedBytes;
    uint64_t heapSizeBytes;
    uint64_t externalBytes;
    uint64_t totalAllocatedBytes;
    uint64_t vaBytes;
    uint64_t numCollections;
} ReaktorInteropHeapStats;

/* Runtimes are thread-confined. Close on the creating thread, outside callbacks. */
ReaktorInteropRuntime* ReaktorInterop_create(ReaktorHostDispatch dispatch, void* context);
ReaktorInteropRuntime* ReaktorInterop_createWithMemory(ReaktorHostDispatch dispatch, void* context, const ReaktorInteropMemoryConfig* memory);
ReaktorInteropResult* ReaktorInterop_close(ReaktorInteropRuntime* runtime);
ReaktorInteropResult* ReaktorInterop_trimMemory(ReaktorInteropRuntime* runtime, const char* cause);
int ReaktorInterop_heapStats(ReaktorInteropRuntime* runtime, ReaktorInteropHeapStats* outStats);
ReaktorInteropResult* ReaktorInterop_native(ReaktorInteropRuntime* runtime, const char* module, const char* operation, const char* request);
ReaktorInteropResult* ReaktorInterop_typescript(ReaktorInteropRuntime* runtime, const char* module, const char* operation, const char* request);
ReaktorInteropResult* ReaktorInterop_evaluate(ReaktorInteropRuntime* runtime, const char* source, const char* sourceName);
ReaktorInteropResult* ReaktorInterop_export(ReaktorInteropRuntime* runtime, const char* module, const char* operation, ReaktorHostDispatch dispatch, void* context);

/* Zero-copy RFFI binary runtime & Hermes V1 bytecode (.hbc) extensions */
uint64_t ReaktorInterop_rffiHandle(ReaktorInteropRuntime* runtime);
ReaktorInteropResult* ReaktorInterop_attachRffi(ReaktorInteropRuntime* runtime, uint64_t rffiHandle);
ReaktorInteropResult* ReaktorInterop_evaluateBytes(ReaktorInteropRuntime* runtime, const uint8_t* bytes, size_t length, const char* sourceName);
ReaktorInteropResult* ReaktorInterop_evaluateFile(ReaktorInteropRuntime* runtime, const char* filePath, const char* sourceName);
int ReaktorInterop_isHermesBytecode(const uint8_t* bytes, size_t length);
uint32_t ReaktorInterop_bytecodeVersion(void);

#ifdef __cplusplus
}
#endif
