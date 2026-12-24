import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonCoroutines
import dev.shibasis.dependeasy.common.commonSerialization
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.model.testing.Suite
import dev.shibasis.dependeasy.model.testing.TestEnvironment

plugins { id("dev.shibasis.dependeasy.compose-library") }

library(namespace = "dev.shibasis.reaktor.exemplar", targets = Targets.All) {
    dependencies {
        common {
            api(Reaktor.Core, Reaktor.State, Reaktor.GraphRuntime, Reaktor.Actor, Reaktor.Service, Reaktor.Db)
            api(Reaktor.Gate)
            api(Reaktor.Surface, Reaktor.SurfaceCompose)
            implementation(Reaktor.Telemetry)
            commonCoroutines()
            commonSerialization(protobuf = false)
        }
        commonTest {
            implementation(Versions.Kotlin.CoroutinesTest)
        }
    }
    val unit by tests(Suite.Jvm)
    val node by tests(Suite.JavaScript, environment = TestEnvironment(caseTimeoutMillis = 120_000))
}
