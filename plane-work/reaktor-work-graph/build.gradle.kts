import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonCoroutines
import dev.shibasis.dependeasy.common.commonSerialization
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.model.testing.Suite
import dev.shibasis.dependeasy.model.testing.TestEnvironment
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.work.graph", targets = Targets.All) {
    dependencies {
        common {
            api(Reaktor.GraphRuntime, Reaktor.Db, Reaktor.V3, Reaktor.State)
            implementation(Reaktor.Core)
            commonCoroutines()
            commonSerialization(protobuf = false)
        }
        commonTest { implementation(Versions.Kotlin.CoroutinesTest) }
        jvm {
            api(Reaktor.Gate, Reaktor.Service)
            implementation(Reaktor.Work)
        }
    }
    val unit by tests(Suite.Jvm)
    val node by tests(Suite.JavaScript, environment = TestEnvironment(caseTimeoutMillis = 180_000))
}

val engineFixtures = project(":reaktor-v3").layout.projectDirectory.dir("src/commonTest/fixtures")
extensions.configure<KotlinMultiplatformExtension> {
    sourceSets.named("commonTest") { kotlin.srcDir(engineFixtures) }
}
