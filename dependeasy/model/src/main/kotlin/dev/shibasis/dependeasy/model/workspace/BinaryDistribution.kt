package dev.shibasis.dependeasy.model.workspace

import kotlinx.serialization.Serializable

@Serializable
data class BinaryDistributionSpec(
    val repository: String,
    val tag: String = "latest-builds",
    val outputDirectory: String = "binaries",
    val products: List<ProductBinariesSpec> = emptyList(),
) {
    init {
        require(repository.isNotBlank() && '/' in repository) {
            "Binary distribution repository must be in 'owner/repo' format: $repository"
        }
        require(tag.isNotBlank()) { "Binary distribution tag must not be blank" }
        require(outputDirectory.isNotBlank()) { "Binary distribution outputDirectory must not be blank" }
    }
}

@Serializable
data class ProductBinariesSpec(
    val name: String,
    val artifacts: List<BinaryArtifactSpec>,
) {
    init {
        require(name.isNotBlank() && '/' !in name && '\\' !in name) {
            "Product name must be a single path segment: $name"
        }
    }
}

@Serializable
sealed interface BinaryArtifactSpec {
    @Serializable
    data class SingleFile(
        val targetPath: String,
        val sourcePath: String,
        val releaseAssetName: String,
    ) : BinaryArtifactSpec

    @Serializable
    data class GlobFiles(
        val targetDirectory: String,
        val sourceDirectories: List<String>,
        val extension: String,
        val releaseAssetPrefix: String,
    ) : BinaryArtifactSpec

    @Serializable
    data class LatestCandidateFile(
        val targetPath: String,
        val candidatesDirectory: String,
        val directoryPrefix: String,
        val sourceFileName: String,
        val releaseAssetName: String,
    ) : BinaryArtifactSpec

    @Serializable
    data class DirectoryBundle(
        val targetDirectory: String,
        val sourceDirectories: List<String>,
        val releaseArchiveName: String,
    ) : BinaryArtifactSpec
}

@Serializable
data class SyncedBinaryEntry(
    val product: String,
    val targetPath: String,
    val sourcePath: String,
    val bytes: Long,
    val directory: Boolean,
)

@Serializable
data class BinarySyncReport(
    val outputDirectory: String,
    val synced: List<SyncedBinaryEntry>,
    val skippedSources: List<String>,
)

@Serializable
data class BinaryReleaseAsset(
    val name: String,
    val bytes: Long,
    val sha256: String,
    val url: String,
)

@Serializable
data class BinaryReleaseManifest(
    val repo: String,
    val tag: String,
    val commit: String,
    val branch: String,
    val publishedAtUtc: String,
    val assets: List<BinaryReleaseAsset>,
)

@Serializable
data class BinaryReleaseStageReport(
    val manifest: BinaryReleaseManifest,
    val stagedFiles: List<String>,
    val checksumFile: String,
    val manifestFile: String,
    val notesFile: String,
)

@Serializable
data class BinaryRestoreReport(
    val outputDirectory: String,
    val verifiedChecksums: Int,
    val restoredPaths: List<String>,
)
