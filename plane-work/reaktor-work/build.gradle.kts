import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.Targets
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.targets.jvm.KotlinJvmTarget

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.work", targets = Targets.Android + Targets.Apple + Targets.Web + Targets.Jvm) {
    val resources by webResources()
    dependencies {
        common {
            api(Reaktor.Core, Reaktor.GraphRuntime, Reaktor.Db, Reaktor.AuthCore)
            implementation(Reaktor.State)
            implementation(Versions.Data.Okio)
        }
        commonTest { implementation(Versions.Kotlin.CoroutinesTest) }
        android { api(Versions.Android.WorkManager) }
        androidInstrumentedTest { implementation(Versions.Android.TestRunner) }
        jvm { api(Versions.Server.Quartz) }
        jvmTest { implementation(Versions.Data.SqlDelightSQLite) }
    }
    val verifyWorkRuntimeBoundary by boundary(
        groupPrefixes = listOf("androidx.compose", "org.jetbrains.compose", "org.jetbrains.skiko", "ai.bestbuds"),
        groupFragments = listOf("meeseeks"),
        modules = listOf("reaktor-graph", "reaktor-ui", "engine", "kernel"),
        reason = "Work has vendor or frontend dependencies")
}

extensions.configure<KotlinMultiplatformExtension> {
    sourceSets.matching { it.name in setOf("androidMain", "iosMain", "jsMain") }.configureEach {
        kotlin.srcDir("src/portableMain/kotlin")
    }
    val tests = targets.getByName<KotlinJvmTarget>("jvm").compilations.getByName("test")
    tasks.register<JavaExec>("workParity") {
        dependsOn(tests.compileTaskProvider)
        classpath(tests.output.allOutputs, tests.runtimeDependencyFiles)
        mainClass.set("dev.shibasis.reaktor.work.spine.WorkParityKt")
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        systemProperty("reaktor.work.library", providers.gradleProperty("workNativeLibrary").orElse("").get())
        args(providers.gradleProperty("workParityInput").orElse("").get(), providers.gradleProperty("workParityOutput").orElse("").get())
    }
}

tasks.withType<Test>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val nativeLibrary = providers.gradleProperty("workNativeLibrary")
        .orElse(providers.environmentVariable("REAKTOR_WORK_LIBRARY"))
    nativeLibrary.orNull?.takeIf(String::isNotBlank)?.let { path ->
        inputs.file(path)
        systemProperty("reaktor.work.library", path)
    }
    providers.gradleProperty("reaktorWorkTestJdbcUrl").orNull?.let { environment("REAKTOR_WORK_TEST_JDBC_URL", it) }
}

val proofRoot = layout.projectDirectory.dir("../../formal")
extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
    sourceSets.named("jvmTest") { kotlin.srcDir(proofRoot.dir("jvm")) }
}

tasks.withType<Test>().configureEach {
    inputs.file(proofRoot.file("vectors/reaktor-work.json"))
    inputs.file(proofRoot.file("traces/reaktor-work.jsonl"))
    systemProperty("formal.root", proofRoot.asFile.absolutePath)
    systemProperty("formal.output", layout.buildDirectory.dir("formal").get().asFile.absolutePath)
}
