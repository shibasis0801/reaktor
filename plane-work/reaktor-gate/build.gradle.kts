import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonCoroutines
import dev.shibasis.dependeasy.common.commonSerialization
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.Targets
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.gate", targets = Targets.All) {
    dependencies {
        common {
            api(Reaktor.Service, Reaktor.State)
            commonCoroutines()
            commonSerialization(protobuf = false)
        }
        commonTest { implementation(Versions.Kotlin.CoroutinesTest) }
    }
    val verifyGateBoundary by boundary(
        groupPrefixes = listOf("androidx.compose", "org.jetbrains.compose", "org.jetbrains.skiko", "ai.bestbuds"),
        modules = listOf("kernel", "engine", "app", "design", "reaktor-ui", "reaktor-graph"),
        reason = "The gate has frontend or product dependencies",
        description = "Keeps operation descriptors, effects and the approval model independent of GUI and closed product modules.",
    )
}

extensions.configure<KotlinMultiplatformExtension> {
    sourceSets {
        listOf("androidMain", "iosMain", "jsMain").forEach { platform ->
            findByName(platform)?.kotlin?.srcDir("src/portableMain/kotlin")
        }
    }
    val tests = targets.getByName<KotlinJvmTarget>("jvm").compilations.getByName("test")
    tasks.register<JavaExec>("gateParity") {
        dependsOn(tests.compileTaskProvider)
        classpath(tests.output.allOutputs, tests.runtimeDependencyFiles)
        mainClass.set("dev.shibasis.reaktor.tooling.gate.GateParityKt")
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        systemProperty("reaktor.gate.library", providers.gradleProperty("gateNativeLibrary").orElse("").get())
        args(providers.gradleProperty("gateParityInput").orElse("").get(), providers.gradleProperty("gateParityOutput").orElse("").get())
    }
}

val proofRoot = layout.projectDirectory.dir("../../formal")
extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
    sourceSets.named("jvmTest") { kotlin.srcDir(proofRoot.dir("jvm")) }
}

tasks.withType<Test>().configureEach {
    inputs.file(proofRoot.file("vectors/reaktor-gate.json"))
    inputs.file(proofRoot.file("traces/reaktor-gate.jsonl"))
    systemProperty("formal.root", proofRoot.asFile.absolutePath)
    systemProperty("formal.output", layout.buildDirectory.dir("formal").get().asFile.absolutePath)
}
