package dev.shibasis.dependeasy.darwin

import dev.shibasis.dependeasy.model.ModuleHandle
import dev.shibasis.dependeasy.model.SwiftExportSpec
import dev.shibasis.dependeasy.model.jvm.RuntimeMemoryProfile
import org.gradle.api.Project
import org.gradle.api.file.FileCollection
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.Framework
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework
import org.jetbrains.kotlin.konan.target.Family
import org.jetbrains.kotlin.konan.target.KonanTarget

/** Configures Kotlin Swift Export for Apple targets without Obj-C header indirection. */
fun KotlinMultiplatformExtension.appleSwiftExport(spec: SwiftExportSpec) {
    swiftExport {
        moduleName.set(spec.moduleName)
        spec.flattenPackage?.let { flattenPackage.set(it) }
        spec.exports.forEach { exported: ModuleHandle ->
            export(exported.coordinate)
        }
    }
}

/** Only an app or deliberate umbrella produces frameworks. Ordinary libraries produce klibs. */
fun KotlinMultiplatformExtension.appleFramework(
    name: String = "app",
    exports: List<Any> = emptyList(),
    transitiveExport: Boolean = false,
    memory: RuntimeMemoryProfile = RuntimeMemoryProfile.IosApp,
) {
    require(memory.isAppleNative) { "Apple framework requires an Apple native memory profile, got $memory" }
    val flags = listOf("-lsqlite3", "-lc++", "-framework", "CoreLocation")
    project.extensions.add("dependeasyAppleFramework", AppleFrameworkDeclaration(name, exports, flags))
    val xcframework = project.XCFramework(name)
    val frameworkName = name
    val release = project.tasks.withType(org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFrameworkTask::class.java).matching {
        it.buildType == org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE && it.baseName.get() == frameworkName
    }
    val files = project.files(release.map { it.outputs.files }).builtBy(release)
    project.tasks.withType(dev.shibasis.dependeasy.tasks.ArtifactSizeReport::class.java).configureEach {
        dependsOn(release)
        artifacts.from(files.asFileTree.matching { include("**/$frameworkName.framework/$frameworkName") })
    }
    project.tasks.configureEach {
        if (isComposeIosResourceSync(this.name)) doNotTrackState("It writes into the Xcode app bundle, which Xcode and other builds change outside Gradle")
    }
    targets.withType(KotlinNativeTarget::class.java).configureEach {
        if (konanTarget.family == Family.IOS) binaries.framework {
            baseName = name
            isStatic = (buildType == org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE)
            if (buildType == org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType.RELEASE) {
                freeCompilerArgs += "-Xbackend-threads=4"
            }
            this.transitiveExport = transitiveExport
            exports.forEach { export(if (it is dev.shibasis.dependeasy.model.ModuleHandle) it.coordinate else it) }
            linkerOpts(flags)
            binaryOption("bundleId", "${project.group}.${project.name}".replace('-', '.'))
            memory.kotlinNativeBinaryOptions().forEach { (key, value) -> binaryOption(key, value) }
            xcframework.add(this)
        }
    }
}

internal fun isComposeIosResourceSync(task: String) = task.startsWith("sync") && task.endsWith("ComposeResourcesForIos")

/** The directories Compose's iOS resource sync copies into a device app: the framework compilation's resources, as Compose collects them. */
internal fun Project.appleDeviceComposeResources(): List<FileCollection> =
    if (tasks.names.none(::isComposeIosResourceSync)) emptyList()
    else extensions.getByType(KotlinMultiplatformExtension::class.java).targets.withType(KotlinNativeTarget::class.java)
        .filter { it.konanTarget == KonanTarget.IOS_ARM64 }
        .flatMap { target -> target.binaries.withType(Framework::class.java).map { it.compilation }.distinct() }
        .flatMap { compilation -> compilation.allKotlinSourceSets.map { it.resources.sourceDirectories } }
