package dev.shibasis.dependeasy.module

import com.android.build.api.dsl.LibraryExtension
import dev.shibasis.dependeasy.android.AndroidConfiguration
import dev.shibasis.dependeasy.android.defaults
import dev.shibasis.dependeasy.android.droid
import dev.shibasis.dependeasy.common.CommonConfiguration
import dev.shibasis.dependeasy.common.KotlinDependencies
import dev.shibasis.dependeasy.common.common
import dev.shibasis.dependeasy.darwin.DarwinConfigure
import dev.shibasis.dependeasy.darwin.appleFramework
import dev.shibasis.dependeasy.darwin.appleSwiftExport
import dev.shibasis.dependeasy.darwin.darwin
import dev.shibasis.dependeasy.model.SwiftExportSpec
import dev.shibasis.dependeasy.model.jvm.RuntimeMemoryProfile
import dev.shibasis.dependeasy.native.NativeTargetConfiguration
import dev.shibasis.dependeasy.native.androidNative
import dev.shibasis.dependeasy.native.linux
import dev.shibasis.dependeasy.native.macos
import dev.shibasis.dependeasy.native.tvos
import dev.shibasis.dependeasy.native.watchos
import dev.shibasis.dependeasy.native.windows
import dev.shibasis.dependeasy.server.ServerConfiguration
import dev.shibasis.dependeasy.server.server
import dev.shibasis.dependeasy.wasm.WasmJsConfiguration
import dev.shibasis.dependeasy.wasm.WasmWasiConfiguration
import dev.shibasis.dependeasy.wasm.wasmJsTarget
import dev.shibasis.dependeasy.wasm.wasmWasiTarget
import dev.shibasis.dependeasy.web.WebConfiguration
import dev.shibasis.dependeasy.web.web
import org.gradle.api.Project
import org.gradle.api.plugins.ExtensionAware
import org.gradle.kotlin.dsl.getByType
import org.jetbrains.compose.ComposePlugin
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

class MultiplatformModule internal constructor(project: Project, namespace: String) {
    private val kotlin = project.extensions.getByType<KotlinMultiplatformExtension>()

    val compose: ComposePlugin.Dependencies
        get() = (kotlin as ExtensionAware).extensions.getByType(ComposePlugin.Dependencies::class.java)

    init {
        project.extensions.findByType(LibraryExtension::class.java)?.defaults(namespace)
    }

    fun common(configure: CommonConfiguration.() -> Unit = {}) = kotlin.common(configure)
    fun web(configure: WebConfiguration.() -> Unit = {}) = kotlin.web(configure)
    fun wasmJs(configure: WasmJsConfiguration.() -> Unit = {}) = kotlin.wasmJsTarget(configure)
    fun wasmWasi(configure: WasmWasiConfiguration.() -> Unit = {}) = kotlin.wasmWasiTarget(configure)
    fun android(configure: AndroidConfiguration.() -> Unit = {}) = kotlin.droid(configure)
    fun apple(configure: DarwinConfigure.() -> Unit = {}) = kotlin.darwin(configure)
    fun macos(configure: NativeTargetConfiguration.() -> Unit = {}) = kotlin.macos(configure)
    fun watchos(configure: NativeTargetConfiguration.() -> Unit = {}) = kotlin.watchos(configure)
    fun tvos(configure: NativeTargetConfiguration.() -> Unit = {}) = kotlin.tvos(configure)
    fun linux(configure: NativeTargetConfiguration.() -> Unit = {}) = kotlin.linux(configure)
    fun windows(configure: NativeTargetConfiguration.() -> Unit = {}) = kotlin.windows(configure)
    fun androidNative(configure: NativeTargetConfiguration.() -> Unit = {}) = kotlin.androidNative(configure)
    fun jvm(configure: ServerConfiguration.() -> Unit = {}) = kotlin.server(configure)

    fun sourceSetDependencies(name: String, configure: KotlinDependencies.() -> Unit) {
        kotlin.sourceSets.matching { it.name == name }.configureEach {
            dependencies { configure(KotlinDependencies(this)) }
        }
    }

    fun applyDefaultHierarchy() {
        kotlin.applyDefaultHierarchyTemplate()
    }

    fun framework(
        name: String = "app",
        exports: List<Any> = emptyList(),
        transitiveExport: Boolean = false,
        memory: RuntimeMemoryProfile = RuntimeMemoryProfile.IosApp,
    ) = kotlin.appleFramework(name, exports, transitiveExport, memory)

    fun swiftExport(spec: SwiftExportSpec) = kotlin.appleSwiftExport(spec)

    fun kotlin(configure: KotlinMultiplatformExtension.() -> Unit) = kotlin.apply(configure)
}
