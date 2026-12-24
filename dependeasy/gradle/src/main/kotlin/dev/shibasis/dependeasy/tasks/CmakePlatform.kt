package dev.shibasis.dependeasy.tasks

import dev.shibasis.dependeasy.toolchain.buildHost
import dev.shibasis.dependeasy.Versions
import org.gradle.api.Project
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters

abstract class FileSha256ValueSource : ValueSource<String, FileSha256ValueSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        val filePath: Property<String>
    }

    override fun obtain(): String {
        val bytes = java.io.File(parameters.filePath.get()).readBytes()
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }
}

sealed class CmakePlatform(val variant: String, val generator: String, val taskPrefix: String) {
    abstract fun settings(project: Project): Provider<Map<String, String>>
    fun flags(project: Project): Provider<List<String>> = settings(project).map { values -> values.map { (key, value) -> "-D$key=$value" } }
    open fun identity(project: Project): Provider<String> {
        val tools = dev.shibasis.dependeasy.toolchain.NativeBuildTools.get(project)
        return project.provider { "cmake ${tools.cmake.handle.version} / ninja ${tools.ninja.handle.version}" }
    }
    class Darwin(val sdk: String) : CmakePlatform(sdk, "Ninja", sdk) {
        override fun settings(project: Project): Provider<Map<String, String>> = appleSettings(project, sdk, Versions.SDK.targetDarwin, "iOS")
    }
    class Host : CmakePlatform("host", "Ninja", "host") {
        override fun settings(project: Project): Provider<Map<String, String>> = if(project.buildHost.mac)
            appleSettings(project, "macosx", Versions.SDK.targetMacos, "Darwin")
        else project.provider { mapOf("CMAKE_BUILD_TYPE" to "Release") }
    }
    class Wasm : CmakePlatform("wasm", "Ninja", "wasm") {
        override fun identity(project: Project): Provider<String> {
            val emscripten = dev.shibasis.dependeasy.toolchain.NativeBuildTools.get(project).emscripten.handle.version
            return super.identity(project).map { "$it / emscripten $emscripten" }
        }
        override fun settings(project: Project): Provider<Map<String, String>> {
            val emscripten = dev.shibasis.dependeasy.toolchain.NativeBuildTools.get(project).emscripten
            return emscripten.executable.map { emcc ->
                val toolchainFile = emcc.asFile.parentFile.resolve("cmake/Modules/Platform/Emscripten.cmake")
                mapOf(
                    "CMAKE_TOOLCHAIN_FILE" to toolchainFile.absolutePath,
                    "CMAKE_BUILD_TYPE" to "Release",
                    "CMAKE_CROSSCOMPILING" to "ON",
                    "EMSCRIPTEN" to "1",
                )
            }
        }
    }
    class Android(val abi: String, val ndkDir: String, val cmakePath: String, val ninjaPath: String,
        val minSdk: Int = Versions.SDK.minSdk, val stl: String = "c++_shared") : CmakePlatform("android/$abi", "Ninja", "android_$abi") {
        override fun identity(project: Project): Provider<String> = super.identity(project)
            .zip(project.providers.fileContents(project.objects.fileProperty().fileValue(java.io.File(ndkDir, "source.properties"))).asText) { cmake, ndk -> "$cmake / ${ndk.trim()}" }
        override fun settings(project: Project): Provider<Map<String, String>> = project.provider { mapOf(
            "CMAKE_TOOLCHAIN_FILE" to "$ndkDir/build/cmake/android.toolchain.cmake", "ANDROID_ABI" to abi,
            "ANDROID_STL" to stl, "CMAKE_BUILD_TYPE" to "Release", "ANDROID_PLATFORM" to "android-$minSdk", "ANDROID" to "true") }
    }
    companion object {
        private fun appleSettings(project: Project, sdk: String, minimum: String, system: String): Provider<Map<String, String>> {
            fun output(vararg arguments: String) = project.providers.exec { commandLine("/usr/bin/xcrun", "--sdk", sdk, *arguments) }.standardOutput.asText.map { it.trim() }
            val sdkPath = output("--show-sdk-path")
            val sdkMetadataHash = project.providers.of(FileSha256ValueSource::class.java) {
                parameters.filePath.set(sdkPath.map { java.io.File(it, "SDKSettings.plist").absolutePath })
            }
            return output("--find", "clang").zip(output("--find", "clang++")) { c, cpp -> mapOf("CMAKE_C_COMPILER" to c, "CMAKE_CXX_COMPILER" to cpp) }
                .zip(sdkPath.zip(sdkMetadataHash) { path, hash ->
                    mapOf("CMAKE_OSX_SYSROOT" to path, "DEPE_SDK_METADATA_SHA256" to hash)
                }) { compilers, sdkValues -> compilers + sdkValues }
                .zip(output("--show-sdk-version")) { values, version -> values + mapOf(
                    "CMAKE_BUILD_TYPE" to "Release", "CMAKE_SYSTEM_NAME" to system, "CMAKE_OSX_DEPLOYMENT_TARGET" to minimum,
                    "CMAKE_OSX_ARCHITECTURES" to "arm64", "CMAKE_POSITION_INDEPENDENT_CODE" to "ON", "DEPE_SDK_VERSION" to version,
                    "sdk" to sdk, "iOS" to (system == "iOS").toString(), "CMAKE_XCODE_ATTRIBUTE_CODE_SIGNING_ALLOWED" to "NO",
                    "CMAKE_XCODE_ATTRIBUTE_CODE_SIGNING_REQUIRED" to "NO", "CMAKE_XCODE_ATTRIBUTE_DEVELOPMENT_TEAM" to "") }
        }
    }
}
