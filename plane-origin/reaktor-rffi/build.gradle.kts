import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.model.testing.Suite

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.rffi", targets = Targets.All) {
    dependencies {
        common {
            api(project(":reaktor-state"))
        }
    }
    val unit by tests(Suite.Jvm)
}

val proofRoot = layout.projectDirectory.dir("../../formal")
extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
    sourceSets.named("jvmTest") { kotlin.srcDir(proofRoot.dir("jvm")) }
}

tasks.withType<Test>().configureEach {
    inputs.file(proofRoot.file("vectors/reaktor-rffi.json"))
    inputs.file(proofRoot.file("traces/reaktor-rffi.jsonl"))
    systemProperty("formal.root", proofRoot.asFile.absolutePath)
    systemProperty("formal.output", layout.buildDirectory.dir("formal").get().asFile.absolutePath)
}
