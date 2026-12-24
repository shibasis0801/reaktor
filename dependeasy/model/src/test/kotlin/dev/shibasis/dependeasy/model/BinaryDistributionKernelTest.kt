package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.workspace.BinaryArtifactSpec
import dev.shibasis.dependeasy.model.workspace.BinaryDistributionKernel
import dev.shibasis.dependeasy.model.workspace.BinaryDistributionSpec
import dev.shibasis.dependeasy.model.workspace.ProductBinariesSpec
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BinaryDistributionKernelTest {
    @TempDir lateinit var root: File

    @Test fun `sync stage verify and restore round-trips all artifact kinds`() {
        root.resolve("desktop/dmg/App-1.0.0.dmg").apply { parentFile.mkdirs(); writeText("dmg-bytes") }
        root.resolve("android/app-debug.apk").apply { parentFile.mkdirs(); writeText("apk-bytes") }
        root.resolve("candidates/android-9/release.apk").apply { parentFile.mkdirs(); writeText("old-9") }
        root.resolve("candidates/android-10/release.apk").apply { parentFile.mkdirs(); writeText("new-10") }
        root.resolve("web/dist/index.html").apply { parentFile.mkdirs(); writeText("<html>ok</html>") }
        root.resolve("web/dist/assets/app.js").apply { parentFile.mkdirs(); writeText("console.log(1)") }
        root.resolve("binaries/alpha/web/stale.txt").apply { parentFile.mkdirs(); writeText("stale") }

        val spec = BinaryDistributionSpec(
            repository = "example/workspace",
            tag = "latest-builds",
            outputDirectory = "binaries",
            products = listOf(
                ProductBinariesSpec(
                    name = "alpha",
                    artifacts = listOf(
                        BinaryArtifactSpec.GlobFiles("macos-arm64", listOf("desktop/dmg"), "dmg", "alpha-"),
                        BinaryArtifactSpec.SingleFile("android/alpha-debug.apk", "android/app-debug.apk", "alpha-debug.apk"),
                        BinaryArtifactSpec.LatestCandidateFile("android/alpha-release.apk", "candidates", "android-", "release.apk", "alpha-release.apk"),
                        BinaryArtifactSpec.DirectoryBundle("web", listOf("web/dist"), "alpha-web.tar.gz"),
                    ),
                ),
            ),
        )

        val syncReport = BinaryDistributionKernel.sync(root, spec)
        assertEquals(4, syncReport.synced.size)
        assertTrue(syncReport.skippedSources.isEmpty())
        assertEquals("new-10", root.resolve("binaries/alpha/android/alpha-release.apk").readText())
        assertFalse(root.resolve("binaries/alpha/web/stale.txt").exists())

        val stage = root.resolve("stage")
        val stageReport = BinaryDistributionKernel.stageRelease(
            root = root,
            spec = spec,
            stageDirectory = stage,
            commitSha = "abcdef1234567890",
            branch = "main",
            publishedAtUtc = "2026-12-10T17:00:00Z",
        )
        assertEquals(
            listOf("alpha-App-1.0.0.dmg", "alpha-debug.apk", "alpha-release.apk", "alpha-web.tar.gz"),
            stageReport.manifest.assets.map { it.name },
        )
        assertTrue(File(stageReport.checksumFile).isFile)
        assertTrue(File(stageReport.manifestFile).isFile)
        assertTrue(File(stageReport.notesFile).readText().contains("abcdef123"))

        val restoreRoot = root.resolve("restored").apply { mkdirs() }
        val restoreReport = BinaryDistributionKernel.verifyAndRestore(stage, restoreRoot, spec)
        assertEquals(4, restoreReport.verifiedChecksums)
        assertEquals("dmg-bytes", restoreRoot.resolve("binaries/alpha/macos-arm64/App-1.0.0.dmg").readText())
        assertEquals("apk-bytes", restoreRoot.resolve("binaries/alpha/android/alpha-debug.apk").readText())
        assertEquals("new-10", restoreRoot.resolve("binaries/alpha/android/alpha-release.apk").readText())
        assertEquals("<html>ok</html>", restoreRoot.resolve("binaries/alpha/web/index.html").readText())
        assertEquals("console.log(1)", restoreRoot.resolve("binaries/alpha/web/assets/app.js").readText())
    }

    @Test fun `verifyAndRestore fails closed on checksum mismatch and tar path traversal`() {
        val stage = root.resolve("corrupt-stage").apply { mkdirs() }
        val asset = stage.resolve("sample.apk").apply { writeText("good") }
        stage.resolve(BinaryDistributionKernel.ChecksumFileName)
            .writeText("${BuildModelReader.digest(asset)}  sample.apk\n")
        asset.writeText("tampered")

        val spec = BinaryDistributionSpec(
            repository = "example/workspace",
            products = listOf(
                ProductBinariesSpec("alpha", listOf(BinaryArtifactSpec.SingleFile("android/sample.apk", "src.apk", "sample.apk"))),
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            BinaryDistributionKernel.verifyAndRestore(stage, root.resolve("out"), spec)
        }

        val traversalStage = root.resolve("traversal-stage").apply { mkdirs() }
        val evilArchive = traversalStage.resolve("alpha-web.tar.gz")
        TarArchiveOutputStream(GzipCompressorOutputStream(evilArchive.outputStream())).use { tar ->
            val payload = "evil".toByteArray()
            val entry = TarArchiveEntry("../escape.txt").apply { size = payload.size.toLong() }
            tar.putArchiveEntry(entry)
            tar.write(payload)
            tar.closeArchiveEntry()
        }
        val webSpec = BinaryDistributionSpec(
            repository = "example/workspace",
            products = listOf(
                ProductBinariesSpec("alpha", listOf(BinaryArtifactSpec.DirectoryBundle("web", listOf("dist"), "alpha-web.tar.gz"))),
            ),
        )
        assertFailsWith<IllegalArgumentException> {
            BinaryDistributionKernel.verifyAndRestore(traversalStage, root.resolve("out2"), webSpec)
        }
    }

    @Test fun `publishCommands emits create for new tag and edit plus clobber upload for existing tag`() {
        val notes = root.resolve("notes.md")
        val asset = root.resolve("app.dmg")
        val created = BinaryDistributionKernel.publishCommands("example/repo", "latest-builds", "1234567890abcdef", notes, listOf(asset), releaseExists = false)
        assertEquals(1, created.size)
        assertEquals("create", created.single()[1])
        assertTrue("--prerelease" in created.single())

        val updated = BinaryDistributionKernel.publishCommands("example/repo", "latest-builds", "1234567890abcdef", notes, listOf(asset), releaseExists = true)
        assertEquals(2, updated.size)
        assertEquals("edit", updated[0][1])
        assertEquals("upload", updated[1][1])
        assertTrue("--clobber" in updated[1])
    }
}
