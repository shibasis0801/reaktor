import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.model.testing.Suite
import dev.shibasis.dependeasy.native.NativeAbi
import dev.shibasis.dependeasy.native.NativePlatform

plugins {
    id("dev.shibasis.dependeasy.library")
    id("com.google.devtools.ksp")
}

library(namespace = "dev.shibasis.reaktor.struct", targets = Targets.All, jvmNullChecks = false) {
    val unit by tests(Suite.Jvm)
    val androidUnit by tests(Suite.AndroidUnit)
    val node by tests(Suite.JavaScript)

    native(
        name = "ReaktorStruct",
        platforms = setOf(NativePlatform.Android, NativePlatform.Darwin, NativePlatform.Host),
        abis = listOf(NativeAbi.X86, NativeAbi.Arm64, NativeAbi.X86_64),
    ) {
        includeDirs("src/commonMain/cpp/include")
    }
    appleInterop(
        packageName = "dev.shibasis.reaktor.struct.native",
        headers = listOf("src/commonMain/cpp/include/reaktor_struct/reaktor_struct.h"),
    )

    dependencies {
        common {
            api(project(":reaktor-rffi"))
            implementation(Versions.Kotlin.SerializationCore)
        }
        jvmTest {
            implementation(Reaktor.Ffi)
        }
        compilerPlugins(Reaktor.CompilerPlugin)
    }
}

dependencies {
    add("kspJvmTest", project(":reaktor-ksp"))
}

val proofRoot = layout.projectDirectory.dir("../../formal")
extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
    sourceSets.named("jvmTest") { kotlin.srcDir(proofRoot.dir("jvm")) }
}

tasks.withType<Test>().configureEach {
    inputs.file(proofRoot.file("vectors/reaktor-struct.json"))
    inputs.file(proofRoot.file("traces/reaktor-struct.jsonl"))
    systemProperty("formal.root", proofRoot.asFile.absolutePath)
    systemProperty("formal.output", layout.buildDirectory.dir("formal").get().asFile.absolutePath)
}
