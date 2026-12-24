import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonCoroutines
import dev.shibasis.dependeasy.common.commonSerialization
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.model.testing.Suite
import dev.shibasis.dependeasy.model.testing.TestEnvironment
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.v3", targets = Targets.All) {
    sources("src/jvmSharedMain/kotlin", targets = Targets.Android + Targets.Jvm)
    dependencies {
        common {
            commonCoroutines()
            api(Versions.Kotlin.ImmutableCollections)
            implementation(Versions.Data.Okio)
            commonSerialization(protobuf = false)
        }
        commonTest { implementation(Versions.Kotlin.CoroutinesTest) }
    }
    val unit by tests(Suite.Jvm)
    val node by tests(Suite.JavaScript, environment = TestEnvironment(caseTimeoutMillis = 180_000))
}

extensions.configure<KotlinMultiplatformExtension> {
    sourceSets {
        named("commonTest") { kotlin.srcDir("src/commonTest/fixtures") }
        matching { it.name in setOf("androidMain", "iosMain", "jsMain") }.configureEach {
            kotlin.srcDir("src/portableMain/kotlin")
        }
    }
    val tests = targets.getByName<KotlinJvmTarget>("jvm").compilations.getByName("test")
    tasks.register<JavaExec>("v3Parity") {
        dependsOn(tests.compileTaskProvider)
        classpath(tests.output.allOutputs, tests.runtimeDependencyFiles)
        mainClass.set("dev.shibasis.reaktor.work.graph.spine.V3ParityKt")
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        systemProperty("reaktor.v3.library", providers.gradleProperty("v3NativeLibrary").orElse("").get())
        args(providers.gradleProperty("v3ParityInput").orElse("").get(), providers.gradleProperty("v3ParityOutput").orElse("").get())
    }
}

tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val nativeLibrary = providers.gradleProperty("v3NativeLibrary").orElse(providers.environmentVariable("REAKTOR_V3_LIBRARY"))
    nativeLibrary.orNull?.takeIf(String::isNotBlank)?.let { path ->
        inputs.file(path)
        systemProperty("reaktor.v3.library", path)
    }
}

val proofRoot = layout.projectDirectory.dir("../../formal")
extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
    sourceSets.named("jvmTest") { kotlin.srcDir(proofRoot.dir("jvm")) }
}

tasks.withType<Test>().configureEach {
    inputs.file(proofRoot.file("vectors/reaktor-v3.json"))
    inputs.file(proofRoot.file("traces/reaktor-v3.jsonl"))
    systemProperty("formal.root", proofRoot.asFile.absolutePath)
    systemProperty("formal.output", layout.buildDirectory.dir("formal").get().asFile.absolutePath)
}
