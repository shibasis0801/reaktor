package dev.shibasis.dependeasy.native

import dev.shibasis.dependeasy.plugins.DependeasyExtension
import dev.shibasis.dependeasy.settings.nativeTools
import org.gradle.api.Project
import java.io.File

open class NativeLibrary internal constructor(
    private val project: Project,
) {
    var enabled: Boolean? = null
    var libraryName: String? = null
    private val libraries = linkedSetOf<NativeDependency>()
    private val nativeModules = linkedSetOf<dev.shibasis.dependeasy.model.ModuleHandle>()
    internal val localProjects = linkedSetOf<dev.shibasis.dependeasy.model.nativebuild.NativeContract.Project>()
    internal val localLinks = linkedSetOf<String>()
    internal val testExecutables = mutableListOf<dev.shibasis.dependeasy.model.nativebuild.NativeContract.Executable>()
    internal var cacheVendorProjects: Boolean = false
    internal val vendorExtraTargets = linkedSetOf<String>()
    internal val vendorExtraSources = linkedSetOf<String>()
    private var supportedPlatforms = NativePlatform.Defaults
    private var supportedAbis = NativeAbi.defaults
    internal val linkages = linkedMapOf<NativePlatform, NativeLinkage>()
    internal fun linkage(platform: dev.shibasis.dependeasy.tasks.CmakePlatform): String {
        val key = when (platform) {
            is dev.shibasis.dependeasy.tasks.CmakePlatform.Android -> NativePlatform.Android
            is dev.shibasis.dependeasy.tasks.CmakePlatform.Darwin -> NativePlatform.Darwin
            is dev.shibasis.dependeasy.tasks.CmakePlatform.Host -> NativePlatform.Host
            is dev.shibasis.dependeasy.tasks.CmakePlatform.Wasm -> NativePlatform.Wasm
        }
        return (linkages[key] ?: if (key == NativePlatform.Android) NativeLinkage.Shared else NativeLinkage.Static).name.uppercase()
    }

    fun dependencies(vararg dependencies: NativeDependency) {
        if (dependencies.any { it.source != null }) project.nativeTools.register(project)
        libraries.addAll(dependencies)
    }
    fun modules(vararg modules: dev.shibasis.dependeasy.model.ModuleHandle) { nativeModules.addAll(modules) }
    fun platforms(vararg platforms: NativePlatform) { supportedPlatforms = platforms.toSet() }
    fun abis(vararg abis: NativeAbi) { supportedAbis = abis.toList() }
    internal val resolvedDependencies get() = libraries.toList()
    internal val resolvedModules get() = nativeModules.toList()
    internal val resolvedAbis get() = supportedAbis.map { it.androidName }
    internal fun supports(platform: dev.shibasis.dependeasy.tasks.CmakePlatform) = when (platform) {
        is dev.shibasis.dependeasy.tasks.CmakePlatform.Android -> NativePlatform.Android in supportedPlatforms && platform.abi in resolvedAbis
        is dev.shibasis.dependeasy.tasks.CmakePlatform.Darwin -> NativePlatform.Darwin in supportedPlatforms
        is dev.shibasis.dependeasy.tasks.CmakePlatform.Host -> NativePlatform.Host in supportedPlatforms
        is dev.shibasis.dependeasy.tasks.CmakePlatform.Wasm -> NativePlatform.Wasm in supportedPlatforms
    }
    private val publicHeaders = mutableListOf<Any>()

    /** Public include roots are shared by CMake consumers and Kotlin cinterop. */
    fun includeDirs(vararg directories: Any) { publicHeaders.addAll(directories) }

    internal val resolvedIncludeDirs: List<String>
        get() = (publicHeaders.map(project::file) +
            libraries.flatMap { dependency -> dependency.source?.let { tool ->
                val directory = project.nativeTools.sourceTasks.getValue(tool).get().checkout.get().asFile
                dependency.includeRoots.map(directory::resolve)
            }.orEmpty() })
            .map { it.absolutePath }.distinct()

    internal val android = AndroidNativeConfiguration()
    internal val darwin = DarwinNativeConfiguration(project)

    internal val resolvedSourceDirectory: File
        get() = project.projectDir

    internal val resolvedCmakeLists: File
        get() = resolvedSourceDirectory.resolve("CMakeLists.txt")

    internal val resolvedLibraryName: String
        get() = libraryName
            ?: project.name
                .split('-', '_')
                .filter(String::isNotBlank)
                .joinToString("") { token ->
                    token.replaceFirstChar(Char::uppercaseChar)
                }

    internal val isEnabled: Boolean
        get() = enabled ?: (libraryName != null)

}

val Project.dependeasyExtensionOrNull: DependeasyExtension?
    get() = extensions.findByType(DependeasyExtension::class.java)

val Project.nativeConfigurationOrNull: NativeLibrary?
    get() = dependeasyExtensionOrNull?.native

fun Project.nativeBuildDirectory(variant: String): File =
    layout.buildDirectory.dir("dependeasy/native/$variant").get().asFile
