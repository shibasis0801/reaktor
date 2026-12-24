package dev.shibasis.dependeasy.tasks

import dev.shibasis.dependeasy.configuration.option
import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.BuildOption
import dev.shibasis.dependeasy.model.nativebuild.NativeContract
import dev.shibasis.dependeasy.model.nativebuild.NativeVendorManifest
import dev.shibasis.dependeasy.toolchain.NativeBuildTools
import dev.shibasis.dependeasy.toolchain.ToolchainVersions
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.IgnoreEmptyDirectories
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.inject.Inject

/**
 * Stage-1 cacheable native vendor builder.
 * Compiles heavy third-party CMake subprojects inside a temporary build tree and exports
 * only relocatable static archives, generated headers, and a host-path-free vendor manifest.
 */
@CacheableTask
abstract class NativeVendorBuildTask : DefaultTask() {
    @get:Inject abstract val execOperations: ExecOperations

    @get:Input abstract val platformVariant: Property<String>
    @get:Input abstract val toolIdentity: Property<String>
    @get:Input abstract val cppStandard: Property<String>
    @get:Input abstract val normalizedSettings: MapProperty<String, String>
    @get:Input abstract val vendorProjectsJson: Property<String>
    @get:Input abstract val buildTargets: ListProperty<String>
    @get:InputFiles @get:IgnoreEmptyDirectories @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val vendorSources: ConfigurableFileCollection

    @get:Internal abstract val sourceDirectory: DirectoryProperty
    @get:Internal abstract val cmakeExecutable: Property<String>
    @get:Internal abstract val ninjaExecutable: Property<String>
    @get:Internal abstract val compilerLauncher: Property<String>
    @get:Internal abstract val platformSettings: MapProperty<String, String>
    @get:Internal abstract val rawVendorProjectsJson: Property<String>
    @get:Internal abstract val parallelism: Property<Int>

    @get:OutputDirectory abstract val bundleDirectory: DirectoryProperty

    init {
        val tools = NativeBuildTools.get(project)
        dependsOn(tools.cmake.installation, tools.ninja.installation)
        cmakeExecutable.convention(tools.cmake.executable.map { it.asFile.absolutePath })
        ninjaExecutable.convention(tools.ninja.executable.map { it.asFile.absolutePath })
        cppStandard.convention(ToolchainVersions.CppStandard)
        val defaultParallelism = maxOf(3, Runtime.getRuntime().availableProcessors() / 2).toString()
        parallelism.convention(project.option(BuildOption.environment("CMAKE_BUILD_PARALLEL_LEVEL", defaultParallelism)).map { it.toInt() })
        compilerLauncher.convention(
            project.option(BuildOption.string("dependeasy.native.compilerLauncher", ""))
                .orElse(project.option(BuildOption.environment("DEPENDEASY_NATIVE_COMPILER_LAUNCHER", "")))
                .map { configured -> configured.trim().ifEmpty { detectCompilerLauncher() } }
        )
    }

