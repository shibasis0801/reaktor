import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.common.commonCoroutines
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.*
import dev.shibasis.dependeasy.model.Effect
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.model.nativebuild.CMake
import dev.shibasis.dependeasy.model.nativebuild.NativeContract
import dev.shibasis.dependeasy.native.*
import dev.shibasis.dependeasy.native.NativePlatform
import dev.shibasis.dependeasy.process.ProcessTask
import dev.shibasis.dependeasy.toolchain.JavaScriptTools
import dev.shibasis.dependeasy.toolchain.NativeBuildTools
import dev.shibasis.dependeasy.verification.inputLocationProperty
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest

plugins { id("dev.shibasis.dependeasy.library") }


val interopRevision = "2034fe72e0c805a683ba76165660c834f2a8142a"
val interopDirectory = layout.buildDirectory.dir("interop-vectors")
val interopHashes = mapOf(
    "tree-math.json" to "27f04891f56106593b74b674445f01b845e173953770c084deb2f8cf5592e2fc",
    "crypto-basics.json" to "17cfcf89af9f51d0f2aa7af77f6f9ec99376a039214b6d42a6f11646b83e8c29",
    "secret-tree.json" to "08f92e6272452e2c832e32d38e16cf0c4aa28967e47d3842c60bc354c6b67a94",
    "message-protection.json" to "f7c1ae62ce63c3003e526d539c99f2b1444f65ee0a487d3a5667d46867526c45",
    "key-schedule.json" to "05aa9a68bd2538ace72d8c53375984cc728ef62220ebf314df675708546d97a7",
    "psk_secret.json" to "2b534969dba0b65a04b7d790496af5c0ccdb472b3fc4ca25c8c82df3e8523784",
    "tree-validation.json" to "b66a432d93b520623f0640835ed43b9dfc95e116b8be081d81581d7c11e67a37",
    "transcript-hashes.json" to "58046b58fbd98519b4e60953a105f550e4b427e2b140ea67dedcb751260eecb8",
    "welcome.json" to "06be9d5c99817ef2545e4b15b8e73fd9b604685a8e55b59ca168eda98e236502",
    "tree-operations.json" to "9a25f8720714d1256ba2dad8d83a660ba0bae0d33ed15c682b9d74a5d67aad0a",
    "treekem.json" to "d8bbdf78394797f21db7476fd286af6830ebcb18d2e3b2c839fecd4eb11056f8",
    "messages.json" to "b194abe1561995223482dbad51c180146920dc2f637e74d01e07a388308791fb",
    "passive-client-welcome.json" to "92ebb04b67b1aca4290965ae363650921842ceebe275bd79a2733414078d849c",
    "passive-client-handling-commit.json" to "b24949fdf857bf79d511f57504a8bdc7ce3247eb199684745e439c11b1a1da21",
    "passive-client-random.json" to "0095d863e9d316872e237fc708debcd20ba2687ee905a3e831f97dd3e578d3c1"
)
val prepareInteropVectors = tasks.register("prepareInteropVectors") {
    val revision = interopRevision
    val hashes = interopHashes
    val outputDirectory = interopDirectory
    val cacheDirectory = gradle.gradleUserHomeDir.resolve("caches/reaktor/mls-interop-vectors/$revision")
    val sources = listOf(
        "https://raw.githubusercontent.com/mlswg/mls-implementations/$revision/test-vectors",
        "https://cdn.jsdelivr.net/gh/mlswg/mls-implementations@$revision/test-vectors",
    )
    inputs.property("revision", interopRevision)
    inputs.properties(interopHashes)
    outputs.dir(interopDirectory)
    doLast {
        val directory = outputDirectory.get().asFile.apply { mkdirs() }
        val sizeLimit = 8 * 1024 * 1024

        fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

        fun readVerified(file: File, expected: String): ByteArray? {
            if (!file.isFile) return null
            val bytes = try {
                file.inputStream().use { it.readNBytes(sizeLimit + 1) }
            } catch (_: IOException) {
                return null
            }
            return bytes.takeIf { it.size <= sizeLimit && digest(it) == expected }
        }

        fun download(name: String, expected: String): Pair<ByteArray, String> {
            val failures = mutableListOf<String>()
            for (source in sources) {
                val uri = URI("$source/$name")
                try {
                    val connection = uri.toURL().openConnection() as HttpURLConnection
                    connection.connectTimeout = 5_000
                    connection.readTimeout = 30_000
                    val bytes = try {
                        connection.inputStream.use { it.readNBytes(sizeLimit + 1) }
                    } finally {
                        connection.disconnect()
                    }
                    if (bytes.size > sizeLimit) throw IOException("response exceeds the 8 MiB limit")
                    if (digest(bytes) != expected) throw IOException("SHA-256 mismatch")
                    return bytes to uri.host
                } catch (failure: IOException) {
                    failures += "$uri: ${failure.javaClass.simpleName}: ${failure.message}"
                }
            }
            throw GradleException("Could not download MLS reference vector $name\n${failures.joinToString("\n")}")
        }

        fun publish(file: File, bytes: ByteArray, expected: String) {
            val parent = Files.createDirectories(file.parentFile.toPath())
            val temporary = Files.createTempFile(parent, ".${file.name}-", ".tmp")
            try {
                Files.write(temporary, bytes)
                Files.move(temporary, file.toPath(), ATOMIC_MOVE)
            } catch (failure: IOException) {
                if (readVerified(file, expected) == null) throw failure
            } finally {
                Files.deleteIfExists(temporary)
            }
        }

        hashes.forEach { (name, expected) ->
            val destination = directory.resolve(name)
            if (readVerified(destination, expected) != null) return@forEach

            val cachedFile = cacheDirectory.resolve(name)
            val cachedBytes = readVerified(cachedFile, expected)
            val bytes = if (cachedBytes != null) {
                logger.lifecycle("MLS interop vector $name from machine cache")
                cachedBytes
            } else {
                val (downloaded, host) = download(name, expected)
                publish(cachedFile, downloaded, expected)
                logger.lifecycle("MLS interop vector $name downloaded from $host")
                downloaded
            }
            destination.writeBytes(bytes)
        }
    }
}
tasks.matching { it.name == "nativeHostCheck" }.configureEach {
    dependsOn(prepareInteropVectors)
    inputs.dir(interopDirectory)
}

