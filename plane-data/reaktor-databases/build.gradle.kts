import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonSerialization
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.Targets

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.databases", targets = Targets.All) {
    dependencies {
        common {
            implementation(Reaktor.Core)
            commonSerialization(protobuf = false)
        }
        jvmTest {
            implementation(Reaktor.Io)
            implementation(Versions.Data.H2)
        }
    }
    val verifyDatabasesBoundary by boundary(
        groupPrefixes = listOf("androidx.compose", "org.jetbrains.compose", "org.jetbrains.skiko", "ai.bestbuds"),
        modules = listOf("kernel", "engine", "app", "design", "reaktor-ui", "reaktor-graph"),
        reason = "Databases has frontend or product dependencies",
        description = "Keeps database contracts and query results independent of GUI and closed product modules.",
    )
}
