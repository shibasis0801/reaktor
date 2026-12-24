import dev.shibasis.dependeasy.Versions
import dev.shibasis.dependeasy.android.activityFragment
import dev.shibasis.dependeasy.android.androidCoroutines
import dev.shibasis.dependeasy.android.extensions
import dev.shibasis.dependeasy.android.fbjni
import dev.shibasis.dependeasy.common.commonCoroutines
import dev.shibasis.dependeasy.common.commonLogging
import dev.shibasis.dependeasy.common.commonSerialization
import dev.shibasis.dependeasy.components.library
import dev.shibasis.dependeasy.model.Effect
import dev.shibasis.dependeasy.model.Targets
import dev.shibasis.dependeasy.model.nativebuild.CMake
import dev.shibasis.dependeasy.planes.Plane
import dev.shibasis.dependeasy.planes.ReaktorPlanes
import dev.shibasis.dependeasy.process.ProcessTask
import dev.shibasis.dependeasy.server.serverCoroutines
import dev.shibasis.dependeasy.toolchain.NativeBuildTools
import dev.shibasis.dependeasy.web.pnpm.kotlinWrappers
import dev.shibasis.dependeasy.web.pnpm.webCoroutines
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

plugins { id("dev.shibasis.dependeasy.library") }

library(namespace = "dev.shibasis.reaktor.core", targets = Targets.All) {
    val packageSources by webPackage(".")
    val buildCoreTypeScript by typescript(configuration = "js/tsconfig.json", output = "js/dist", kotlinConsumer = true)
    val verifyOriginBoundary by boundary(
        modules = ReaktorPlanes.modules.filter { it.plane != Plane.Origin }.map { it.module },
        reason = "Origin primitives cannot depend on higher Reaktor planes",
    )
    dependencies {
        common {
            commonLogging()
            commonCoroutines()
            commonSerialization()
            api(Versions.Kotlin.DateTime)
            api(Versions.Kotlin.AtomicFu)
            api(Versions.Kotlin.ImmutableCollections)
        }
        web {
            npm("reaktor-core", projectDir)
            kotlinWrappers()
            webCoroutines()
        }
        android {
            activityFragment()
            androidCoroutines()
            fbjni()
            extensions()
        }
        jvm {
            serverCoroutines()
        }
    }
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
    val directory = layout.buildDirectory.dir("native/core")
    val path = directory.get().asFile.absolutePath
    val library = directory.map { it.file(System.mapLibraryName("reaktor_core")) }
    val vectors = file("parity/vectors.txt")
    val results = layout.buildDirectory.file("dependeasy/checks/coreNativeCheck.xml")
    val configure = tasks.register<ProcessTask>("coreNativeConfigure") {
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
    val build = tasks.register<ProcessTask>("coreNativeBuild") {
        dependsOn(configure)
        workingDirectory.set(layout.projectDirectory)
        executable.set(cmake)
        arguments.set(listOf("--build", path))
        toolVersion.set(tools.cmake.handle.version)
        sourceFiles.from(source, "src/commonTest/cpp")
        outputFiles.from(library)
    }
    val check = tasks.register<ProcessTask>("coreNativeCheck") {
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
        systemProperty("reaktor.core.library", library.get().asFile.absolutePath)
        systemProperty("reaktor.core.vectors", vectors.absolutePath)
    }
}
