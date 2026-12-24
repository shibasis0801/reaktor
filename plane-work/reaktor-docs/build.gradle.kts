import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.model.testing.Suite
import dev.shibasis.dependeasy.model.testing.TestEnvironment

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.docs", targets = Targets.All) {
    dependencies {
        common {
            api(Versions.Kotlin.SerializationJson)
        }
    }
    web(module = "reaktor-docs")
    val unit by tests(Suite.Jvm)
    val node by tests(Suite.JavaScript, environment = TestEnvironment(caseTimeoutMillis = 120_000))
}
