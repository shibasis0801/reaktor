package dev.shibasis.dependeasy.tasks

import dev.shibasis.dependeasy.handles.node
import dev.shibasis.dependeasy.handles.publishOutput
import dev.shibasis.dependeasy.model.Apple
import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.OutputKind
import dev.shibasis.dependeasy.model.nativebuild.NativeContract
import dev.shibasis.dependeasy.native.cmakeKernelSources
import dev.shibasis.dependeasy.native.cmakeSources
import dev.shibasis.dependeasy.native.nativeBuildDirectory
import dev.shibasis.dependeasy.native.nativeConfigurationOrNull
import dev.shibasis.dependeasy.native.nativeProjectDependencies
import dev.shibasis.dependeasy.toolchain.NativeBuildTools
import dev.shibasis.dependeasy.toolchain.ToolchainVersions
import dev.shibasis.dependeasy.toolchain.buildHost
import kotlinx.serialization.encodeToString
import org.gradle.api.Project
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.TaskProvider
import org.gradle.kotlin.dsl.register

/** Serializes heavy multi-threaded Ninja/CMake builds across subprojects to prevent CPU oversubscription. */
abstract class NativeBuildGate : BuildService<BuildServiceParameters.None>

private fun Project.nativeBuildGate() =
    gradle.sharedServices.registerIfAbsent("dependeasyNativeBuildGate", NativeBuildGate::class.java) {
        maxParallelUsages.set(1)
    }

