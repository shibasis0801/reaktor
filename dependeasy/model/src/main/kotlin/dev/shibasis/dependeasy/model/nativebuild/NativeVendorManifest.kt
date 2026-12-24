package dev.shibasis.dependeasy.model.nativebuild

import dev.shibasis.dependeasy.model.BuildModelReader
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
data class NativeVendorManifest(
    val schema: Int = 1,
    val libraries: List<NativeContract.Library> = emptyList(),
) {
    companion object {
        const val FileName = "vendor-manifest.json"
        const val BundleToken = "@BUNDLE@"
        const val ProjectToken = "@PROJECT@"

        fun read(manifestFile: File, projectDir: File): List<NativeContract.Library> {
            val bundleDir = manifestFile.parentFile.absolutePath
            val projectRoot = projectDir.absolutePath
            val parsed = BuildModelReader.json.decodeFromString<NativeVendorManifest>(manifestFile.readText())
            require(parsed.schema == 1) { "Unsupported native vendor manifest schema: ${parsed.schema}" }
            fun expand(value: String): String = value
                .replace(BundleToken, bundleDir)
                .replace(ProjectToken, projectRoot)
            return parsed.libraries.map { library ->
                library.copy(
                    artifact = expand(library.artifact),
                    includes = library.includes.map(::expand),
                    definitions = library.definitions.map(::expand),
                    compileOptions = library.compileOptions.map(::expand),
                )
            }
        }
    }
}