tasks.withType<Test>().configureEach {
    if (name == "jvmTest") {
        dependsOn("hostCMake")
        inputLocationProperty("jna.library.path", layout.buildDirectory.dir("dependeasy/native/host").get().asFile, "*.dylib", "*.so", "*.dll", "*.jnilib")
    }
}

val engineTests = listOf("src/commonTest/cpp/MlsEngineTest.cpp", "src/commonTest/cpp/RsecCapiTest.cpp",
    "src/commonTest/cpp/MlsSnapshotTest.cpp", "src/commonTest/cpp/MlsDurabilityTest.cpp",
    "src/commonTest/cpp/AttachmentTest.cpp", "src/commonTest/cpp/CredentialTest.cpp",
    "src/commonTest/cpp/RsecDurabilityCapiTest.cpp", "src/commonTest/cpp/SealedKeyRingTest.cpp",
    "src/commonTest/cpp/MlsInteropTest.cpp", "cpp/external/mlspp/cmd/interop/src/json_details.cpp")

run {
    val wasmTools = NativeBuildTools.get(project)
    val wasmEmscripten = wasmTools.emscripten
    val wasmSource = file("cpp/wasm")
    val wasmDirectory = layout.buildDirectory.dir("wasm")
    val wasmPath = wasmDirectory.get().asFile.absolutePath
    val wasmResults = layout.buildDirectory.file("dependeasy/checks/wasmCheck.xml")
    val defaultWasmParallelism = maxOf(3, Runtime.getRuntime().availableProcessors() / 2).toString()
    val wasmParallelism = providers.environmentVariable("CMAKE_BUILD_PARALLEL_LEVEL").orElse(defaultWasmParallelism)
    val wasmConfig = wasmSource.resolve("emscripten.config").absolutePath
    val wasmEnvironment = wasmEmscripten.environment.map { it + ("EM_CONFIG" to wasmConfig) }
    val wasmTestSources = engineTests.joinToString(";") { file(it).absolutePath }
    val wasmNode = JavaScriptTools.get(project).node
    val wasmConfigure = tasks.register<ProcessTask>("wasmConfigure") {
        dependsOn(wasmEmscripten.installation, wasmTools.cmake.installation, wasmTools.ninja.installation)
        workingDirectory.set(layout.projectDirectory)
        executable.set(wasmTools.cmake.executable.map { it.asFile.absolutePath })
        arguments.set(listOf("-S", wasmSource.absolutePath, "-B", wasmPath, "-G", "Ninja",
            "-DCMAKE_MAKE_PROGRAM=${wasmTools.ninja.executable.get().asFile.absolutePath}",
            "-DCMAKE_TOOLCHAIN_FILE=${wasmEmscripten.executable.get().asFile.resolveSibling("cmake/Modules/Platform/Emscripten.cmake").absolutePath}",
            "-DCMAKE_BUILD_TYPE=Release", "-DCMAKE_CROSSCOMPILING_EMULATOR=${wasmNode.get().asFile.absolutePath}",
            "-DRSEC_TEST_SOURCES=$wasmTestSources"))
        environment.set(wasmEnvironment)
        toolVersion.set(wasmEmscripten.handle.version)
        sourceFiles.from(wasmSource, "cpp/patches", "cpp/cmake", "src/commonMain/cpp/include/rsec/rsec.h")
        outputFiles.from(wasmDirectory.map { it.file("build.ninja") })
    }
    val wasmBuild = tasks.register<ProcessTask>("wasmBuild") {
        dependsOn(wasmConfigure)
        workingDirectory.set(layout.projectDirectory)
        executable.set(wasmTools.cmake.executable.map { it.asFile.absolutePath })
        arguments.set(wasmParallelism.map { listOf("--build", wasmPath, "--parallel", it) })
        environment.set(wasmEnvironment)
        toolVersion.set(wasmEmscripten.handle.version)
        sourceFiles.from(
            wasmConfigure.map { it.outputFiles },
            fileTree("src/commonMain/cpp"),
            fileTree("src/commonTest/cpp"),
            fileTree(wasmSource),
            fileTree("cpp/patches"),
            fileTree("cpp/cmake"),
            fileTree("cpp/external") { exclude("**/.git/**", "**/build/**") },
        )
        outputFiles.from(wasmDirectory.map { directory ->
            listOf("rsec_tests.js", "rsec_tests.wasm", "rsec_tests_checked.js", "rsec_tests_checked.wasm",
                "rsec_entropy_probe.js", "rsec_entropy_probe.wasm", "rsec_web.mjs", "rsec_web.wasm").map { directory.file(it) }
        })
    }
    val wasmCheck = tasks.register<ProcessTask>("wasmCheck") {
        group = "verification"
        executionEffect.set(Effect.Verify)
        dependsOn(wasmBuild, prepareInteropVectors)
        workingDirectory.set(layout.projectDirectory)
        executable.set(wasmTools.cmake.executable.map { it.asFile.resolveSibling("ctest").absolutePath })
        arguments.set(wasmResults.zip(wasmParallelism) { results, parallel ->
            CMake.tests(wasmPath, results.asFile.absolutePath) + listOf("--parallel", parallel)
        })
        toolVersion.set(wasmTools.cmake.handle.version)
        sourceFiles.from(wasmBuild.map { it.outputFiles }, wasmDirectory.map { it.file("CTestTestfile.cmake") },
            fileTree(wasmSource) { include("*.mjs", "*.cjs") }, interopDirectory)
        outputFiles.from(wasmResults)
        receiptFile.set(layout.buildDirectory.file("dependeasy/checks/wasmCheck.properties"))
    }
    tasks.named("check") { dependsOn(wasmCheck) }
}

