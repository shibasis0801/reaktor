import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonSerialization
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.model.testing.Suite

plugins {
    id("dev.shibasis.dependeasy.library")
}

library(namespace = "dev.shibasis.reaktor.pdf", targets = Targets.All) {
    val unit by tests(Suite.Jvm)

    dependencies {
        common {
            api(projects.reaktorCore)
            api(projects.reaktorState)
            commonSerialization(protobuf = false)
        }
        commonTest {
            implementation(Versions.Kotlin.CoroutinesTest)
        }
        web { npm("pdfjs-dist", "4.10.38") }
        jvm { implementation(Versions.Data.PdfBox) }
    }
}

tasks.withType<Test>().configureEach {
    include("**/*Test.class")
}
