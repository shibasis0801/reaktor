import dev.shibasis.dependeasy.common.commonCoroutines
import dev.shibasis.dependeasy.common.commonSerialization
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.Targets
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.auth.core", targets = Targets.Web + Targets.Android + Targets.Apple + Targets.Jvm, bytecode = 21) {
    dependencies { common { implementation(Reaktor.Core); commonCoroutines(); commonSerialization(protobuf = false) } }
    val verifyAuthCoreBoundary by boundary(
        groupPrefixes = listOf("androidx.compose", "org.jetbrains.compose", "org.jetbrains.skiko", "org.springframework"),
        modules = listOf("reaktor-graph", "reaktor-graph-runtime", "reaktor-db", "reaktor-ui", "kernel", "engine"),
        reason = "Auth core must remain independent of UI, graph, database and server hosting")
}

extensions.configure<KotlinMultiplatformExtension> {
    sourceSets.matching { it.name in setOf("androidMain", "iosMain", "jsMain") }.configureEach {
        kotlin.srcDir("src/portableMain/kotlin")
    }
    val tests = targets.getByName<KotlinJvmTarget>("jvm").compilations.getByName("test")
    tasks.register<JavaExec>("authParity") {
        dependsOn(tests.compileTaskProvider)
        classpath(tests.output.allOutputs, tests.runtimeDependencyFiles)
        mainClass.set("dev.shibasis.reaktor.auth.AuthParityKt")
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        systemProperty("reaktor.auth.library", providers.gradleProperty("authNativeLibrary").orElse("").get())
        args(providers.gradleProperty("authParityInput").orElse("").get(), providers.gradleProperty("authParityOutput").orElse("").get())
    }
}

tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val nativePath = providers.gradleProperty("authNativeLibrary")
        .orElse(providers.environmentVariable("REAKTOR_AUTH_LIBRARY"))
    nativePath.orNull?.let { path ->
        inputs.file(path)
        systemProperty("reaktor.auth.library", path)
    }
}
