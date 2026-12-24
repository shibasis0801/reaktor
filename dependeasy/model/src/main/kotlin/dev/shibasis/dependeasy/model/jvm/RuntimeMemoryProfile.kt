package dev.shibasis.dependeasy.model.jvm

import dev.shibasis.dependeasy.model.Apple
import kotlinx.serialization.Serializable

/**
 * Declarative launch-time and compile-time memory/GC profiles owned by Dependeasy.
 *
 * Each runtime target consumes only the facts applicable to its execution model:
 * - JVM desktop and kernel hosts consume [jvmArgs] (Generational ZGC + uncommit delay).
 * - JVM server containers consume [javaToolOptions] (reserving headroom for off-heap
 *   `reaktor-struct` / Panama slabs, metaspace, and direct buffers).
 * - Apple Kotlin/Native frameworks consume [kotlinNativeBinaryOptions].
 */
@Serializable
enum class RuntimeMemoryProfile {
    InteractiveDesktop,
    KernelHost,
    ServerThroughput,
    ServerLowLatency,
    IosApp,
    IosExtension;

    val isDesktopJvm: Boolean get() = this == InteractiveDesktop || this == KernelHost
    val isServerJvm: Boolean get() = this == ServerThroughput || this == ServerLowLatency
    val isAppleNative: Boolean get() = this == IosApp || this == IosExtension

    fun jvmArgs(): List<String> = when (this) {
        InteractiveDesktop -> listOf("-XX:+UseZGC", "-XX:SoftMaxHeapSize=1g", "-XX:ZUncommitDelay=60")
        KernelHost -> listOf("-XX:+UseZGC", "-Xmx12g", "-XX:SoftMaxHeapSize=3g", "-XX:ZUncommitDelay=60")
        ServerThroughput -> listOf(
            "-XX:+ExitOnOutOfMemoryError",
            "-XX:+UseG1GC",
            "-XX:MaxRAMPercentage=65",
            "-XX:InitialRAMPercentage=50",
            "-XX:MaxMetaspaceSize=256m",
        )
        ServerLowLatency -> listOf(
            "-XX:+ExitOnOutOfMemoryError",
            "-XX:+UseZGC",
            "-XX:MaxRAMPercentage=60",
            "-XX:ZUncommitDelay=60",
            "-XX:MaxMetaspaceSize=256m",
        )
        IosApp, IosExtension -> emptyList()
    }

    fun javaToolOptions(): String = jvmArgs().joinToString(" ")

    fun heapArgs(): List<String> = jvmArgs().filter {
        it.startsWith("-Xmx") || it.startsWith("-Xms") || it.startsWith("-XX:SoftMaxHeapSize=")
    }

    fun kotlinNativeBinaryOptions(): Map<String, String> = when (this) {
        IosApp -> mapOf(
            "gc" to "cms",
            "gcSchedulerType" to "adaptive",
            "appStateTracking" to "enabled",
        )
        IosExtension -> mapOf(
            "gc" to "cms",
            "gcSchedulerType" to "aggressive",
            "pagedAllocator" to "false",
            "appStateTracking" to "enabled",
        )
        InteractiveDesktop, KernelHost, ServerThroughput, ServerLowLatency -> emptyMap()
    }
}
