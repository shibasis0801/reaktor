package dev.shibasis.dependeasy.native

import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.Configuration
import dev.shibasis.dependeasy.common.KotlinDependencies
import dev.shibasis.dependeasy.model.NativeExecutableSpec
import org.gradle.api.NamedDomainObjectContainer
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.DefaultCInteropSettings
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

/** Configuration for Kotlin/Native target families (macOS, watchOS, tvOS, Linux, Windows, Android Native). */
class NativeTargetConfiguration : Configuration<KotlinNativeTarget>() {
    internal var cinterops: NamedDomainObjectContainer<DefaultCInteropSettings>.() -> Unit = {}
        private set
    internal val executables = mutableListOf<NativeExecutableSpec>()

    fun cinterops(configure: NamedDomainObjectContainer<DefaultCInteropSettings>.() -> Unit = {}) {
        cinterops = configure
    }

    fun executable(spec: NativeExecutableSpec) {
        executables.add(spec)
    }
}

private fun KotlinMultiplatformExtension.configureNativeFamily(
    targets: List<KotlinNativeTarget>,
    mainSourceSet: String,
    testSourceSet: String,
    options: NativeTargetConfiguration,
    extraCompilerArgs: List<String> = emptyList(),
) {
    targets.forEach { target ->
        if (extraCompilerArgs.isNotEmpty()) {
            target.binaries.configureEach { freeCompilerArgs += extraCompilerArgs }
        }
        options.executables.forEach { spec ->
            target.binaries.executable {
                baseName = spec.baseName
                spec.entryPoint?.let { entryPoint = it }
            }
        }
        options.targetModifier(target)
        target.compilations.getByName("main").cinterops { options.cinterops(this) }
    }
    sourceSets.matching { it.name == mainSourceSet }.configureEach {
        options.sourceSetModifier(this)
        dependencies { options.dependencies(KotlinDependencies(this)) }
    }
    sourceSets.matching { it.name == testSourceSet }.configureEach {
        dependencies { options.testDependencies(KotlinDependencies(this)) }
    }
}

fun KotlinMultiplatformExtension.macos(configuration: NativeTargetConfiguration.() -> Unit = {}) {
    val options = NativeTargetConfiguration().apply(configuration)
    configureNativeFamily(
        targets = listOf(macosArm64()),
        mainSourceSet = "macosMain",
        testSourceSet = "macosTest",
        options = options,
        extraCompilerArgs = listOf("-Xoverride-konan-properties=minVersion.macos=${Versions.SDK.targetMacos}"),
    )
}

fun KotlinMultiplatformExtension.watchos(configuration: NativeTargetConfiguration.() -> Unit = {}) {
    val options = NativeTargetConfiguration().apply(configuration)
    configureNativeFamily(
        targets = listOf(watchosArm64(), watchosDeviceArm64(), watchosSimulatorArm64()),
        mainSourceSet = "watchosMain",
        testSourceSet = "watchosTest",
        options = options,
    )
}

fun KotlinMultiplatformExtension.tvos(configuration: NativeTargetConfiguration.() -> Unit = {}) {
    val options = NativeTargetConfiguration().apply(configuration)
    configureNativeFamily(
        targets = listOf(tvosArm64(), tvosSimulatorArm64()),
        mainSourceSet = "tvosMain",
        testSourceSet = "tvosTest",
        options = options,
    )
}

fun KotlinMultiplatformExtension.linux(configuration: NativeTargetConfiguration.() -> Unit = {}) {
    val options = NativeTargetConfiguration().apply(configuration)
    configureNativeFamily(
        targets = listOf(linuxX64(), linuxArm64()),
        mainSourceSet = "linuxMain",
        testSourceSet = "linuxTest",
        options = options,
    )
}

fun KotlinMultiplatformExtension.windows(configuration: NativeTargetConfiguration.() -> Unit = {}) {
    val options = NativeTargetConfiguration().apply(configuration)
    configureNativeFamily(
        targets = listOf(mingwX64()),
        mainSourceSet = "mingwMain",
        testSourceSet = "mingwTest",
        options = options,
    )
}

fun KotlinMultiplatformExtension.androidNative(configuration: NativeTargetConfiguration.() -> Unit = {}) {
    val options = NativeTargetConfiguration().apply(configuration)
    configureNativeFamily(
        targets = listOf(androidNativeArm64(), androidNativeX64(), androidNativeArm32(), androidNativeX86()),
        mainSourceSet = "androidNativeMain",
        testSourceSet = "androidNativeTest",
        options = options,
    )
}