fun Project.kotlinCmake(platform: CmakePlatform): TaskProvider<KotlinCMakeTask>? {
    val taskName = "${platform.taskPrefix}CMake"
    val key = KotlinCMakeTask::class.java.name
    @Suppress("UNCHECKED_CAST")
    val registered = if (extensions.extraProperties.has(key)) extensions.extraProperties.get(key) as MutableMap<String, TaskProvider<KotlinCMakeTask>>
        else linkedMapOf<String, TaskProvider<KotlinCMakeTask>>().also { extensions.extraProperties.set(key, it) }
    registered[platform.variant]?.let { return it }
    val native = nativeConfigurationOrNull?.takeIf { it.isEnabled && it.supports(platform) } ?: return null
    native.android.declare(native.resolvedDependencies)
    val nativeDependencies = nativeProjectDependencies()
    val appleHost = platform is CmakePlatform.Darwin || platform is CmakePlatform.Host && buildHost.mac
    val sourceDependencies = (native.resolvedDependencies + nativeDependencies.flatMap { it.project.nativeConfigurationOrNull!!.resolvedDependencies }).distinctBy { it.name }
        .filter { (it.recipe != "foundation" || appleHost) && (it.recipe != "prefab" || platform is CmakePlatform.Android) }
    val dependencyTasks = nativeDependencies.mapNotNull { dependency ->
        dependency.project.kotlinCmake(platform)?.let { dependency to it }
    }
    val prefabTasks = if (platform is CmakePlatform.Android) {
        native.android.resolvedPrefabs.map { it to registerPrefabTask(it) }
    } else emptyList()

    val gate = nativeBuildGate()
    val activeVendorProjects = if (native.cacheVendorProjects) {
        native.localProjects.filter { !it.hostOnly || platform is CmakePlatform.Host }
    } else emptyList()
    val vendorTask = if (activeVendorProjects.isNotEmpty()) {
        val projectRoot = native.resolvedCmakeLists.parentFile
        val vendorTargets = (activeVendorProjects.map { it.target } +
            if (platform is CmakePlatform.Host) native.vendorExtraTargets else emptySet()).distinct()
        val extraSources = native.vendorExtraSources.toList()
        tasks.register<NativeVendorBuildTask>("${platform.taskPrefix}VendorCMake") {
            group = "reaktor"
            usesService(gate)
            platformVariant.set(platform.variant)
            toolIdentity.set(platform.identity(project))
            sourceDirectory.set(projectRoot)
            val platformProps = platform.settings(project)
            platformSettings.set(platformProps)
            normalizedSettings.set(platformProps.map { NativeVendorBuildTask.normalizeSettings(it) })
            rawVendorProjectsJson.set(BuildModelReader.json.encodeToString(activeVendorProjects))
            vendorProjectsJson.set(BuildModelReader.json.encodeToString(NativeVendorBuildTask.normalizeProjects(activeVendorProjects, projectRoot)))
            buildTargets.set(vendorTargets)
            activeVendorProjects.forEach { proj ->
                vendorSources.from(project.fileTree(projectRoot.resolve(proj.directory)) {
                    exclude("**/.git/**", "**/build/**", "**/.gradle/**")
                })
            }
            extraSources.forEach { rel ->
                vendorSources.from(project.fileTree(projectRoot.resolve(rel)) {
                    exclude("**/.git/**", "**/build/**")
                })
            }
            bundleDirectory.set(project.layout.buildDirectory.dir("dependeasy/native-vendor/${platform.variant}"))
        }
    } else null

    val buildTask = tasks.register<KotlinCMakeTask>(taskName) {
        group = "reaktor"
        usesService(gate)
        sourceDirectory.set(native.resolvedCmakeLists.parentFile)
        sourceFiles.from(project.cmakeSources(native.resolvedSourceDirectory), project.cmakeKernelSources())
        buildDirectory.set(project.nativeBuildDirectory(platform.variant))
        executionPlatform.set(if (platform is CmakePlatform.Darwin) dev.shibasis.dependeasy.model.HostPlatform.Macos else dev.shibasis.dependeasy.model.HostPlatform.Portable)
        generator.set(platform.generator)
        toolVersion.set(platform.identity(project))
        buildTarget.set(native.resolvedLibraryName)
        val contractPath = "dependeasy/cmake/${native.resolvedLibraryName}-${platform.variant.replace('/', '-')}"
        nativeContractFile.set(project.layout.buildDirectory.file("$contractPath.cmake"))
        nativeModelFile.set(project.layout.buildDirectory.file("$contractPath.json"))
        val hostRoots = if (platform is CmakePlatform.Android || platform is CmakePlatform.Wasm) emptyMap() else
            native.resolvedDependencies.flatMap { it.hostRoots }.distinct().mapNotNull { variable ->
                NativeBuildTools.get(project).hostDirectory(variable).get().takeIf(String::isNotBlank)?.let { variable to it }
            }.toMap()
        if (platform is CmakePlatform.Wasm) {
            val emscripten = NativeBuildTools.get(project).emscripten
            dependsOn(emscripten.installation)
            environment.putAll(emscripten.environment)
        }
        val includes = native.resolvedIncludeDirs
        val libraryName = native.resolvedLibraryName
        val sources = project.nativeSourceContracts(sourceDependencies.filter { it.recipe != "foundation" }, platform, emptyMap())
        val foundationSource = sourceDependencies.firstOrNull { it.recipe == "foundation" }?.let { dependency -> NativeContract.Source(dependency.name, dependency.repository, "", "", dependency.checksumAlgorithm, dependency.recipe) }
        val nativeRoot = native.resolvedCmakeLists.parentFile
        val localProjects = native.localProjects.toList()
        val localLinks = native.localLinks.toList()
        val testExecutables = native.testExecutables.toList()
        val libraryKind = native.linkage(platform)
        nativeContract.set(platform.settings(project).zip(sourceFiles.elements) { settings, files ->
            val hermes = sourceDependencies.any { it.recipe == "hermes" }
            val foundation = sourceDependencies.any { it.recipe == "foundation" }
            BuildModelReader.json.encodeToString(dev.shibasis.dependeasy.model.nativebuild.CMakeBuildKernel.sourceSet(NativeContract(library = libraryName, platform = platform.variant,
                settings = settings + hostRoots +
                    (if (platform is CmakePlatform.Darwin && hostRoots.isNotEmpty()) mapOf("CMAKE_FIND_ROOT_PATH" to hostRoots.values.distinct().joinToString(";")) else emptyMap()) + mapOf("CMAKE_CXX_STANDARD" to ToolchainVersions.CppStandard, "CMAKE_CXX_EXTENSIONS" to "OFF"),
                includeDirectories = includes,
                projects = localProjects, executables = testExecutables, libraryKind = libraryKind,
                linkLibraries = localLinks + (if(platform is CmakePlatform.Android) listOf("android", "log") else emptyList()) +
                    (if(hermes) if(platform is CmakePlatform.Android) listOf("jsi") else listOf("hermesvm_a", "jsi") else emptyList()) +
                    (if(foundation) listOf("-framework Foundation") else emptyList()),
                compileOptions = if(foundation) listOf("-fobjc-arc") else emptyList(),
                linkOptions = if(platform is CmakePlatform.Android) listOf("-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384") else emptyList(),
                sources = sources + listOfNotNull(foundationSource?.copy(revision = settings.getValue("DEPE_SDK_VERSION"), checksum = settings.getValue("DEPE_SDK_METADATA_SHA256")))), nativeRoot, files.map { it.asFile }))
        })
        includeNativeDependencies(dependencyTasks)
        includePrefabs(prefabTasks)
        includeToolSources(project, sourceDependencies, platform)
        vendorTask?.let { vendor ->
            dependsOn(vendor)
            vendorManifests.from(vendor.flatMap { it.bundleDirectory }.map { it.file(dev.shibasis.dependeasy.model.nativebuild.NativeVendorManifest.FileName) })
            vendorBundles.from(vendor.flatMap { it.bundleDirectory })
        }
    }
    registered[platform.variant] = buildTask
    if (platform is CmakePlatform.Darwin) {
        val apple = when (platform.sdk) {
            "iphoneos" -> Apple.IosArm64
            "iphonesimulator" -> Apple.IosSimulatorArm64
            else -> error("Unsupported Apple SDK ${platform.sdk}")
        }
        publishOutput(OutputKind.NativeLibrary, buildTask.flatMap { it.buildDirectory }, apple, producer = buildTask)
    } else if (platform is CmakePlatform.Wasm) {
        publishOutput(OutputKind.WasmNativeLibrary, buildTask.flatMap { it.buildDirectory }, producer = buildTask)
    }
    val inputs = prefabTasks.map { node(it.second) } + dependencyTasks.map { (dependency, task) -> dependency.project.node(task) } +
        listOfNotNull(vendorTask?.let { node(it) })
    node(buildTask).after(*inputs.toTypedArray())
    return buildTask
}
