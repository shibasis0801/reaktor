package dev.shibasis.dependeasy.model.workspace

import dev.shibasis.dependeasy.model.BuildModelReader
import kotlinx.serialization.encodeToString
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object BinaryDistributionKernel {
    const val ChecksumFileName = "SHA256SUMS.txt"
    const val ManifestFileName = "manifest.json"
    const val ReleaseNotesFileName = "RELEASE_NOTES.md"

    fun sync(root: File, spec: BinaryDistributionSpec): BinarySyncReport {
        val outputRoot = safeChild(root, spec.outputDirectory)
        val synced = mutableListOf<SyncedBinaryEntry>()
        val skipped = mutableListOf<String>()

        for (product in spec.products) {
            val productRoot = safeChild(outputRoot, product.name)
            for (artifact in product.artifacts) {
                syncArtifact(root, productRoot, product.name, artifact, synced, skipped)
            }
        }
        return BinarySyncReport(spec.outputDirectory, synced, skipped)
    }

    fun stageRelease(
        root: File,
        spec: BinaryDistributionSpec,
        stageDirectory: File,
        commitSha: String,
        branch: String,
        publishedAtUtc: String,
        repositoryOverride: String? = null,
        tagOverride: String? = null,
    ): BinaryReleaseStageReport {
        val repo = repositoryOverride?.takeIf(String::isNotBlank) ?: spec.repository
        val tag = tagOverride?.takeIf(String::isNotBlank) ?: spec.tag
        val outputRoot = safeChild(root, spec.outputDirectory)
        if (stageDirectory.exists()) stageDirectory.deleteRecursively()
        stageDirectory.mkdirs()

        val payloadFiles = linkedMapOf<String, File>()
        for (product in spec.products) {
            val productRoot = safeChild(outputRoot, product.name)
            for (artifact in product.artifacts) {
                stageArtifact(productRoot, artifact, stageDirectory, payloadFiles)
            }
        }
        require(payloadFiles.isNotEmpty()) {
            "No runnable artifacts found under ${outputRoot.path}. Run syncBinaries first."
        }

        val sortedPayload = payloadFiles.entries.sortedBy { it.key }.map { it.value }
        val assets = sortedPayload.map { file ->
            BinaryReleaseAsset(
                name = file.name,
                bytes = file.length(),
                sha256 = BuildModelReader.digest(file),
                url = "https://github.com/$repo/releases/download/$tag/${file.name}",
            )
        }

        val checksumFile = stageDirectory.resolve(ChecksumFileName)
        checksumFile.writeText(assets.joinToString("\n", postfix = "\n") { "${it.sha256}  ${it.name}" })

        val manifest = BinaryReleaseManifest(repo, tag, commitSha, branch, publishedAtUtc, assets)
        val manifestFile = stageDirectory.resolve(ManifestFileName)
        manifestFile.writeText(BuildModelReader.json.encodeToString(manifest) + "\n")

        val allUploadFiles = sortedPayload + checksumFile + manifestFile
        val notesFile = stageDirectory.resolve(ReleaseNotesFileName)
        notesFile.writeText(renderReleaseNotes(manifest, allUploadFiles))

        return BinaryReleaseStageReport(
            manifest = manifest,
            stagedFiles = allUploadFiles.map { it.absolutePath },
            checksumFile = checksumFile.absolutePath,
            manifestFile = manifestFile.absolutePath,
            notesFile = notesFile.absolutePath,
        )
    }

    fun verifyAndRestore(
        stageDirectory: File,
        root: File,
        spec: BinaryDistributionSpec,
    ): BinaryRestoreReport {
        val verifiedCount = verifyChecksums(stageDirectory)
        val outputRoot = safeChild(root, spec.outputDirectory)
        val restored = mutableListOf<String>()

        for (product in spec.products) {
            val productRoot = safeChild(outputRoot, product.name)
            for (artifact in product.artifacts) {
                restoreArtifact(stageDirectory, root, productRoot, artifact, restored)
            }
        }
        return BinaryRestoreReport(spec.outputDirectory, verifiedCount, restored)
    }

    fun releaseViewCommand(repo: String, tag: String): List<String> =
        listOf("release", "view", tag, "-R", repo)

    fun publishCommands(
        repo: String,
        tag: String,
        commitSha: String,
        notesFile: File,
        assets: List<File>,
        releaseExists: Boolean,
    ): List<List<String>> {
        val shortSha = commitSha.take(9)
        val title = "Latest Product Builds ($shortSha)"
        val assetPaths = assets.map { it.absolutePath }
        return if (releaseExists) {
            listOf(
                listOf("release", "edit", tag, "-R", repo, "--title", title, "--notes-file", notesFile.absolutePath, "--target", commitSha),
                listOf("release", "upload", tag, "-R", repo, "--clobber") + assetPaths,
            )
        } else {
            listOf(
                listOf("release", "create", tag) + assetPaths +
                    listOf("-R", repo, "--title", title, "--notes-file", notesFile.absolutePath, "--target", commitSha, "--prerelease"),
            )
        }
    }

    fun downloadCommand(repo: String, tag: String, stageDirectory: File): List<String> =
        listOf("release", "download", tag, "-R", repo, "--dir", stageDirectory.absolutePath)

    fun naturalVersionCompare(left: String, right: String): Int {
        val leftParts = VersionToken.findAll(left).map { it.value }.toList()
        val rightParts = VersionToken.findAll(right).map { it.value }.toList()
        val count = minOf(leftParts.size, rightParts.size)
        for (index in 0 until count) {
            val a = leftParts[index]
            val b = rightParts[index]
            val comparison = if (a.first().isDigit() && b.first().isDigit()) {
                a.toBigInteger().compareTo(b.toBigInteger())
            } else {
                a.compareTo(b)
            }
            if (comparison != 0) return comparison
        }
        return leftParts.size.compareTo(rightParts.size)
    }

    private fun syncArtifact(
        root: File,
        productRoot: File,
        productName: String,
        artifact: BinaryArtifactSpec,
        synced: MutableList<SyncedBinaryEntry>,
        skipped: MutableList<String>,
    ) {
        when (artifact) {
            is BinaryArtifactSpec.SingleFile -> {
                val source = safeChild(root, artifact.sourcePath)
                if (!source.isFile) {
                    skipped += artifact.sourcePath
                    return
                }
                val destination = safeChild(productRoot, artifact.targetPath)
                copyRegularFile(source, destination)
                synced += SyncedBinaryEntry(productName, relativePath(root, destination), artifact.sourcePath, destination.length(), false)
            }
            is BinaryArtifactSpec.GlobFiles -> {
                val matches = artifact.sourceDirectories.flatMap { relativeDir ->
                    val dir = safeChild(root, relativeDir)
                    dir.listFiles { file -> file.isFile && file.extension == artifact.extension }
                        .orEmpty()
                        .sortedBy { it.name }
                }
                if (matches.isEmpty()) {
                    skipped += "${artifact.sourceDirectories.joinToString(", ")}/*.${artifact.extension}"
                    return
                }
                val targetDir = safeChild(productRoot, artifact.targetDirectory)
                for (source in matches) {
                    val destination = safeChild(targetDir, source.name)
                    copyRegularFile(source, destination)
                    synced += SyncedBinaryEntry(productName, relativePath(root, destination), relativePath(root, source), destination.length(), false)
                }
            }
            is BinaryArtifactSpec.LatestCandidateFile -> {
                val candidatesRoot = safeChild(root, artifact.candidatesDirectory)
                val latestDir = candidatesRoot.listFiles { file -> file.isDirectory && file.name.startsWith(artifact.directoryPrefix) }
                    .orEmpty()
                    .sortedWith { a, b -> naturalVersionCompare(a.name, b.name) }
                    .lastOrNull()
                val source = latestDir?.let { safeChild(it, artifact.sourceFileName) }
                if (source == null || !source.isFile) {
                    skipped += "${artifact.candidatesDirectory}/${artifact.directoryPrefix}*/${artifact.sourceFileName}"
                    return
                }
                val destination = safeChild(productRoot, artifact.targetPath)
                copyRegularFile(source, destination)
                synced += SyncedBinaryEntry(productName, relativePath(root, destination), relativePath(root, source), destination.length(), false)
            }
            is BinaryArtifactSpec.DirectoryBundle -> {
                val source = artifact.sourceDirectories.map { safeChild(root, it) }.firstOrNull { it.isDirectory }
                if (source == null) {
                    skipped += artifact.sourceDirectories.joinToString(" | ")
                    return
                }
                val destination = safeChild(productRoot, artifact.targetDirectory)
                mirrorDirectory(source, destination)
                synced += SyncedBinaryEntry(productName, relativePath(root, destination), relativePath(root, source), directorySize(destination), true)
            }
        }
    }

    private fun stageArtifact(
        productRoot: File,
        artifact: BinaryArtifactSpec,
        stageDirectory: File,
        payloadFiles: MutableMap<String, File>,
    ) {
        when (artifact) {
            is BinaryArtifactSpec.SingleFile -> {
                val source = safeChild(productRoot, artifact.targetPath)
                if (source.isFile) {
                    val staged = safeChild(stageDirectory, artifact.releaseAssetName)
                    copyRegularFile(source, staged)
                    payloadFiles[staged.name] = staged
                }
            }
            is BinaryArtifactSpec.LatestCandidateFile -> {
                val source = safeChild(productRoot, artifact.targetPath)
                if (source.isFile) {
                    val staged = safeChild(stageDirectory, artifact.releaseAssetName)
                    copyRegularFile(source, staged)
                    payloadFiles[staged.name] = staged
                }
            }
            is BinaryArtifactSpec.GlobFiles -> {
                val targetDir = safeChild(productRoot, artifact.targetDirectory)
                val matches = targetDir.listFiles { file -> file.isFile && file.extension == artifact.extension }
                    .orEmpty()
                    .sortedBy { it.name }
                for (source in matches) {
                    val assetName = "${artifact.releaseAssetPrefix}${source.name}"
                    val staged = safeChild(stageDirectory, assetName)
                    copyRegularFile(source, staged)
                    payloadFiles[staged.name] = staged
                }
            }
            is BinaryArtifactSpec.DirectoryBundle -> {
                val bundleDir = safeChild(productRoot, artifact.targetDirectory)
                if (bundleDir.isDirectory) {
                    val archive = safeChild(stageDirectory, artifact.releaseArchiveName)
                    writeTarGz(bundleDir, archive)
                    payloadFiles[archive.name] = archive
                }
            }
        }
    }

    private fun restoreArtifact(
        stageDirectory: File,
        root: File,
        productRoot: File,
        artifact: BinaryArtifactSpec,
        restored: MutableList<String>,
    ) {
        when (artifact) {
            is BinaryArtifactSpec.SingleFile -> {
                val staged = safeChild(stageDirectory, artifact.releaseAssetName)
                if (staged.isFile) {
                    val destination = safeChild(productRoot, artifact.targetPath)
                    copyRegularFile(staged, destination)
                    restored += relativePath(root, destination)
                }
            }
            is BinaryArtifactSpec.LatestCandidateFile -> {
                val staged = safeChild(stageDirectory, artifact.releaseAssetName)
                if (staged.isFile) {
                    val destination = safeChild(productRoot, artifact.targetPath)
                    copyRegularFile(staged, destination)
                    restored += relativePath(root, destination)
                }
            }
            is BinaryArtifactSpec.GlobFiles -> {
                val matches = stageDirectory.listFiles { file ->
                    file.isFile && file.name.startsWith(artifact.releaseAssetPrefix) && file.extension == artifact.extension
                }.orEmpty().sortedBy { it.name }
                val targetDir = safeChild(productRoot, artifact.targetDirectory)
                for (staged in matches) {
                    val targetName = staged.name.removePrefix(artifact.releaseAssetPrefix)
                    val destination = safeChild(targetDir, targetName)
                    copyRegularFile(staged, destination)
                    restored += relativePath(root, destination)
                }
            }
            is BinaryArtifactSpec.DirectoryBundle -> {
                val archive = safeChild(stageDirectory, artifact.releaseArchiveName)
                if (archive.isFile) {
                    val destination = safeChild(productRoot, artifact.targetDirectory)
                    extractTarGz(archive, destination)
                    restored += "${relativePath(root, destination)}/"
                }
            }
        }
    }

    private fun verifyChecksums(stageDirectory: File): Int {
        val checksumFile = stageDirectory.resolve(ChecksumFileName)
        if (!checksumFile.isFile) return 0
        val lines = checksumFile.readLines().map(String::trim).filter(String::isNotEmpty)
        for (line in lines) {
            val separator = line.indexOf("  ")
            require(separator > 0) { "Malformed checksum line in $ChecksumFileName: $line" }
            val expected = line.substring(0, separator)
            val fileName = line.substring(separator + 2)
            val file = safeChild(stageDirectory, fileName)
            require(file.isFile) { "Missing release asset listed in $ChecksumFileName: $fileName" }
            val actual = BuildModelReader.digest(file)
            require(actual == expected) {
                "SHA-256 mismatch for $fileName: expected $expected, got $actual"
            }
        }
        return lines.size
    }

    private fun writeTarGz(sourceDirectory: File, archiveFile: File) {
        archiveFile.parentFile?.mkdirs()
        val files = sourceDirectory.walkTopDown()
            .filter { it.isFile }
            .sortedBy { it.relativeTo(sourceDirectory).invariantSeparatorsPath }
            .toList()
        TarArchiveOutputStream(GzipCompressorOutputStream(BufferedOutputStream(archiveFile.outputStream()))).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
            for (file in files) {
                val entryName = file.relativeTo(sourceDirectory).invariantSeparatorsPath
                val entry = TarArchiveEntry(file, entryName).apply {
                    modTime = java.util.Date(0L)
                    mode = if (file.canExecute()) 0b111_101_101 else 0b110_100_100
                }
                tar.putArchiveEntry(entry)
                file.inputStream().use { input -> input.copyTo(tar) }
                tar.closeArchiveEntry()
            }
            tar.finish()
        }
    }

    private fun extractTarGz(archiveFile: File, targetDirectory: File) {
        if (targetDirectory.exists()) targetDirectory.deleteRecursively()
        targetDirectory.mkdirs()
        val canonicalRoot = targetDirectory.canonicalFile.toPath()
        TarArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(archiveFile.inputStream()))).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                val resolved = targetDirectory.resolve(entry.name).canonicalFile
                require(resolved.toPath().startsWith(canonicalRoot)) {
                    "Refusing tar entry outside target directory: ${entry.name}"
                }
                if (entry.isDirectory) {
                    resolved.mkdirs()
                } else {
                    resolved.parentFile?.mkdirs()
                    resolved.outputStream().use { output -> tar.copyTo(output) }
                    if ((entry.mode and 0b001_000_000) != 0) resolved.setExecutable(true)
                }
            }
        }
    }

    private fun mirrorDirectory(source: File, destination: File) {
        if (destination.exists()) destination.deleteRecursively()
        destination.mkdirs()
        source.walkTopDown().forEach { entry ->
            val relative = entry.relativeTo(source).invariantSeparatorsPath
            if (relative.isEmpty()) return@forEach
            val target = safeChild(destination, relative)
            if (entry.isDirectory) target.mkdirs() else copyRegularFile(entry, target)
        }
    }

    private fun copyRegularFile(source: File, destination: File) {
        destination.parentFile?.mkdirs()
        Files.copy(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
    }

    private fun directorySize(directory: File): Long =
        directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun safeChild(base: File, relativePath: String): File {
        require(!File(relativePath).isAbsolute) { "Expected relative path, got: $relativePath" }
        val canonicalBase = base.canonicalFile.toPath()
        val candidate = base.resolve(relativePath).canonicalFile
        require(candidate.toPath().startsWith(canonicalBase)) {
            "Path escapes root ${base.path}: $relativePath"
        }
        return candidate
    }

    private fun relativePath(root: File, file: File): String =
        file.canonicalFile.relativeTo(root.canonicalFile).invariantSeparatorsPath

    private fun renderReleaseNotes(manifest: BinaryReleaseManifest, files: List<File>): String = buildString {
        appendLine("# Latest Pre-Built Product Binaries")
        appendLine()
        appendLine("- **Commit:** `${manifest.commit.take(9)}` (`${manifest.branch}`)")
        appendLine("- **Published (UTC):** `${manifest.publishedAtUtc}`")
        appendLine("- **Restore locally:** `reaktor build run <workspace>::downloadBinaries` (or `./gradlew downloadBinaries`)")
        appendLine()
        appendLine("## Assets")
        appendLine()
        for (file in files) {
            appendLine("- `${file.name}` (${formatBytes(file.length())})")
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> "${"%.1f".format(bytes / (1024.0 * 1024.0))} MiB"
        bytes >= 1024L -> "${"%.1f".format(bytes / 1024.0)} KiB"
        else -> "$bytes B"
    }

    private val VersionToken = Regex("\\d+|\\D+")
}
