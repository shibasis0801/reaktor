import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.handles.Reaktor
import dev.shibasis.dependeasy.model.Effect
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.model.nativebuild.CMake
import dev.shibasis.dependeasy.model.testing.Suite
import dev.shibasis.dependeasy.model.testing.TestEnvironment
import dev.shibasis.dependeasy.process.ProcessTask
import dev.shibasis.dependeasy.toolchain.NativeBuildTools
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.state", targets = Targets.All) {
    dependencies {
        common {
            api(Reaktor.Core, Reaktor.V3)
        }
        commonTest { implementation(Versions.Kotlin.CoroutinesTest) }
    }
    val unit by tests(Suite.Jvm)
    val node by tests(Suite.JavaScript, environment = TestEnvironment(caseTimeoutMillis = 120_000))
}

extensions.configure<KotlinMultiplatformExtension> {
    sourceSets.matching { it.name in setOf("androidMain", "iosMain", "jsMain") }.configureEach {
        kotlin.srcDir("src/portableMain/kotlin")
    }
}

run {
    val tools = NativeBuildTools.get(project)
    val cmake = tools.cmake.executable.map { it.asFile.absolutePath }
    val source = file("src/commonMain/cpp")
    val directory = layout.buildDirectory.dir("native/state")
    val path = directory.get().asFile.absolutePath
    val library = directory.map { it.file(System.mapLibraryName("reaktor_state")) }
    val vectors = file("parity/vectors.txt")
    val results = layout.buildDirectory.file("dependeasy/checks/stateNativeCheck.xml")
    val configure = tasks.register<ProcessTask>("stateNativeConfigure") {
        dependsOn(tools.cmake.installation, tools.ninja.installation)
        workingDirectory.set(layout.projectDirectory)
        executable.set(cmake)
        arguments.set(listOf("-S", source.absolutePath, "-B", path, "-G", "Ninja",
            "-DCMAKE_MAKE_PROGRAM=${tools.ninja.executable.get().asFile.absolutePath}",
            "-DCMAKE_BUILD_TYPE=RelWithDebInfo", "-DBUILD_TESTING=ON"))
        toolVersion.set(tools.cmake.handle.version)
        sourceFiles.from(source.resolve("CMakeLists.txt"))
        outputFiles.from(directory.map { it.file("build.ninja") })
    }
    val build = tasks.register<ProcessTask>("stateNativeBuild") {
        dependsOn(configure)
        workingDirectory.set(layout.projectDirectory)
        executable.set(cmake)
        arguments.set(listOf("--build", path))
        toolVersion.set(tools.cmake.handle.version)
        sourceFiles.from(source, "src/commonTest/cpp")
        outputFiles.from(library)
    }
    val check = tasks.register<ProcessTask>("stateNativeCheck") {
        group = "verification"
        executionEffect.set(Effect.Verify)
        dependsOn(build)
        workingDirectory.set(layout.projectDirectory)
        executable.set(tools.cmake.executable.map { it.asFile.resolveSibling("ctest").absolutePath })
        arguments.set(results.map { CMake.tests(path, it.asFile.absolutePath) })
        toolVersion.set(tools.cmake.handle.version)
        sourceFiles.from(build.map { it.outputFiles }, vectors)
        outputFiles.from(results)
    }
    tasks.withType<Test>().matching { it.name == "jvmTest" }.configureEach {
        dependsOn(check)
        inputs.file(library)
        inputs.file(vectors)
        jvmArgs("--enable-native-access=ALL-UNNAMED")
        systemProperty("reaktor.state.library", library.get().asFile.absolutePath)
        systemProperty("reaktor.state.vectors", vectors.absolutePath)
    }
}

val proofRoot = layout.projectDirectory.dir("../../formal")
extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
    sourceSets.named("jvmTest") { kotlin.srcDir(proofRoot.dir("jvm")) }
}

tasks.withType<Test>().configureEach {
    inputs.file(proofRoot.file("vectors/reaktor-state.json"))
    inputs.file(proofRoot.file("traces/reaktor-state.jsonl"))
    systemProperty("formal.root", proofRoot.asFile.absolutePath)
    systemProperty("formal.output", layout.buildDirectory.dir("formal").get().asFile.absolutePath)
}