    @TaskAction
    fun buildVendorBundle() {
        val projectRoot = sourceDirectory.get().asFile.canonicalFile
        val tempRoot = temporaryDir.canonicalFile
        val tempSrc = tempRoot.resolve("src").apply { deleteRecursively(); mkdirs() }
        val tempBuild = tempRoot.resolve("build").apply { deleteRecursively(); mkdirs() }
        val bundleDir = bundleDirectory.get().asFile.canonicalFile
        bundleDir.deleteRecursively()
        bundleDir.mkdirs()

        val projects = BuildModelReader.json.decodeFromString<List<NativeContract.Project>>(rawVendorProjectsJson.get())
        val settings = platformSettings.get()
        val requestedTargets = buildTargets.get().distinct()
        require(projects.isNotEmpty() && requestedTargets.isNotEmpty()) {
            "NativeVendorBuildTask requires at least one vendor project and target"
        }

        val cmakeFile = tempSrc.resolve("CMakeLists.txt")
        cmakeFile.writeText(renderVendorCMake(projectRoot, settings, projects, requestedTargets, cppStandard.get()))

        val launcher = compilerLauncher.orNull?.takeIf(String::isNotBlank)
        val configureArgs = buildList {
            add("-DCMAKE_CXX_SCAN_FOR_MODULES=OFF")
            add("-S"); add(tempSrc.absolutePath)
            add("-B"); add(tempBuild.absolutePath)
            add("-G"); add("Ninja")
            add("-DCMAKE_MAKE_PROGRAM=${ninjaExecutable.get()}")
            if (launcher != null) {
                add("-DCMAKE_C_COMPILER_LAUNCHER=$launcher")
                add("-DCMAKE_CXX_COMPILER_LAUNCHER=$launcher")
                add("-DCMAKE_OBJC_COMPILER_LAUNCHER=$launcher")
                add("-DCMAKE_OBJCXX_COMPILER_LAUNCHER=$launcher")
            }
        }
        val execEnv = mapOf("ZERO_AR_DATE" to "1")
        execOperations.exec {
            workingDir = projectRoot
            executable = cmakeExecutable.get()
            environment(execEnv)
            args(configureArgs)
        }.assertNormalExitValue()

        val metadataFile = tempBuild.resolve("vendor-targets.tsv")
        require(metadataFile.isFile) { "CMake did not generate vendor target metadata at $metadataFile" }
        val parsedTargets = parseTargetMetadata(metadataFile)
        val buildableTargets = parsedTargets.filter { it.kind == "STATIC" }.map { it.target }.distinct()
        require(buildableTargets.isNotEmpty()) { "Vendor configuration yielded no static targets for $requestedTargets" }

        val buildArgs = buildList {
            add("--build"); add(tempBuild.absolutePath)
            add("--config"); add("Release")
            add("--parallel"); add(parallelism.get().coerceAtLeast(1).toString())
            add("--target"); addAll(buildableTargets)
        }
        execOperations.exec {
            workingDir = projectRoot
            executable = cmakeExecutable.get()
            environment(execEnv)
            args(buildArgs)
        }.assertNormalExitValue()

        val libDir = bundleDir.resolve("lib").apply { mkdirs() }
        val includeBundleDir = bundleDir.resolve("include")
        val copiedBuildIncludes = linkedMapOf<File, String>()
        val exportedNames = parsedTargets.flatMap { listOf(it.target) + it.aliases }.toSet()

        val libraries = parsedTargets.map { entry ->
            val artifactToken = if (entry.kind == "STATIC") {
                val builtArchive = File(entry.artifactPath).canonicalFile
                require(builtArchive.isFile) { "Built vendor archive is missing for ${entry.target}: $builtArchive" }
                val destName = "${entry.target.replace(Regex("[^A-Za-z0-9._-]"), "_")}.a"
                val dest = libDir.resolve(destName)
                Files.copy(builtArchive.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
                "${NativeVendorManifest.BundleToken}/lib/$destName"
            } else ""

            val normalizedIncludes = entry.includes.mapNotNull { raw ->
                val file = File(raw).let { if (it.isAbsolute) it else tempBuild.resolve(it) }.canonicalFile
                if (!file.exists()) return@mapNotNull null
                when {
                    file.toPath().startsWith(tempBuild.toPath()) -> {
                        copiedBuildIncludes.getOrPut(file) {
                            val rel = file.relativeTo(tempBuild).invariantSeparatorsPath
                            val dest = includeBundleDir.resolve(rel)
                            copyDirectory(file, dest)
                            "${NativeVendorManifest.BundleToken}/include/$rel"
                        }
                    }
                    file.toPath().startsWith(projectRoot.toPath()) -> {
                        "${NativeVendorManifest.ProjectToken}/${file.relativeTo(projectRoot).invariantSeparatorsPath}"
                    }
                    else -> null
                }
            }.distinct()

            val normalizedLinks = entry.links.mapNotNull { token ->
                val clean = stripGenExpr(token).trim()
                if (clean.isEmpty()) null
                else if (clean in exportedNames) clean
                else if (clean.startsWith("-") || clean in setOf("pthread", "dl", "m", "log", "android", "atomic")) clean
                else null
            }.distinct()

            val normalizedDefs = entry.definitions.map { stripGenExpr(it).trim() }.filter(String::isNotEmpty).distinct()
            val normalizedOpts = entry.compileOptions.map { stripGenExpr(it).trim() }.filter(String::isNotEmpty).distinct()

            NativeContract.Library(
                target = entry.target,
                kind = entry.kind,
                artifact = artifactToken,
                includes = normalizedIncludes,
                links = normalizedLinks,
                definitions = normalizedDefs,
                compileOptions = normalizedOpts,
                aliases = entry.aliases.distinct(),
            )
        }

        val manifest = NativeVendorManifest(schema = 1, libraries = libraries)
        bundleDir.resolve(NativeVendorManifest.FileName).writeText(BuildModelReader.json.encodeToString(manifest) + "\n")
    }

    private data class RawTarget(
        val target: String,
        val kind: String,
        val artifactPath: String,
        val includes: List<String>,
        val definitions: List<String>,
        val compileOptions: List<String>,
        val links: List<String>,
        val aliases: List<String>,
    )

    private fun parseTargetMetadata(file: File): List<RawTarget> {
        val aliasesByTarget = linkedMapOf<String, MutableList<String>>()
        val targets = linkedMapOf<String, RawTarget>()
        for (line in file.readLines()) {
            if (line.isBlank()) continue
            val cols = line.split('\t')
            when (cols.firstOrNull()) {
                "ALIAS" -> if (cols.size >= 3) {
                    aliasesByTarget.getOrPut(cols[2]) { mutableListOf() }.add(cols[1])
                }
                "TARGET" -> if (cols.size >= 8) {
                    val name = cols[1]
                    val rawType = cols[2]
                    val kind = when (rawType) {
                        "STATIC_LIBRARY" -> "STATIC"
                        "INTERFACE_LIBRARY" -> "INTERFACE"
                        else -> continue
                    }
                    targets[name] = RawTarget(
                        target = name,
                        kind = kind,
                        artifactPath = cols[3],
                        includes = splitSemicolon(cols[4]),
                        definitions = splitSemicolon(cols[5]),
                        compileOptions = splitSemicolon(cols[6]),
                        links = splitSemicolon(cols[7]),
                        aliases = emptyList(),
                    )
                }
            }
        }
        return targets.values.map { t -> t.copy(aliases = aliasesByTarget[t.target].orEmpty()) }
    }

    private fun splitSemicolon(value: String): List<String> =
        value.split(';').map(String::trim).filter(String::isNotEmpty)

    private fun stripGenExpr(value: String): String {
        var current = value
        val linkOnly = Regex("""\$<LINK_ONLY:([^>]+)>""")
        val buildInterface = Regex("""\$<BUILD_INTERFACE:([^>]+)>""")
        val installInterface = Regex("""\$<INSTALL_INTERFACE:[^>]+>""")
        repeat(4) {
            current = linkOnly.replace(current, "$1")
            current = buildInterface.replace(current, "$1")
            current = installInterface.replace(current, "")
        }
        return current
    }

    private fun copyDirectory(source: File, destination: File) {
        if (source.isFile) {
            destination.parentFile.mkdirs()
            Files.copy(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return
        }
        Files.walk(source.toPath()).use { stream ->
            stream.forEach { srcPath ->
                val rel = source.toPath().relativize(srcPath)
                val destPath = destination.toPath().resolve(rel)
                if (Files.isDirectory(srcPath)) Files.createDirectories(destPath)
                else {
                    Files.createDirectories(destPath.parent)
                    Files.copy(srcPath, destPath, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    private fun renderVendorCMake(
        projectRoot: File,
        settings: Map<String, String>,
        projects: List<NativeContract.Project>,
        targets: List<String>,
        standard: String,
    ): String {
        fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$") + "\""
        return buildString {
            append("cmake_minimum_required(VERSION 3.25)\n")
            settings.toSortedMap().forEach { (key, value) ->
                if (key.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) {
                    append("set($key ${quote(value)} CACHE STRING \"\" FORCE)\n")
                }
            }
            append("set(CMAKE_CXX_STANDARD ${quote(standard)} CACHE STRING \"\" FORCE)\n")
            append("set(CMAKE_CXX_EXTENSIONS OFF CACHE BOOL \"\" FORCE)\n")
            append("set(CMAKE_CXX_STANDARD_REQUIRED ON CACHE BOOL \"\" FORCE)\n")
            append("set(CMAKE_MACOSX_BUNDLE OFF)\n")
            append("set(CMAKE_POSITION_INDEPENDENT_CODE ON)\n")
            append("project(DependeasyVendor LANGUAGES C CXX)\n")
            append("if(APPLE)\n  enable_language(OBJC OBJCXX)\nendif()\n")
            append("if(NOT MSVC)\n")
            val srcPrefix = "-ffile-prefix-map=${projectRoot.absolutePath}=/src"
            append("  add_compile_options(\"\$<\$<COMPILE_LANGUAGE:C,CXX,OBJC,OBJCXX>:$srcPrefix>\" \"\$<\$<COMPILE_LANGUAGE:C,CXX,OBJC,OBJCXX>:-ffile-prefix-map=\${CMAKE_BINARY_DIR}=/build>\")\n")
            append("endif()\n")
            projects.forEach { proj ->
                proj.settings.toSortedMap().forEach { (key, value) ->
                    if (key.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) {
                        append("set($key ${quote(value)} CACHE STRING \"\" FORCE)\n")
                    }
                }
                val srcDir = projectRoot.resolve(proj.directory).canonicalFile.absolutePath
                append("add_subdirectory(${quote(srcDir)} \"\${CMAKE_CURRENT_BINARY_DIR}/${proj.directory}\" EXCLUDE_FROM_ALL)\n")
                proj.packageVariable?.let { variable ->
                    append("set($variable \"\${CMAKE_CURRENT_BINARY_DIR}/${proj.directory}\" CACHE PATH \"\" FORCE)\n")
                }
            }
            append(
                """
                set(_depe_seen "")
                set(_depe_rows "")
                function(_depe_collect _name)
                  if(NOT TARGET "${'$'}{_name}")
                    return()
                  endif()
                  get_target_property(_aliased "${'$'}{_name}" ALIASED_TARGET)
                  if(_aliased)
                    list(APPEND _depe_rows "ALIAS\t${'$'}{_name}\t${'$'}{_aliased}")
                    set(_depe_rows "${'$'}{_depe_rows}" PARENT_SCOPE)
                    _depe_collect("${'$'}{_aliased}")
                    set(_depe_seen "${'$'}{_depe_seen}" PARENT_SCOPE)
                    set(_depe_rows "${'$'}{_depe_rows}" PARENT_SCOPE)
                    return()
                  endif()
                  list(FIND _depe_seen "${'$'}{_name}" _idx)
                  if(NOT _idx EQUAL -1)
                    return()
                  endif()
                  list(APPEND _depe_seen "${'$'}{_name}")
                  get_target_property(_type "${'$'}{_name}" TYPE)
                  if(_type STREQUAL "STATIC_LIBRARY" OR _type STREQUAL "INTERFACE_LIBRARY")
                    set(_raw_links "")
                    get_target_property(_ilinks "${'$'}{_name}" INTERFACE_LINK_LIBRARIES)
                    if(_ilinks)
                      list(APPEND _raw_links ${'$'}{_ilinks})
                    endif()
                    if(_type STREQUAL "STATIC_LIBRARY")
                      get_target_property(_plinks "${'$'}{_name}" LINK_LIBRARIES)
                      if(_plinks)
                        list(APPEND _raw_links ${'$'}{_plinks})
                      endif()
                      set(_art "$<TARGET_FILE:${'$'}{_name}>")
                    else()
                      set(_art "")
                    endif()
                    foreach(_dep IN LISTS _raw_links)
                      string(REGEX REPLACE "\\$<LINK_ONLY:([^>]+)>" "\\1" _clean "${'$'}{_dep}")
                      if(TARGET "${'$'}{_clean}")
                        _depe_collect("${'$'}{_clean}")
                      endif()
                    endforeach()
                    set(_row "TARGET\t${'$'}{_name}\t${'$'}{_type}\t${'$'}{_art}\t$<TARGET_PROPERTY:${'$'}{_name},INTERFACE_INCLUDE_DIRECTORIES>\t$<TARGET_PROPERTY:${'$'}{_name},INTERFACE_COMPILE_DEFINITIONS>\t$<TARGET_PROPERTY:${'$'}{_name},INTERFACE_COMPILE_OPTIONS>\t$<TARGET_PROPERTY:${'$'}{_name},INTERFACE_LINK_LIBRARIES>")
                    list(APPEND _depe_rows "${'$'}{_row}")
                  endif()
                  set(_depe_seen "${'$'}{_depe_seen}" PARENT_SCOPE)
                  set(_depe_rows "${'$'}{_depe_rows}" PARENT_SCOPE)
                endfunction()
                """.trimIndent()
            )
            append("\n")
            targets.forEach { target ->
                append("_depe_collect(${quote(target)})\n")
            }
            append("string(JOIN \"\\n\" _depe_content \${_depe_rows})\n")
            append("file(GENERATE OUTPUT \"\${CMAKE_BINARY_DIR}/vendor-targets.tsv\" CONTENT \"\${_depe_content}\\n\")\n")
        }
    }

    companion object {
        private val HostPathSettingKeys = setOf(
            "CMAKE_C_COMPILER",
            "CMAKE_CXX_COMPILER",
            "CMAKE_OSX_SYSROOT",
            "CMAKE_TOOLCHAIN_FILE",
            "CMAKE_FIND_ROOT_PATH",
            "CMAKE_MODULE_PATH",
        )

        internal fun normalizeSettings(settings: Map<String, String>): Map<String, String> =
            settings.filterKeys { key -> key !in HostPathSettingKeys && !key.startsWith("CMAKE_PROJECT_") }
                .toSortedMap()

        internal fun normalizeProjects(projects: List<NativeContract.Project>, projectRoot: File): List<NativeContract.Project> =
            projects.map { proj ->
                proj.copy(settings = proj.settings.mapValues { (_, value) ->
                    val file = File(value)
                    if (file.isAbsolute && file.toPath().startsWith(projectRoot.toPath())) {
                        "${NativeVendorManifest.ProjectToken}/${file.relativeTo(projectRoot).invariantSeparatorsPath}"
                    } else value
                }.toSortedMap())
            }

        internal fun detectCompilerLauncher(): String {
            val candidates = listOf(
                "/opt/homebrew/bin/sccache",
                "/usr/local/bin/sccache",
                "/usr/bin/sccache",
                "/opt/homebrew/bin/ccache",
                "/usr/local/bin/ccache",
                "/usr/bin/ccache",
            )
            return candidates.firstOrNull { File(it).canExecute() }.orEmpty()
        }
    }
}
