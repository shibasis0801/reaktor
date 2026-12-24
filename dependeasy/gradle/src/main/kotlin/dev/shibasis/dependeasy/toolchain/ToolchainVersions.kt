package dev.shibasis.dependeasy.toolchain

object ToolchainVersions {
    const val Java = GradlePlugins.CompilerJava
    const val AndroidJava = 21
    const val SpringBoot = GradlePlugins.SpringBoot
    const val BuildpackBuilder = "paketobuildpacks/builder-jammy-tiny@sha256:7600077e3393bf218197414f2f8e71be64ad39c21d4a74cc9335c99f0073ae35"
    const val BuildpackRunImage = "paketobuildpacks/run-jammy-tiny@sha256:bf4c013dbc9e6c0e064b79f750af5494df55d0d74c9f9fdd76d59167825458b9"

    const val Kotlin = GradlePlugins.Kotlin
    // IntelliJ IDEA 2026.3's Android plugin supports the 9.3 series; Android Studio 2026.2.2 ships 9.5.
    const val Agp = GradlePlugins.Agp
    const val Compose = GradlePlugins.Compose
    const val ComposeMaterial3 = "1.13.0"
    const val Ksp = GradlePlugins.Ksp
    const val Crashlytics = GradlePlugins.Crashlytics
    const val GoogleServices = GradlePlugins.GoogleServices
    const val SqlDelight = GradlePlugins.SqlDelight
    const val SnakeYaml = BuildLibraries.SnakeYaml
    const val KotlinBenchmark = GradlePlugins.KotlinBenchmark
    val HostPaths = mapOf(
        "OPENSSL_ROOT_DIR" to listOf("/opt/homebrew/opt/openssl", "/usr/local/opt/openssl"),
        "ASPROF_LIB" to listOf("/opt/homebrew/lib/libasyncProfiler.dylib", "/usr/local/lib/libasyncProfiler.dylib", "~/.local/lib/libasyncProfiler.dylib"),
        "ASPROF_JAR" to listOf("/opt/homebrew/opt/async-profiler/libexec/async-profiler.jar", "/usr/local/opt/async-profiler/libexec/async-profiler.jar"),
    )
    const val AsyncProfiler = "4.3"
    const val Jmh = "1.37"
    const val Gradle = "9.9.3"

    const val AndroidCompileSdk = 37
    const val AndroidCompileSdkMinor = 1
    const val AndroidSdkPlatform = "$AndroidCompileSdk.$AndroidCompileSdkMinor"
    const val AndroidBuildTools = "37.0.0"
    const val Ndk = "30.0.16248370"
    const val Cmake = "4.0.3"
    const val Ninja = "1.13.1"
    const val Emscripten = "7.0.1"
    const val EmscriptenRelease = "9146b21a8350e85c9934cf570f7a6ceb7470623b"
    const val Python = "3.13.18"
    const val PythonRelease = "20261124"
    const val CppStandard = "23"
    const val HermesAndroid = "260318099.0.8"
    const val HermesRevision = "d864d3f09d10e8aebe429715eeed5a4d7edf114d"

    const val SwiftLanguage = "6"
    const val Swift = "6.3"
    const val SwiftRecommended = "6.4"

    const val TypeScript = "7.0.2"
    const val TypeScriptApi = "6.0.3"
    const val Karakum = "1.0.0-alpha.112"
    const val Node = "24.21.0"
    const val NodeMinimum = "22.12.0"
    const val Pnpm = "12.10.1"

    const val Copybara = "20261116"
    const val Gitleaks = "8.30.1"
    const val GitFilterRepo = "2.47.0"

    const val Lean = "4.36.0"
    const val TlaPlus = "2.19"
}