library(namespace = "dev.shibasis.reaktor.security", targets = Targets.Android + Targets.Apple + Targets.Jvm + Targets.Web) {
    native(name = "ReaktorSecurity", platforms = setOf(NativePlatform.Android, NativePlatform.Darwin, NativePlatform.Host),
        abis = listOf(NativeAbi.X86, NativeAbi.Arm64, NativeAbi.X86_64)) {
        val json = NativeContract.Project("cpp/external/json", "nlohmann_json::nlohmann_json",
            mapOf("JSON_BuildTests" to "OFF", "JSON_Install" to "OFF"), "nlohmann_json_DIR")
        val boringSsl = NativeContract.Project("cpp/external/boringssl", "crypto",
            mapOf("BUILD_TESTING" to "OFF", "BUILD_SHARED_LIBS" to "OFF"))
        val mls = NativeContract.Project("cpp/external/mlspp", "mlspp",
            mapOf("TESTING" to "OFF", "DISABLE_PQ" to "ON", "REQUIRE_BORINGSSL" to "ON",
                "CMAKE_MODULE_PATH" to project.file("cpp/cmake").absolutePath,
                  "CMAKE_PROJECT_mlspp_INCLUDE_BEFORE" to project.file("cpp/cmake/ApplyMlsSnapshot.cmake").absolutePath))
        val googleTest = NativeContract.Project("cpp/external/googletest", "GTest::gtest_main",
            mapOf("INSTALL_GTEST" to "OFF", "gtest_force_shared_crt" to "ON"), hostOnly = true)
        linkage(NativePlatform.Host, NativeLinkage.Shared)
        links(boringSsl)
        includeDirs("src/commonMain/cpp", "src/commonMain/cpp/include", "src/androidMain/cpp")
        uses(json)
        links(mls)
        tests("rsec_tests", engineTests, googleTest, links = listOf("mls_vectors", "nlohmann_json::nlohmann_json"))
        cacheVendors("mls_vectors", extraSources = listOf("cpp/cmake", "cpp/patches"))
    }
    val resources by webResources()
    val generateBindings by bindings()
    val buildTypeScript by typescript(directory = "ts", configuration = "tsconfig.json", output = "dist", kotlin = listOf(kotlinJsLibrary(Reaktor.Security)))
    appleInterop(packageName = "dev.shibasis.reaktor.security.native", headers = listOf("src/commonMain/cpp/include/rsec/rsec.h"))
    dependencies {
        common {
            commonCoroutines()
            api(Reaktor.Core, Reaktor.Service, Reaktor.GraphRuntime, Reaktor.Actor, Reaktor.Db, Reaktor.Secrets)
        }
        jvm { implementation(Versions.Native.Jna); implementation(Reaktor.Auth) }
        jvmTest { implementation(Reaktor.Auth) }
        web { api(Versions.Kotlin.KarakumRuntime) }
    }
}

extensions.configure<com.android.build.api.dsl.LibraryExtension> {
    defaultConfig { consumerProguardFiles("consumer-rules.pro") }
}

