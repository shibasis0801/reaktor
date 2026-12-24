import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonCoroutines
import dev.shibasis.dependeasy.common.commonSerialization
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.Targets

plugins { id("dev.shibasis.dependeasy.multiplatform-library") }

library(namespace = "dev.shibasis.reaktor.devices", targets = Targets.Jvm) {
    dependencies {
        jvm {
            api(Reaktor.GraphRuntime, Reaktor.Idb)
            implementation(Reaktor.Core, Reaktor.State)
            implementation(Versions.Tooling.Adb)
            commonCoroutines()
            commonSerialization(protobuf = false)
        }
        jvmTest { implementation(Reaktor.Io); implementation(Versions.Data.MockWebServer) }
    }
    val verifyDevicesBoundary by boundary(
        groupPrefixes = listOf("androidx.compose", "org.jetbrains.compose", "org.jetbrains.skiko", "ai.bestbuds"),
        modules = listOf("kernel", "engine", "app", "design", "reaktor-ui", "reaktor-graph"),
        reason = "Devices has frontend or product dependencies",
        description = "Keeps device contracts and backends independent of GUI and closed product modules.",
    )
}
