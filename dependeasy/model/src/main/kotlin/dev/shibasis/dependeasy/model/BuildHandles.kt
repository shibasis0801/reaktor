package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.testing.K6
import dev.shibasis.dependeasy.model.testing.Karate
import dev.shibasis.dependeasy.model.web.Pnpm
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.Serializable as JavaSerializable

@Serializable
data class BuildHandle(val name: String, val group: String, val module: String = name) : JavaSerializable {
    val coordinate get() = "$group:$module"
}

@Serializable
data class ModuleHandle(val build: BuildHandle, val name: String, val group: String = build.group) : JavaSerializable {
    val path get() = ":$name"
    val coordinate get() = "$group:$name"
}

enum class Workspace { Verify, Build, Android, Apple, Web, Deploy }
enum class Build { Debug, Release }
enum class Apple { IosArm64, IosSimulatorArm64 }
enum class Verification {
    Jvm,
    AndroidUnit,
    JavaScript,
    WasmJs,
    WasmWasi,
    KotlinNative,
    TypeScript,
    InteropTypeScript,
    InteropHost,
    NativeHost,
    WebBridge,
    Hangar,
    Window,
    KernelBoundary,
    Plugin,
}
enum class OutputKind(val family: String, val platform: HostPlatform = HostPlatform.Portable) {
    GeneratedContract("metadata"), KotlinJsLibrary("web"), KotlinJsPackageMetadata("metadata"), WebResources("web"), JavaScriptPackage("web"), AppleXcodeFramework("apple", HostPlatform.Macos), AppleFramework("apple", HostPlatform.Macos), AndroidApk("android"),
    AndroidBundle("android"), AndroidLibrary("android"), AndroidInstrumentedTests("android"),
    JvmLibrary("jvm"), JvmDistribution("jvm"), ServerArchive("jvm"), WorkerBundle("web"), VerificationResults("verification"),
    ModuleBuild("verification"), NativeLibrary("apple", HostPlatform.Macos), WasmNativeLibrary("web"), AppleCompilation("apple", HostPlatform.Macos),
    DatabaseMigration("database"), BrowserBundle("web"), JavaScriptInstallation("web"), JavaScriptRuntime("web"), PublishedModules("publication"), WorkspaceCompletion("verification"), DeclaredBuildModel("verification")
}
enum class Publication { Local, Remote }
@Serializable enum class Runner {
    @SerialName("gradle") Gradle,
    @SerialName("pnpm") Pnpm,
    @SerialName("fastlane") Fastlane,
    @SerialName("browser") Browser,
    @SerialName("k6") K6,
    @SerialName("karate") Karate, @SerialName("shell") Shell,
}
@Serializable @JvmInline value class Environment(val name: String) : JavaSerializable
@Serializable data class WorkerRef(val name: String, val directory: String) : JavaSerializable
@Serializable @JvmInline value class ServiceRef(val name: String) : JavaSerializable
@Serializable data class LaneHandle(val platform: String, val name: String) : JavaSerializable
@Serializable data class PackageScript(val name: String, val directory: String = ".") : JavaSerializable
@Serializable sealed interface ExternalCall {
    @Serializable data class Fastlane(val lane: LaneHandle) : ExternalCall
    @Serializable data class Package(val script: PackageScript) : ExternalCall
    @Serializable data class BashScript(val path: String) : ExternalCall
}
object IosLane {
    val BuildDebug = LaneHandle("ios", "build_debug")
    val BuildRelease = LaneHandle("ios", "build_release")
    val Firebase = LaneHandle("ios", "firebase")
    val TestflightInternal = LaneHandle("ios", "testflight_internal")
    val TestflightExternal = LaneHandle("ios", "testflight_external")
    val AppStoreCandidate = LaneHandle("ios", "appstore_candidate")
}
object AndroidLane {
    val BuildRelease = LaneHandle("android", "build_release")
    val Firebase = LaneHandle("android", "firebase")
    val PlayInternal = LaneHandle("android", "play_internal")
    val PlayProduction = LaneHandle("android", "play_production")
}
object ReleaseLane {
    val Firebase = LaneHandle("", "release_firebase")
    val Internal = LaneHandle("", "release_internal")
}

data class ToolHandle(val name: String, val version: String) : JavaSerializable

@Serializable
@JvmInline
value class CompilationRef(val name: String) : JavaSerializable {
    companion object {
        val Main = CompilationRef("main")
        val Test = CompilationRef("test")
    }
}

@Serializable
@JvmInline
value class SourceSetRef(val name: String) : JavaSerializable {
    companion object {
        val Main = SourceSetRef("main")
        val CommonMain = SourceSetRef("commonMain")
        val Test = SourceSetRef("test")
    }
}

@Serializable
@JvmInline
value class ConfigurationRef(val name: String) : JavaSerializable {
    companion object {
        val JvmRuntimeClasspath = ConfigurationRef("jvmRuntimeClasspath")
        val RuntimeClasspath = ConfigurationRef("runtimeClasspath")
        val JavaScriptCompileClasspath = ConfigurationRef("jsCompileClasspath")
    }
}
