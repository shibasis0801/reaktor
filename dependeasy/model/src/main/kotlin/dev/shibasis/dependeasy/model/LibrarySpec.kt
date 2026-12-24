package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.jvm.RuntimeMemoryProfile
import kotlinx.serialization.Serializable

@Serializable
@JvmInline
value class ProcessorOption(val name: String) {
    init { require(name.isNotBlank() && '=' !in name) { "A processor option needs its wire name" } }
}

@Serializable
enum class LibraryTarget {
    Android,
    Apple,
    Web,
    Jvm,
    WasmJs,
    WasmWasi,
    Macos,
    Watchos,
    Tvos,
    Linux,
    Windows,
    AndroidNative,
}

object Targets {
    val Android = setOf(LibraryTarget.Android)
    val Apple = setOf(LibraryTarget.Apple)
    val Web = setOf(LibraryTarget.Web)
    val Jvm = setOf(LibraryTarget.Jvm)
    val WasmJs = setOf(LibraryTarget.WasmJs)
    val WasmWasi = setOf(LibraryTarget.WasmWasi)
    val Wasm = WasmJs + WasmWasi
    val Macos = setOf(LibraryTarget.Macos)
    val Watchos = setOf(LibraryTarget.Watchos)
    val Tvos = setOf(LibraryTarget.Tvos)
    val AllApple = Apple + Macos + Watchos + Tvos
    val Linux = setOf(LibraryTarget.Linux)
    val Windows = setOf(LibraryTarget.Windows)
    val AndroidNative = setOf(LibraryTarget.AndroidNative)
    val DesktopNative = Macos + Linux + Windows
    val ServerNative = Macos + Linux
    val Native = AllApple + Linux + Windows + AndroidNative
    /** Default mobile/web/JVM target set preserved for existing multiplatform libraries. */
    val All = Android + Apple + Web + Jvm
    /** Every supported Kotlin Multiplatform target (JVM, Android, Apple, Desktop/Mobile Native, JS, Wasm). */
    val Universal = LibraryTarget.entries.toSet()
    /** Every supported target except Android (for pure `multiplatform-library` modules without AGP). */
    val UniversalNonAndroid = Universal - Android
}

@Serializable
data class NativeExecutableSpec(
    val baseName: String,
    val entryPoint: String? = null,
    val targets: Set<LibraryTarget> = Targets.ServerNative,
) {
    init {
        require(baseName.isNotBlank()) { "A native executable needs its binary name" }
        require(entryPoint == null || entryPoint.isNotBlank()) { "A native executable entry point cannot be blank" }
        require(targets.isNotEmpty() && targets.all { it in Targets.Native }) {
            "A native executable requires native targets"
        }
    }
}

@Serializable
data class SwiftExportSpec(
    val moduleName: String,
    val flattenPackage: String? = null,
    val exports: List<ModuleHandle> = emptyList(),
) {
    init {
        require(moduleName.isNotBlank()) { "Swift Export needs its module name" }
        require(flattenPackage == null || flattenPackage.isNotBlank()) { "Swift Export flattenPackage cannot be blank" }
    }
}

@Serializable
data class Compose(val stability: String? = null, val resources: String? = null, val reports: Boolean = false) {
    init {
        require(stability == null || stability.isNotBlank()) { "Compose stability needs its authored input path" }
        require(resources == null || resources.isNotBlank()) { "Compose resources need their package name" }
    }
}

@Serializable
data class LibrarySpec(
    val namespace: String,
    val targets: Set<LibraryTarget>,
    val bytecode: Int,
    val webModule: String? = null,
    val webPerFile: Boolean = false,
    val wasmJsModule: String? = null,
    val wasmJsBrowser: Boolean = false,
    val wasmJsNodejs: Boolean = true,
    val wasmWasiNodejs: Boolean = true,
    val wasmWasiWasmtime: Boolean = false,
    val ui: Compose? = null,
    val appleFrameworkExports: List<ModuleHandle>? = null,
    val appleFrameworkMemory: RuntimeMemoryProfile = RuntimeMemoryProfile.IosApp,
    val swiftExport: SwiftExportSpec? = null,
    val nativeExecutables: List<NativeExecutableSpec> = emptyList(),
    val sourceDirectories: Map<LibraryTarget, List<String>> = emptyMap(),
    val jvmNullChecks: Boolean = true,
) {
    init {
        require(namespace.isNotBlank()) { "A library needs its namespace" }
        require(targets.isNotEmpty()) { "A library needs at least one target" }
        require(sourceDirectories.keys.all { it in targets }) { "Sources need a declared library target" }
        require(sourceDirectories.values.flatten().all(String::isNotBlank)) { "Sources need their authored directory" }
        require(webModule == null || LibraryTarget.Web in targets) { "A web module needs the Web target" }
        require(webModule == null || webModule.isNotBlank()) { "A web module needs its package name" }
        require(!webPerFile || webModule != null) { "Per-file web output needs its web module" }
        require(wasmJsModule == null || LibraryTarget.WasmJs in targets) { "A WasmJS module needs the WasmJs target" }
        require(wasmJsModule == null || wasmJsModule.isNotBlank()) { "A WasmJS module needs its package name" }
        require(appleFrameworkExports == null || LibraryTarget.Apple in targets) { "An Apple framework needs the Apple target" }
        require(appleFrameworkMemory.isAppleNative) { "An Apple framework requires an Apple native memory profile, got $appleFrameworkMemory" }
        require(swiftExport == null || targets.any { it in Targets.AllApple }) { "Swift Export needs an Apple target" }
        require(nativeExecutables.all { executable -> executable.targets.all { it in targets } }) {
            "Native executables require their declared targets on the library"
        }
    }
}
