package dev.shibasis.dependeasy

import dev.shibasis.dependeasy.model.BuildModelReader
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UniversalTargetsTest {
    @TempDir
    lateinit var directory: File

    private fun write(path: String, content: String) = directory.resolve(path).apply {
        parentFile.mkdirs()
        writeText(content.trimIndent())
    }

    private fun run(vararg tasks: String) = gradleRunner()
        .withProjectDir(directory)
        .withPluginClasspath()
        .withArguments(*tasks, "--configuration-cache", "--no-watch-fs", "--stacktrace")
        .forwardOutput()
        .build()

    @Test
    fun `universal multiplatform library wires wasm, apple, desktop, android native, swift export, and wasm cmake`() {
        write("settings.gradle.kts", """rootProject.name = "universalFixture"; include("runtime", "nativeWasm")""")
        write("build.gradle.kts", """plugins { id("dev.shibasis.dependeasy.workspace") }""")
        write("runtime/build.gradle.kts", """
            import dev.shibasis.dependeasy.components.library
            import dev.shibasis.dependeasy.model.Targets
            import dev.shibasis.dependeasy.model.testing.Suite
            import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
            import org.jetbrains.kotlin.gradle.plugin.mpp.Executable
            import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

            plugins { id("dev.shibasis.dependeasy.multiplatform-library") }
            repositories { mavenCentral() }

            library(namespace = "dev.fixture.runtime", targets = Targets.UniversalNonAndroid) {
                wasmJs(module = "fixture-wasm", browser = true, nodejs = true)
                wasmWasi(nodejs = true, wasmtime = false)
                swiftExport(moduleName = "FixtureRuntime", flattenPackage = "dev.fixture.runtime")
                nativeExecutable(baseName = "fixture-cli", entryPoint = "dev.fixture.main", targets = Targets.ServerNative)
                sources(directory = "src/posixShared/kotlin", targets = Targets.Macos + Targets.Linux)
                val wasmJsTests by tests(Suite.WasmJs)
                val wasmWasiTests by tests(Suite.WasmWasi)
                val nativeHostTests by tests(Suite.NativeHost)
                dependencies {
                    wasmJs { implementation("dev.fixture:wasm-js:1") }
                    wasmWasi { implementation("dev.fixture:wasm-wasi:1") }
                    wasm { implementation("dev.fixture:wasm-shared:1") }
                    macos { implementation("dev.fixture:macos:1") }
                    watchos { implementation("dev.fixture:watchos:1") }
                    tvos { implementation("dev.fixture:tvos:1") }
                    linux { implementation("dev.fixture:linux:1") }
                    windows { implementation("dev.fixture:windows:1") }
                    androidNative { implementation("dev.fixture:android-native:1") }
                    native { implementation("dev.fixture:native-shared:1") }
                    appleAll { implementation("dev.fixture:apple-shared:1") }
                }
            }

            val kmp = extensions.getByType<KotlinMultiplatformExtension>()
            val targetNames = kmp.targets.names.toSet()
            val executableTargets = kmp.targets.withType(KotlinNativeTarget::class.java)
                .filter { target -> target.binaries.withType(Executable::class.java).any { it.baseName == "fixture-cli" } }
                .map { it.name }
                .toSet()
            val macosDirs = kmp.sourceSets.getByName("macosMain").kotlin.srcDirs.map { it.invariantSeparatorsPath }
            val linuxDirs = kmp.sourceSets.getByName("linuxMain").kotlin.srcDirs.map { it.invariantSeparatorsPath }
            val windowsDirs = kmp.sourceSets.getByName("mingwMain").kotlin.srcDirs.map { it.invariantSeparatorsPath }
            val swiftExportModule = kmp.swiftExport.moduleName.orNull.orEmpty()
            val declaredDeps = listOf(
                "wasmJsMainImplementation",
                "wasmWasiMainImplementation",
                "macosMainImplementation",
                "watchosMainImplementation",
                "tvosMainImplementation",
                "linuxMainImplementation",
                "mingwMainImplementation",
                "androidNativeMainImplementation",
                "nativeMainImplementation",
                "appleMainImplementation",
            ).associateWith { name ->
                configurations.getByName(name).dependencies.map { it.group + ":" + it.name }
            }

            tasks.register("probe") {
                inputs.property("targets", targetNames.sorted())
                inputs.property("executableTargets", executableTargets.sorted())
                inputs.property("macosDirs", macosDirs)
                inputs.property("linuxDirs", linuxDirs)
                inputs.property("windowsDirs", windowsDirs)
                inputs.property("swiftExportModule", swiftExportModule)
                inputs.property("declaredDeps", declaredDeps)
                doLast {
                    val expectedTargets = setOf(
                        "metadata", "jvm", "js", "wasmJs", "wasmWasi",
                        "iosArm64", "iosSimulatorArm64",
                        "macosArm64",
                        "watchosArm64", "watchosDeviceArm64", "watchosSimulatorArm64",
                        "tvosArm64", "tvosSimulatorArm64",
                        "linuxX64", "linuxArm64",
                        "mingwX64",
                        "androidNativeArm64", "androidNativeX64", "androidNativeArm32", "androidNativeX86",
                    )
                    check((inputs.properties["targets"] as List<*>).toSet() == expectedTargets) {
                        "Unexpected targets: " + inputs.properties["targets"]
                    }
                    check((inputs.properties["executableTargets"] as List<*>).toSet() == setOf("macosArm64", "linuxX64", "linuxArm64"))
                    check((inputs.properties["macosDirs"] as List<*>).any { it.toString().endsWith("/src/posixShared/kotlin") })
                    check((inputs.properties["linuxDirs"] as List<*>).any { it.toString().endsWith("/src/posixShared/kotlin") })
                    check((inputs.properties["windowsDirs"] as List<*>).none { it.toString().endsWith("/src/posixShared/kotlin") })
                    check(inputs.properties["swiftExportModule"] == "FixtureRuntime")
                    val deps = inputs.properties["declaredDeps"] as Map<*, *>
                    check((deps["wasmJsMainImplementation"] as List<*>).containsAll(listOf("dev.fixture:wasm-js", "dev.fixture:wasm-shared")))
                    check((deps["wasmWasiMainImplementation"] as List<*>).containsAll(listOf("dev.fixture:wasm-wasi", "dev.fixture:wasm-shared")))
                    check((deps["macosMainImplementation"] as List<*>).contains("dev.fixture:macos"))
                    check((deps["watchosMainImplementation"] as List<*>).contains("dev.fixture:watchos"))
                    check((deps["tvosMainImplementation"] as List<*>).contains("dev.fixture:tvos"))
                    check((deps["linuxMainImplementation"] as List<*>).contains("dev.fixture:linux"))
                    check((deps["mingwMainImplementation"] as List<*>).contains("dev.fixture:windows"))
                    check((deps["androidNativeMainImplementation"] as List<*>).contains("dev.fixture:android-native"))
                    check((deps["nativeMainImplementation"] as List<*>).contains("dev.fixture:native-shared"))
                    check((deps["appleMainImplementation"] as List<*>).contains("dev.fixture:apple-shared"))
                }
            }
        """)
        write("nativeWasm/CMakeLists.txt", """
            cmake_minimum_required(VERSION 3.22)
            project(fixture_wasm LANGUAGES CXX)
            add_library(fixture_wasm STATIC src/core.cpp)
        """)
        write("nativeWasm/src/core.cpp", "extern \"C\" int fixture_add(int a, int b) { return a + b; }\n")
        write("nativeWasm/build.gradle.kts", """
            import dev.shibasis.dependeasy.components.library
            import dev.shibasis.dependeasy.model.Targets
            import dev.shibasis.dependeasy.native.NativePlatform
            import dev.shibasis.dependeasy.tasks.KotlinCMakeTask

            plugins { id("dev.shibasis.dependeasy.multiplatform-library") }
            repositories { mavenCentral() }

            library(namespace = "dev.fixture.nativewasm", targets = Targets.Jvm + Targets.WasmJs) {
                native("fixture_wasm", platforms = setOf(NativePlatform.Host, NativePlatform.Wasm))
            }

            val wasmTask = tasks.named<KotlinCMakeTask>("wasmCMake").get()
            tasks.register("probeWasmCmake") {
                inputs.property("wasmContract", wasmTask.nativeContract)
                inputs.property("wasmToolVersion", wasmTask.toolVersion)
                doLast {
                    val contract = inputs.properties["wasmContract"].toString()
                    check("Emscripten.cmake" in contract) { "Missing Emscripten toolchain in contract: " + contract }
                    check("EMSCRIPTEN" in contract) { "Missing EMSCRIPTEN define in contract: " + contract }
                    check("emscripten" in inputs.properties["wasmToolVersion"].toString())
                }
            }
        """)

        run(":runtime:probe", ":nativeWasm:probeWasmCmake")
        run("exportBuildModel")
        val model = BuildModelReader.read(directory)
        val runtimeOutputs = model.nodes.filter { it.id.project == ":runtime" }.map { it.id.name }.toSet()
        assertTrue("outputVerificationResultsWasmJs" in runtimeOutputs, runtimeOutputs.toString())
        assertTrue("outputVerificationResultsWasmWasi" in runtimeOutputs, runtimeOutputs.toString())
        assertTrue("outputVerificationResultsKotlinNative" in runtimeOutputs, runtimeOutputs.toString())
        val wasmOutputs = model.nodes.filter { it.id.project == ":nativeWasm" }.map { it.id.name }.toSet()
        assertTrue("wasmCMake" in wasmOutputs, wasmOutputs.toString())
        assertTrue("outputWasmNativeLibrary" in wasmOutputs, wasmOutputs.toString())
        assertEquals(1, model.nodes.count { it.id.project == ":nativeWasm" && it.id.name == "wasmCMake" })
        assertContains(run("exportBuildModel").output, "Reusing configuration cache")
    }
}
