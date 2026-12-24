package dev.shibasis.dependeasy.server

import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.model.jvm.RuntimeMemoryProfile
import dev.shibasis.dependeasy.toolchain.ToolchainVersions
import org.gradle.api.Project
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.tasks.Jar
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.springframework.boot.buildpack.platform.build.PullPolicy
import org.springframework.boot.gradle.tasks.bundling.BootBuildImage

internal fun Project.springDefaults() {
    listOf("implementation", "annotationProcessor", "testImplementation", "testRuntimeOnly", "developmentOnly").forEach {
        dependencies.add(it, dependencies.platform(Versions.Server.SpringBootBom))
    }
    listOf(Versions.Kotlin.SerializationCore, Versions.Kotlin.SerializationJson, Versions.Kotlin.SerializationProtobuf,
        Versions.Kotlin.SerializationCoreJvm, Versions.Kotlin.SerializationJsonJvm, Versions.Kotlin.SerializationProtobufJvm
    ).forEach { library ->
        dependencies.constraints.add("implementation", library) {
            version { strictly(Versions.Serialization) }
        }
    }
    configurations.named("compileOnly") { extendsFrom(configurations.getByName("annotationProcessor")) }
    configurations.configureEach { exclude(mapOf("group" to "org.jetbrains.compose.runtime")) }
    extensions.configure<KotlinJvmProjectExtension> { compilerOptions.freeCompilerArgs.add("-Xjsr305=strict") }
    tasks.withType<Jar>().configureEach { duplicatesStrategy = DuplicatesStrategy.EXCLUDE }
    tasks.withType<Test>().configureEach { useJUnitPlatform() }
}

internal fun Project.springImage(
    image: String,
    memory: RuntimeMemoryProfile = RuntimeMemoryProfile.ServerThroughput,
) =
    tasks.withType(BootBuildImage::class.java).configureEach {
        require(memory.isServerJvm) { "Spring image requires a server JVM memory profile, got $memory" }
        builder.set(ToolchainVersions.BuildpackBuilder)
        runImage.set(ToolchainVersions.BuildpackRunImage)
        pullPolicy.set(PullPolicy.IF_NOT_PRESENT)
        imagePlatform.set("linux/amd64")
        environment.set(mapOf("BP_NATIVE_IMAGE" to "false", "BP_JVM_VERSION" to Versions.SDK.Java.asString,
            "BP_JVM_TYPE" to "JRE", "JAVA_TOOL_OPTIONS" to memory.javaToolOptions()))
        imageName.set(image)
        publish.set(false)
    }
