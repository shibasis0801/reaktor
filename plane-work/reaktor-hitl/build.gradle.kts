import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonCoroutines
import dev.shibasis.dependeasy.common.commonSerialization
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.model.testing.Suite

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.hitl", targets = Targets.All) {
    dependencies {
        common {
            api(Reaktor.Core, Reaktor.State, Reaktor.Service, Reaktor.Db, Reaktor.AuthCore)
            commonCoroutines()
            commonSerialization(protobuf = false)
        }
        commonTest { implementation(Versions.Kotlin.CoroutinesTest) }
        jvmTest { implementation(Versions.Data.SqlDelightSQLite) }
    }
    val unit by tests(Suite.Jvm)
    val verifyBoundary by boundary(
        groupPrefixes = listOf("androidx.compose", "org.jetbrains.compose", "org.jetbrains.skiko", "ai.bestbuds"),
        modules = listOf("kernel", "engine", "app", "design", "reaktor-ui", "reaktor-graph"),
        reason = "Human-in-the-loop runtime must not depend on GUI or private product modules",
        description = "Keeps challenge lifecycles, OTP relay, and approval doors reusable across servers, desktop, and mobile.",
    )
}
