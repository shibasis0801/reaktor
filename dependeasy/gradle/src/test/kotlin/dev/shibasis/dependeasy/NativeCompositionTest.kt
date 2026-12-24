package dev.shibasis.dependeasy

import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.nativebuild.NativeContract
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Properties
import kotlin.test.*

class NativeCompositionTest {
    @TempDir lateinit var directory: File

    @Test fun `a module root CMake build does not consume an unrelated JavaScript bundle`() {
        directory.resolve("sourceHeaders").mkdirs()
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"nativeAndJavaScript\"\ninclude(\"sourceHeaders\")")
        val source = directory.resolve("src/commonMain/cpp/main.cpp")
        source.parentFile.mkdirs()
        source.writeText("int main() { return 0; }\n")
        directory.resolve("CMakeLists.txt").writeText("""
            cmake_minimum_required(VERSION 3.22)
            project(sample LANGUAGES CXX)
            add_executable(sample src/commonMain/cpp/main.cpp)
        """.trimIndent())
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            val bundle = tasks.register("bundle") {
                val output = layout.projectDirectory.dir("dist")
                outputs.dir(output)
                doLast { output.file("runtime.js").asFile.apply { parentFile.mkdirs(); writeText("export {};\n") } }
            }
            dependeasy {
                val compile = cmake("sample") { source = "." }
                workspace { val nativeBuild by artifacts { include(node(compile), node(bundle)) } }
            }
        """.trimIndent())
        fun run() = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("nativeBuild", "--stacktrace").build()
        val first = run()
        assertEquals(TaskOutcome.SUCCESS, first.task(":sampleCMake")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, first.task(":bundle")?.outcome)
        val executable = directory.resolve("build/dependeasy/native/sample/Release/sample")
        assertEquals(0, ProcessBuilder(executable.path).start().waitFor())
        directory.resolve("dist/runtime.js").appendText("// changed JavaScript output\n")
        val changed = run()
        assertEquals(TaskOutcome.SUCCESS, changed.task(":bundle")?.outcome)
        assertEquals(TaskOutcome.UP_TO_DATE, changed.task(":sampleCMake")?.outcome)
        fun export() = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("exportBuildModel", "--configuration-cache", "--stacktrace").build()
        export()
        assertFalse(dev.shibasis.dependeasy.model.BuildModelReader.read(directory).nodes.any { it.id.name == "prepareNativeTools" })
        val script = directory.resolve("sourceHeaders/build.gradle.kts")
        script.writeText("""
            import dev.shibasis.dependeasy.handles.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy.cmake("headers") {
                sourceLibrary(Tools.Flatbuffers, "FLATBUFFERS_INCLUDE_DIR")
                sourceLibrary(Tools.Flatbuffers, "FLATBUFFERS_INCLUDE_DIR")
            }
        """.trimIndent())
        val declared = export()
        val model = dev.shibasis.dependeasy.model.BuildModelReader.read(directory)
        val line = script.readLines().indexOfFirst { it.contains("sourceLibrary(") } + 1
        val preparation = setOf("prepareNativeTools", "prepareFlatbuffersSource", "prepareHermesSource", "buildHermesHostCompiler")
        assertEquals(preparation, model.nodes.filter { it.id.name in preparation }.map { it.id.name }.toSet())
        model.nodes.filter { it.id.name in preparation }.forEach { node ->
            assertEquals("sourceHeaders/build.gradle.kts", node.declaredAt?.file)
            assertEquals(line, node.declaredAt?.line)
            assertNull(declared.task(":" + node.id.name))
        }
        assertFalse(directory.resolve(".github_modules").exists())
        assertContains(export().output, "Reusing configuration cache")
        assertEquals(model, dev.shibasis.dependeasy.model.BuildModelReader.read(directory))
    }

    @Test fun `native source and its CMake consumer share the configured checkout root`() {
        val settings = directory.resolve("settings.gradle.kts")
        settings.writeText("rootProject.name = \"nativeLocations\"")
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            import dev.shibasis.dependeasy.settings.GitSourceTask
            import dev.shibasis.dependeasy.tasks.KotlinCMakeTask
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy.cmake("headers") { sourceLibrary(Tools.Flatbuffers, "FLATBUFFERS_INCLUDE_DIR") }
            val flatbuffers = tasks.named<GitSourceTask>("prepareFlatbuffersSource").get().checkout.get().asFile.absolutePath
            val hermes = tasks.named<GitSourceTask>("prepareHermesSource").get().checkout.get().asFile.absolutePath
            val contract = tasks.named<KotlinCMakeTask>("headersCMake").get().nativeContract.get()
            val locations = layout.buildDirectory.file("native-locations.properties")
            tasks.register<WriteProperties>("nativeLocations") {
                destinationFile.set(locations)
                property("flatbuffers", flatbuffers)
                property("hermes", hermes)
                property("contract", contract)
            }
        """.trimIndent())
        fun verify(root: File, vararg args: String) {
            gradleRunner().withProjectDir(directory).withPluginClasspath().forwardOutput()
                .withArguments("nativeLocations", "--configuration-cache", *args).build()
            val results = Properties().apply {
                directory.resolve("build/native-locations.properties").inputStream().use(::load)
            }
            for (source in listOf("flatbuffers", "hermes")) {
                assertEquals(root.resolve(source).canonicalFile, File(results.getProperty(source)).canonicalFile)
            }
            val contract = BuildModelReader.json.decodeFromString<NativeContract>(results.getProperty("contract"))
            val include = File(contract.settings.getValue("FLATBUFFERS_INCLUDE_DIR"))
            assertEquals(root.resolve("flatbuffers/include").canonicalFile, include.canonicalFile)
            assertFalse(root.exists())
        }
        verify(directory.resolve(".github_modules"))
        settings.appendText("""

            run {
                val nativeSources = settingsDir.resolve(".stash/project/native").absolutePath
                gradle.lifecycle.beforeProject {
                    if (path == ":") extensions.extraProperties["dependeasy.native.checkoutDirectory"] = nativeSources
                }
            }
        """.trimIndent().let { "\n" + it })
        verify(directory.resolve(".stash/project/native"))
        val overridden = directory.resolve("cache/native")
        verify(overridden, "-Pdependeasy.native.checkoutDirectory=cache/native")
        verify(overridden, "-Pdependeasy.native.checkoutDirectory=${overridden.absolutePath}")
    }

    @Test fun `declarative native exports compile and retain their producer with configuration cache`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"nativeComposition\"")
        directory.resolve("gradle.properties").writeText("android.builtInKotlin=false\nandroid.newDsl=false\nandroid.useAndroidX=true")
        directory.resolve("cpp/include/reaktor/interop").mkdirs()
        directory.resolve("cpp/include/reaktor/interop/Runtime.hpp").writeText(
            "#pragma once\nnamespace reaktor::interop { struct Runtime { int value = 0; }; }\n")
        val implementation = directory.resolve("cpp/include/Exports.hpp")
        implementation.writeText("#pragma once\nnamespace fixture { inline void install(reaktor::interop::Runtime& r) { r.value = 42; } }\n")
        directory.resolve("cpp/main.cpp").writeText("""
            #include REAKTOR_INTEROP_EXPORTS_HEADER
            int main() { reaktor::interop::Runtime r; reaktor::interop::generated::install(r); return r.value == 42 ? 0 : 1; }
        """.trimIndent())
        directory.resolve("cpp/CMakeLists.txt").writeText("""
            cmake_minimum_required(VERSION 3.22)
            project(sample LANGUAGES CXX)
            add_executable(sample main.cpp)
            target_include_directories(sample PRIVATE include)
            target_compile_definitions(sample PRIVATE REAKTOR_INTEROP_EXPORTS_HEADER="${'$'}{REAKTOR_INTEROP_EXPORTS_HEADER}")
        """.trimIndent())
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.handles.*
            import dev.shibasis.dependeasy.components.library
            import dev.shibasis.dependeasy.model.Targets
            plugins { id("dev.shibasis.dependeasy.library") }
            library(namespace = "fixture.nativebuild", targets = Targets.Jvm) {
                interop { cppModule("Exports.hpp", "fixture::install") }
            }
            dependeasy {
                val compile = cmake("sample") { source = "cpp" }
                workspace { val nativeBuild by artifacts { include(node(compile)) } }
            }
        """.trimIndent())
        fun run() = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("nativeBuild", "--configuration-cache", "--stacktrace").build()
        val first = run()
        assertEquals(TaskOutcome.SUCCESS, first.task(":generateInteropNativeExports")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, first.task(":sampleCMake")?.outcome)
        val executable = directory.resolve("build/dependeasy/native/sample/Release/sample")
        assertEquals(0, ProcessBuilder(executable.path).start().waitFor())
        val repeated = run()
        assertContains(repeated.output, "Reusing configuration cache")
        assertEquals(TaskOutcome.UP_TO_DATE, repeated.task(":sampleCMake")?.outcome)
        implementation.appendText("\n// Source change must invalidate native compilation, without rewriting the composition.\n")
        val changed = run()
        assertEquals(TaskOutcome.SUCCESS, changed.task(":sampleCMake")?.outcome)
        assertEquals(TaskOutcome.UP_TO_DATE, changed.task(":generateInteropNativeExports")?.outcome)
        assertTrue(directory.resolve("cpp").renameTo(directory.resolve("native")))
        val build = directory.resolve("build.gradle.kts")
        build.writeText(build.readText().replace("source = \"cpp\"", "source = \"native\""))
        val relocated = run()
        assertEquals(TaskOutcome.SUCCESS, relocated.task(":sampleCMake")?.outcome)
        assertEquals(0, ProcessBuilder(executable.path).start().waitFor())
        val warm = run()
        assertContains(warm.output, "Reusing configuration cache")
        assertEquals(TaskOutcome.UP_TO_DATE, warm.task(":sampleCMake")?.outcome)
    }
    @Test fun `a changed native contract reconfigures and rebuilds with cache reuse`() {
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"nativeContract\"")
        for (module in listOf("alpha", "beta")) {
            val root = directory.resolve("prefabs/$module")
            root.resolve("include").mkdirs()
            root.resolve("libs/android.arm64-v8a").mkdirs()
            root.resolve("libs/android.arm64-v8a/abi.json").writeText("{\"abi\":\"arm64-v8a\",\"static\":true}")
            root.resolve("libs/android.arm64-v8a/lib$module.a").writeText("!<arch>\n")
        }
        directory.resolve("cpp").mkdirs()
        directory.resolve("cpp/main.cpp").writeText("#include <cstdio>\nint main() { std::printf(\"%d\", FIXTURE_VALUE); }\n")
        directory.resolve("cpp/CMakeLists.txt").writeText("""
            cmake_minimum_required(VERSION ${'$'}{DEPE_CMAKE_MINIMUM})
            project(sample LANGUAGES CXX)
            set(DEPE_NATIVE_CONFIGURE_TARGETS TRUE)
            include("${'$'}{DEPE_NATIVE_CONTRACT}")
            add_executable(sample main.cpp)
            target_link_libraries(sample PRIVATE Fixture::Beta)
            target_compile_definitions(sample PRIVATE FIXTURE_VALUE=${'$'}{FIXTURE_VALUE})
        """.trimIndent())
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.native.AndroidPrefabConfiguration
            import dev.shibasis.dependeasy.model.nativebuild.NativeContract
            import dev.shibasis.dependeasy.model.BuildModelReader
            import dev.shibasis.dependeasy.handles.*
            plugins { id("dev.shibasis.dependeasy.pipeline") }
            dependeasy {
                val compile = cmake("sample") {
                    source = "cpp"
                    configuration = providers.gradleProperty("fixtureConfiguration").orElse("Release").get()
                }
                val value = providers.gradleProperty("fixtureValue").orElse("42")
                val contract = BuildModelReader.json.encodeToString(NativeContract(
                    library = "sample", platform = "host", settings = mapOf("FIXTURE_VALUE" to value.get(), "ANDROID_ABI" to "arm64-v8a")))
                val alpha = AndroidPrefabConfiguration("FIXTURE_ALPHA_DIR", "fixture:alpha:1", "alpha", target = "Fixture::Alpha",
                    artifactVariables = listOf("FIXTURE_ALPHA_LIBRARY"), includeVariables = listOf("FIXTURE_INCLUDE_DIR"), linkVariables = listOf("FIXTURE_LIBRARIES"))
                val beta = alpha.copy(cmakeVariable = "FIXTURE_BETA_DIR", moduleName = "beta", target = "Fixture::Beta",
                    links = listOf(alpha.target), artifactVariables = listOf("FIXTURE_BETA_LIBRARY"), includeVariables = emptyList())
                compile.configure {
                    nativeContract.set(contract)
                    for (declaration in listOf(alpha, beta)) {
                        val root = layout.projectDirectory.dir("prefabs/" + declaration.moduleName)
                        sourceFiles.from(root)
                        prefabDirectories.put(declaration.cmakeVariable, root.asFile.absolutePath)
                        prefabDeclarations.put(declaration.cmakeVariable, declaration)
                    }
                }
                workspace { val nativeBuild by artifacts { include(node(compile)) } }
            }
        """.trimIndent())
        fun run(value: Int, configuration: String = "Release") = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("nativeBuild", "-PfixtureValue=$value", "-PfixtureConfiguration=$configuration", "--configuration-cache", "--stacktrace").build()
        fun result(configuration: String = "Release"): String {
            val process = ProcessBuilder(directory.resolve("build/dependeasy/native/sample/$configuration/sample").path).start()
            val value = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor())
            return value
        }
        val first = run(42)
        assertEquals(TaskOutcome.SUCCESS, first.task(":sampleCMake")?.outcome)
        assertNull(first.task(":generateCMakeToolchain"))
        assertEquals("42", result())
        val cache = directory.resolve("build/dependeasy/native/sample/Release/CMakeCache.txt").readLines()
        mapOf("DEPE_CMAKE_MINIMUM" to dev.shibasis.dependeasy.toolchain.ToolchainVersions.Cmake.substringBeforeLast('.'),
            "CMAKE_CXX_STANDARD" to dev.shibasis.dependeasy.toolchain.ToolchainVersions.CppStandard,
            "CMAKE_CXX_EXTENSIONS" to "OFF", "CMAKE_CXX_STANDARD_REQUIRED" to "ON",
            "CMAKE_CXX_SCAN_FOR_MODULES" to "OFF", "CMAKE_BUILD_TYPE" to "Release",
            "CMAKE_EXPORT_COMPILE_COMMANDS" to "ON").forEach { (name, value) ->
            assertTrue(cache.any { it.startsWith("$name:") && it.substringAfter('=') == value }, "$name=$value")
        }
        assertTrue(directory.resolve("build/dependeasy/native/sample/Release/compile_commands.json").isFile)
        val generated = directory.resolve("build/dependeasy/cmake/sample-host.json").readText()
        val contract = dev.shibasis.dependeasy.model.BuildModelReader.json.decodeFromString<dev.shibasis.dependeasy.model.nativebuild.NativeContract>(generated)
        val alpha = contract.imports.single { it.target == "Fixture::Alpha" }
        val beta = contract.imports.single { it.target == "Fixture::Beta" }
        assertEquals(listOf(alpha.target), beta.links)
        assertEquals(alpha.artifact, contract.settings["FIXTURE_ALPHA_LIBRARY"])
        assertEquals(beta.artifact, contract.settings["FIXTURE_BETA_LIBRARY"])
        assertEquals(alpha.includes.single(), contract.settings["FIXTURE_INCLUDE_DIR"])
        assertEquals("${beta.artifact};${alpha.artifact}", contract.settings["FIXTURE_LIBRARIES"])
        assertFalse(generated.contains("OpenSSL", ignoreCase = true) || consumerNames.containsMatchIn(generated))
        assertEquals(TaskOutcome.SUCCESS, run(43).task(":sampleCMake")?.outcome)
        assertEquals("43", result())
        val repeated = run(43)
        assertContains(repeated.output, "Reusing configuration cache")
        assertEquals(TaskOutcome.UP_TO_DATE, repeated.task(":sampleCMake")?.outcome)
        val debug = run(43, "Debug")
        assertEquals(TaskOutcome.SUCCESS, debug.task(":sampleCMake")?.outcome)
        assertNull(debug.task(":generateCMakeToolchain"))
        assertEquals("43", result("Debug"))
        assertContains(directory.resolve("build/dependeasy/native/sample/Debug/CMakeCache.txt").readText(), "CMAKE_BUILD_TYPE:STRING=Debug")
        val debugWarm = run(43, "Debug")
        assertContains(debugWarm.output, "Reusing configuration cache")
        assertEquals(TaskOutcome.UP_TO_DATE, debugWarm.task(":sampleCMake")?.outcome)
    }


    @Test fun `Apple native imports resolve a declared OpenSSL prefix with cache reuse`() {
        if (!System.getProperty("os.name").contains("Mac", ignoreCase = true)) return
        directory.resolve("settings.gradle.kts").writeText("rootProject.name = \"appleOpenSsl\"\ninclude(\":plain\")")
        val plain = directory.resolve("plain").apply { mkdirs() }
        plain.resolve("CMakeLists.txt").writeText("message(FATAL_ERROR \"Undeclared native component\")\n")
        plain.resolve("src/commonMain/cpp/include").mkdirs()
        plain.resolve("src/commonMain/cpp/include/stray.h").writeText("#pragma once\n")
        plain.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.components.library
            import dev.shibasis.dependeasy.model.Targets
            plugins { id("dev.shibasis.dependeasy.library") }
            library(namespace = "dev.fixture.plain", targets = Targets.Apple) {}
        """.trimIndent())
        directory.resolve("gradle.properties").writeText("android.builtInKotlin=false\nandroid.newDsl=false\nandroid.useAndroidX=true")
        val prefix = directory.resolve("openssl fixture")
        prefix.resolve("include/openssl").mkdirs()
        prefix.resolve("include/openssl/ssl.h").writeText("#pragma once\n")
        prefix.resolve("include/openssl/opensslv.h").writeText("#define OPENSSL_VERSION_NUMBER 0x1010111fL\n")
        prefix.resolve("lib").mkdirs()
        prefix.resolve("lib/libcrypto.a").writeText("!<arch>\n")
        prefix.resolve("lib/libssl.a").writeText("!<arch>\n")
        directory.resolve("src/commonMain/cpp").mkdirs()
        directory.resolve("src/commonMain/cpp/main.cpp").writeText("int fixture() { return 42; }\n")
        directory.resolve("CMakeLists.txt").writeText("""
            cmake_minimum_required(VERSION ${'$'}{DEPE_CMAKE_MINIMUM})
            project(sample LANGUAGES CXX)
            find_package(OpenSSL REQUIRED)
            add_library(sample STATIC src/commonMain/cpp/main.cpp)
            target_include_directories(sample PRIVATE ${'$'}{OPENSSL_INCLUDE_DIR})
            target_link_libraries(sample PUBLIC OpenSSL::Crypto OpenSSL::SSL)
        """.trimIndent())
        directory.resolve("build.gradle.kts").writeText("""
            import dev.shibasis.dependeasy.native.Native
            import dev.shibasis.dependeasy.native.NativePlatform
            import dev.shibasis.dependeasy.tasks.CmakePlatform
            import dev.shibasis.dependeasy.tasks.kotlinCmake
            import dev.shibasis.dependeasy.handles.*
            import dev.shibasis.dependeasy.components.library
            import dev.shibasis.dependeasy.model.Targets
            plugins { id("dev.shibasis.dependeasy.library") }
            library(namespace = "dev.fixture.nativebuild", targets = Targets.Apple) {
                native(name = "sample", platforms = setOf(NativePlatform.Darwin)) {
                    links(Native.OpenSslCrypto, Native.OpenSslSsl)
                }
            }
            kotlinCmake(CmakePlatform.Darwin("iphoneos"))
        """.trimIndent())
        fun run() = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withEnvironment(System.getenv() + ("OPENSSL_ROOT_DIR" to prefix.absolutePath))
            .withArguments("iphoneosCMake", ":plain:tasks", "--all", "--configuration-cache", "--stacktrace").build()
        val first = run()
        assertEquals(TaskOutcome.SUCCESS, first.task(":iphoneosCMake")?.outcome)
        assertContains(first.output, "Found OpenSSL")
        assertFalse(first.output.contains("cinteropReaktor"))
        assertFalse(first.output.contains("generateIosArm64NativeDef"))
        assertFalse(first.output.contains("generateIosSimulatorArm64NativeDef"))
        assertTrue(directory.resolve("build/dependeasy/native/iphoneos/libsample.a").isFile)
        val repeated = run()
        assertContains(repeated.output, "Reusing configuration cache")
        assertEquals(TaskOutcome.UP_TO_DATE, repeated.task(":iphoneosCMake")?.outcome)
    }

}
