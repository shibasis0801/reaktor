package dev.shibasis.dependeasy.distribution

import dev.shibasis.dependeasy.handles.NodeHandle
import dev.shibasis.dependeasy.handles.node
import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.SourceSite
import dev.shibasis.dependeasy.model.workspace.BinaryArtifactSpec
import dev.shibasis.dependeasy.model.workspace.BinaryDistributionSpec
import dev.shibasis.dependeasy.model.workspace.ProductBinariesSpec
import dev.shibasis.dependeasy.workspace.BuildWorkspace
import dev.shibasis.dependeasy.workspace.WorkspaceDsl
import dev.shibasis.dependeasy.workspace.declarationSite
import kotlinx.serialization.encodeToString
import org.gradle.api.Project
import org.gradle.kotlin.dsl.register

data class BinaryDistributionNodes(
    val sync: NodeHandle,
    val publish: NodeHandle,
    val download: NodeHandle,
)

@WorkspaceDsl
class BinaryDistributionScope internal constructor() {
    var repository: String = ""
    var tag: String = "latest-builds"
    var directory: String = "binaries"
    private val products = mutableListOf<ProductBinariesSpec>()

    fun product(name: String, configure: ProductBinariesScope.() -> Unit) {
        val scope = ProductBinariesScope(name).apply(configure)
        products += scope.build()
    }

    internal fun build(): BinaryDistributionSpec = BinaryDistributionSpec(
        repository = repository,
        tag = tag,
        outputDirectory = directory,
        products = products.toList(),
    )
}

@WorkspaceDsl
class ProductBinariesScope internal constructor(private val productName: String) {
    private val artifacts = mutableListOf<BinaryArtifactSpec>()

    fun file(
        targetPath: String,
        sourcePath: String,
        releaseAssetName: String = targetPath.substringAfterLast('/'),
    ) {
        artifacts += BinaryArtifactSpec.SingleFile(targetPath, sourcePath, releaseAssetName)
    }

    fun glob(
        targetDirectory: String,
        vararg sourceDirectories: String,
        extension: String,
        releaseAssetPrefix: String = "$productName-",
    ) {
        require(sourceDirectories.isNotEmpty()) { "glob requires at least one source directory" }
        artifacts += BinaryArtifactSpec.GlobFiles(targetDirectory, sourceDirectories.toList(), extension, releaseAssetPrefix)
    }

    fun latestCandidate(
        targetPath: String,
        candidatesDirectory: String,
        prefix: String,
        fileName: String,
        releaseAssetName: String = targetPath.substringAfterLast('/'),
    ) {
        artifacts += BinaryArtifactSpec.LatestCandidateFile(
            targetPath = targetPath,
            candidatesDirectory = candidatesDirectory,
            directoryPrefix = prefix,
            sourceFileName = fileName,
            releaseAssetName = releaseAssetName,
        )
    }

    fun web(
        targetDirectory: String = "web",
        vararg sourceDirectories: String,
        releaseArchiveName: String = "$productName-web.tar.gz",
    ) {
        require(sourceDirectories.isNotEmpty()) { "web requires at least one source directory" }
        artifacts += BinaryArtifactSpec.DirectoryBundle(targetDirectory, sourceDirectories.toList(), releaseArchiveName)
    }

    internal fun build(): ProductBinariesSpec = ProductBinariesSpec(productName, artifacts.toList())
}

internal fun Project.registerBinaryDistribution(
    workspace: BuildWorkspace,
    configure: BinaryDistributionScope.() -> Unit,
): BinaryDistributionNodes {
    require(this == rootProject) { "Declare workspace binaries at the root project" }
    val spec = BinaryDistributionScope().apply(configure).build()
    val encodedSpec = BuildModelReader.json.encodeToString(spec)
    val site = declarationSite()

    val sync = tasks.register<SyncBinariesTask>("syncBinaries") {
        workingDirectory.set(layout.projectDirectory)
        specification.set(encodedSpec)
        reportFile.set(layout.buildDirectory.file("dependeasy/binaries/sync-report.json"))
        site?.let { extensions.add(SourceSite::class.java, "dependeasyDeclaration", it) }
    }
    val publish = tasks.register<PublishBinariesTask>("publishBinaries") {
        workingDirectory.set(layout.projectDirectory)
        specification.set(encodedSpec)
        manifestReportFile.set(layout.buildDirectory.file("dependeasy/binaries/release-manifest.json"))
        site?.let { extensions.add(SourceSite::class.java, "dependeasyDeclaration", it) }
    }
    val download = tasks.register<DownloadBinariesTask>("downloadBinaries") {
        workingDirectory.set(layout.projectDirectory)
        specification.set(encodedSpec)
        reportFile.set(layout.buildDirectory.file("dependeasy/binaries/download-report.json"))
        site?.let { extensions.add(SourceSite::class.java, "dependeasyDeclaration", it) }
    }

    val syncNode = node(sync).also { workspace.reference(this, sync, null) }
    val publishNode = node(publish).also { workspace.reference(this, publish, null) }
    val downloadNode = node(download).also { workspace.reference(this, download, null) }
    return BinaryDistributionNodes(syncNode, publishNode, downloadNode)
}
