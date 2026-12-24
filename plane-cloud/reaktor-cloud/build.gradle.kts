import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonCoroutines
import dev.shibasis.dependeasy.common.commonSerialization
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.configuration.FrameworkOptions
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.model.jvm.ProgramEnvironment
import dev.shibasis.dependeasy.model.jvm.ProgramFallback
import dev.shibasis.dependeasy.model.jvm.ProgramInput

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.cloud", targets = Targets.All) {
    val generateBindings by bindings()
    dependencies {
        common {
            api(Reaktor.Core, Reaktor.Service, Reaktor.Databases, Reaktor.AuthCore, Reaktor.Gate)
            commonCoroutines()
            commonSerialization(protobuf = false)
        }
        jvm {
            api(Versions.Tooling.DependeasyModel)
            implementation(Reaktor.Cloudflare)
            implementation(Versions.Kotlin.SerializationJson)
            implementation(Versions.Tooling.SnakeYaml)
            implementation(Versions.Tooling.KubernetesClient) { exclude(group = "software.amazon.awssdk") }
            implementation(Versions.Google.Auth)
            implementation(Versions.Data.Postgres)
            implementation(Versions.Data.Neo4j)
        }
        web { api(Versions.Kotlin.KarakumRuntime) }
        jvmTest {
            implementation(Versions.Data.H2)
            implementation(Versions.Data.MockWebServer)
        }
    }
    val verifyWrangler by program(
        environment = ProgramEnvironment(inputs = listOf(ProgramInput(FrameworkOptions.WranglerDirectory, whenBlank = ProgramFallback.BuildRoot))),
        sources = FileSet(listOf("src/jvmMain/kotlin/dev/shibasis/reaktor/cloud/wrangler/WranglerVerify.kt")))
}
