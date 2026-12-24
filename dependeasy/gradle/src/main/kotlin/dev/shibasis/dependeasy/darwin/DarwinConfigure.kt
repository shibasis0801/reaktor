package dev.shibasis.dependeasy.darwin

import dev.shibasis.dependeasy.common.KotlinDependencies
import dev.shibasis.dependeasy.common.Configuration
import dev.shibasis.dependeasy.configuration.option
import dev.shibasis.dependeasy.model.Apple
import dev.shibasis.dependeasy.model.BuildOption
import dev.shibasis.dependeasy.native.nativeConfigurationOrNull
import dev.shibasis.dependeasy.native.nativeProjectDependencies
import dev.shibasis.dependeasy.tasks.darwinCmake
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.Project
import org.gradle.kotlin.dsl.invoke
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.DefaultCInteropSettings
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.TestExecutable

internal fun Project.activeAppleTargets(): List<Apple> {
    val requested = option(BuildOption.string("dependeasy.apple.targets", "all")).get().trim()
    if (requested.isEmpty() || requested.equals("all", ignoreCase = true)) return Apple.entries
    val selected = requested.split(',').map { it.trim().lowercase() }.filter(String::isNotEmpty).map { token ->
        when (token) {
            "device", "iphoneos", "iosarm64" -> Apple.IosArm64
            "simulator", "iphonesimulator", "iossimulatorarm64" -> Apple.IosSimulatorArm64
            else -> error("Unsupported dependeasy.apple.targets value: $token (use all, device, or simulator)")
        }
    }.toSet()
    return Apple.entries.filter { it in selected }
}

class DarwinConfigure : Configuration<KotlinNativeTarget>() {
    internal var cinterops: NamedDomainObjectContainer<DefaultCInteropSettings>.() -> Unit = {}
        private set

    fun cinterops(configure: NamedDomainObjectContainer<DefaultCInteropSettings>.() -> Unit = {}) {
        cinterops = configure
    }
}

fun KotlinMultiplatformExtension.darwin(configuration: DarwinConfigure.() -> Unit = {}) {
    val options = DarwinConfigure().apply(configuration)
    val native = project.nativeConfigurationOrNull
    val dependencies = native?.takeIf { it.isEnabled }?.let { project.nativeProjectDependencies() }.orEmpty()
    val activeSdks = project.activeAppleTargets().map { if (it == Apple.IosArm64) "iphoneos" else "iphonesimulator" }.toSet()
    val builds = listOf("iphoneos", "iphonesimulator").associateWith(project::darwinCmake)
    val activeBuilds = builds.filterKeys { it in activeSdks }.values.filterNotNull()
    if (activeBuilds.isNotEmpty() && builds.values.all { it != null }) {
        project.tasks.named(org.gradle.language.base.plugins.LifecycleBasePlugin.BUILD_TASK_NAME) { dependsOn(activeBuilds) }
    }

    listOf(iosSimulatorArm64(), iosArm64()).forEach { target ->
        val sdk = if (target.name.lowercase().contains("simulator")) "iphonesimulator" else "iphoneos"
        val build = builds[sdk]
        build?.let { target.compilations.getByName("main").compileTaskProvider.configure { dependsOn(it) } }
        native?.takeIf { it.isEnabled && it.darwin.isConfigured }?.let {
            project.registerDarwinInterop(target, sdk, it, dependencies, build)
        }
        target.binaries.configureEach { freeCompilerArgs += "-Xoverride-konan-properties=minVersion.ios=${dev.shibasis.dependeasy.Versions.SDK.targetDarwin}" }
        target.binaries.withType(TestExecutable::class.java).configureEach { linkerOpts("-lsqlite3") }
        options.targetModifier(target)
        target.compilations.getByName("main").cinterops { options.cinterops(this) }
    }

    sourceSets.matching { it.name == "iosTest" }.configureEach {
        dependencies { options.testDependencies(KotlinDependencies(this)) }
    }
    sourceSets.matching { it.name == "iosMain" }.configureEach {
        options.sourceSetModifier(this)
        dependencies { options.dependencies(KotlinDependencies(this)) }
    }
}
