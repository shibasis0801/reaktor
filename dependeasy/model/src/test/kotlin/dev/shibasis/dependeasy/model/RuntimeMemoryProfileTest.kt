package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.deploy.ServerImageSpec
import dev.shibasis.dependeasy.model.jvm.RuntimeMemoryProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RuntimeMemoryProfileTest {
    @Test
    fun desktopAndKernelProfilesProduceExpectedZgcArgs() {
        assertEquals(
            listOf("-XX:+UseZGC", "-XX:SoftMaxHeapSize=1g", "-XX:ZUncommitDelay=60"),
            RuntimeMemoryProfile.InteractiveDesktop.jvmArgs(),
        )
        assertEquals(
            listOf("-XX:+UseZGC", "-Xmx12g", "-XX:SoftMaxHeapSize=3g", "-XX:ZUncommitDelay=60"),
            RuntimeMemoryProfile.KernelHost.jvmArgs(),
        )
        assertEquals(
            listOf("-Xmx12g", "-XX:SoftMaxHeapSize=3g"),
            RuntimeMemoryProfile.KernelHost.heapArgs(),
        )
    }

    @Test
    fun serverProfilesReserveOffHeapHeadroom() {
        val throughput = RuntimeMemoryProfile.ServerThroughput.javaToolOptions()
        assertTrue("-XX:+UseG1GC" in throughput)
        assertTrue("-XX:MaxRAMPercentage=65" in throughput)
        assertTrue("-XX:+ExitOnOutOfMemoryError" in throughput)

        val lowLatency = RuntimeMemoryProfile.ServerLowLatency.javaToolOptions()
        assertTrue("-XX:+UseZGC" in lowLatency)
        assertTrue("-XX:MaxRAMPercentage=60" in lowLatency)
        assertTrue("-XX:ZUncommitDelay=60" in lowLatency)
    }

    @Test
    fun appleNativeProfilesSelectConservativeExtensionOptions() {
        assertEquals(
            mapOf("gc" to "cms", "gcSchedulerType" to "adaptive", "appStateTracking" to "enabled"),
            RuntimeMemoryProfile.IosApp.kotlinNativeBinaryOptions(),
        )
        assertEquals(
            mapOf(
                "gc" to "cms",
                "gcSchedulerType" to "aggressive",
                "pagedAllocator" to "false",
                "appStateTracking" to "enabled",
            ),
            RuntimeMemoryProfile.IosExtension.kotlinNativeBinaryOptions(),
        )
    }

    @Test
    fun specsRejectMismatchedProfileFamilies() {
        assertFailsWith<IllegalArgumentException> {
            DesktopRuntime(memory = RuntimeMemoryProfile.IosApp)
        }
        assertFailsWith<IllegalArgumentException> {
            ServerImageSpec(
                jar = "app.jar",
                repository = "example/app",
                dockerHost = "unix:///var/run/docker.sock",
                javaVersion = 25,
                builder = "paketobuildpacks/builder@sha256:${"0".repeat(64)}",
                runImage = "paketobuildpacks/run@sha256:${"1".repeat(64)}",
                tool = ToolRef("buildpack", "1.0"),
                memory = RuntimeMemoryProfile.InteractiveDesktop,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            LibrarySpec(
                namespace = "example.lib",
                targets = Targets.Apple,
                bytecode = 25,
                appleFrameworkMemory = RuntimeMemoryProfile.ServerThroughput,
            )
        }
    }
}
