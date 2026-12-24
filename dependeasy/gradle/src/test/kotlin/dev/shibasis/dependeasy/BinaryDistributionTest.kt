package dev.shibasis.dependeasy

import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.Effect
import dev.shibasis.dependeasy.model.NodeId
import dev.shibasis.dependeasy.model.NodeKind
import dev.shibasis.dependeasy.model.workspace.BinaryReleaseManifest
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BinaryDistributionTest {
    @TempDir lateinit var directory: File

    @Test fun `workspace binaries declaration syncs stages dry-run and exports build model nodes`() {
        directory.resolve("settings.gradle.kts").writeText("""
            rootProject.name = "binaryFixture"
        """.trimIndent())
        directory.resolve("productA/build/dmg/Sample-1.0.0.dmg").apply { parentFile.mkdirs(); writeText("dmg-content") }
        directory.resolve("productA/build/web/index.html").apply { parentFile.mkdirs(); writeText("<h1>hello</h1>") }
        directory.resolve("productA/build/candidates/android-12/release.apk").apply { parentFile.mkdirs(); writeText("apk-12") }
        directory.resolve("build.gradle.kts").writeText("""
            plugins { id("dev.shibasis.dependeasy.workspace") }
            workspace {
                binaries {
                    repository = "example/binaries-fixture"
                    tag = "latest-builds"
                    directory = "binaries"
                    product("sample") {
                        glob("macos-arm64", "productA/build/dmg", extension = "dmg")
                        latestCandidate("android/sample-release.apk", "productA/build/candidates", prefix = "android-", fileName = "release.apk")
                        web("web", "productA/build/web")
                    }
                }
            }
        """.trimIndent())

        val result = gradleRunner().withProjectDir(directory).withPluginClasspath()
            .withArguments("syncBinaries", "publishBinaries", "--stage-only", "exportBuildModel", "--configuration-cache", "--stacktrace")
            .build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":syncBinaries")?.outcome)
        assertEquals(TaskOutcome.SUCCESS, result.task(":publishBinaries")?.outcome)
        assertEquals("dmg-content", directory.resolve("binaries/sample/macos-arm64/Sample-1.0.0.dmg").readText())
        assertEquals("apk-12", directory.resolve("binaries/sample/android/sample-release.apk").readText())
        assertEquals("<h1>hello</h1>", directory.resolve("binaries/sample/web/index.html").readText())

        val manifestFile = directory.resolve("build/dependeasy/binaries/release-manifest.json")
        assertTrue(manifestFile.isFile)
        val manifest = BuildModelReader.json.decodeFromString<BinaryReleaseManifest>(manifestFile.readText())
        assertEquals("example/binaries-fixture", manifest.repo)
        assertEquals("latest-builds", manifest.tag)
        assertEquals(
            listOf("sample-Sample-1.0.0.dmg", "sample-release.apk", "sample-web.tar.gz"),
            manifest.assets.map { it.name },
        )

        val model = BuildModelReader.read(directory)
        val syncNode = model.nodes.single { it.id == NodeId("binaryFixture", ":", "syncBinaries") }
        val publishNode = model.nodes.single { it.id == NodeId("binaryFixture", ":", "publishBinaries") }
        val downloadNode = model.nodes.single { it.id == NodeId("binaryFixture", ":", "downloadBinaries") }
        assertEquals(Effect.Build, syncNode.effect)
        assertEquals(Effect.Deploy, publishNode.effect)
        assertEquals(NodeKind.Deploy, publishNode.kind)
        assertEquals(Effect.Build, downloadNode.effect)
        assertTrue(publishNode.options.any { it.name == "stage-only" })
        assertTrue(publishNode.options.any { it.name == "deploy-action" })
        assertTrue(downloadNode.options.any { it.name == "tag" })
    }
}
