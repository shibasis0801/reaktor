package dev.shibasis.reaktor.conductor.workspace

import dev.shibasis.reaktor.conductor.workspace.service.KernelRuntimePruneResult
import dev.shibasis.reaktor.conductor.workspace.service.pruneServiceImages
import dev.shibasis.reaktor.conductor.workspace.service.snapshotServiceCommand
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentServiceRuntimeTest {
    private val scratch = Files.createTempDirectory("service-image").toFile()
    private val home = File(scratch, "kernel").toPath()

    @AfterTest fun clean() { scratch.deleteTreeSafely(within = scratch.parentFile) }

    private fun bundle(): File = File(scratch, "Applications/Hangar.app").apply {
        File(this, "Contents/runtime/Contents/Home/bin").mkdirs()
        File(this, "Contents/runtime/Contents/Home/bin/java").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
        File(this, "Contents/app").mkdirs()
        File(this, "Contents/app/libskiko.dylib").writeText("native")
        File(this, "Contents/app/kernel.jar").writeText("classes")
    }

    @Test fun aServiceStartedFromAnAppBundleRunsFromItsOwnCopyThatOutlivesTheBundle() {
        val app = bundle()
        val command = listOf("${app.path}/Contents/runtime/Contents/Home/bin/java", "-Djava.library.path=${app.path}/Contents/app",
            "-cp", "${app.path}/Contents/app/kernel.jar", "Main")

        val saved = snapshotServiceCommand(command, home)

        val copies = home.resolve("runtime/bundles").toFile().canonicalFile
        val java = File(saved[0])
        assertTrue(java.canonicalPath.startsWith(copies.path) && java.path.endsWith("Hangar.app/Contents/runtime/Contents/Home/bin/java"), saved[0])
        val copy = java.parentFile.parentFile.parentFile.parentFile.parentFile.parentFile
        assertEquals("-Djava.library.path=${copy.path}/Contents/app", saved[1])
        assertTrue(File(saved[3]).name.matches(Regex("[a-f0-9]{64}\\.jar")), saved[3])
        assertEquals(saved, snapshotServiceCommand(command, home))

        app.deleteTreeSafely(within = scratch)
        assertTrue(java.canExecute())
        assertEquals("native", File(copy, "Contents/app/libskiko.dylib").readText())
    }

    @Test fun unchangedJarsHitContentAddressedCacheWithoutRewriting() {
        val jar = File(scratch, "dep-unchanged.jar").apply { writeText("jar-bytes-v1") }
        val command = listOf("/usr/bin/java", "-cp", jar.path, "Main")
        val first = snapshotServiceCommand(command, home)
        val cached = File(first[2]).toPath()
        val past = FileTime.fromMillis(System.currentTimeMillis() - 60_000L)
        Files.setLastModifiedTime(cached, past)
        val second = snapshotServiceCommand(command, home)
        assertEquals(first, second)
        assertEquals(past, Files.getLastModifiedTime(cached))
    }

    @Test fun aCommandWithoutABundleKeepsItsPaths() {
        val java = File(scratch, "jdk/bin/java").apply { parentFile.mkdirs(); writeText("#!/bin/sh\n"); setExecutable(true) }
        assertEquals(listOf(java.path, "-Xmx1g", "Main"), snapshotServiceCommand(listOf(java.path, "-Xmx1g", "Main"), home))
    }

    @Test fun anExpiredCopyThatNothingNamesIsPruned() {
        val app = bundle()
        val saved = snapshotServiceCommand(listOf("${app.path}/Contents/runtime/Contents/Home/bin/java", "Main"), home)
        val copies = home.resolve("runtime/bundles")
        val copy = copies.resolve(copies.toFile().canonicalFile.toPath().relativize(File(saved[0]).canonicalFile.toPath()).getName(0))
        val old = FileTime.fromMillis(System.currentTimeMillis() - 30 * 86_400_000L)
        Files.walk(home.resolve("runtime")).use { paths -> paths.forEach { Files.setLastModifiedTime(it, old) } }

        assertTrue(pruneServiceImages(home, 7) > 0)
        assertFalse(Files.exists(copy))
    }

    @Test fun kernelPruningKeepsRunningInstalledRecentAndNewestImages() {
        val image = Files.createDirectories(home.resolve("runtime"))
        val bundles = Files.createDirectories(image.resolve("bundles"))
        val manifests = Files.createDirectories(image.resolve("manifests"))
        val old = System.currentTimeMillis() - 30 * 86_400_000L
        fun file(path: java.nio.file.Path, data: String, age: Long = old) = path.also {
            Files.writeString(it, data)
            Files.setLastModifiedTime(it, FileTime.fromMillis(age))
        }
        fun jar(id: Char) = file(image.resolve(id.toString().repeat(64) + ".jar"), "jar")
        fun bundle(id: Char) = Files.createDirectory(bundles.resolve(id.toString().repeat(64))).apply {
            file(resolve("binary"), "copy")
            Files.setLastModifiedTime(this, FileTime.fromMillis(old))
        }
        val running = jar('a')
        val installed = bundle('b')
        val newest = jar('c')
        val recent = bundle('d')
        val stale = jar('e')
        val expiredBundle = bundle('f')
        val untouched = file(image.resolve("other.jar"), "unknown")
        val symlink = Files.createSymbolicLink(image.resolve("0".repeat(64) + ".jar"), untouched)
        val supervisor = file(scratch.toPath().resolve("installed.plist"), installed.toString())
        file(manifests.resolve("recent.json"), recent.toString(), System.currentTimeMillis())
        file(manifests.resolve("newest-old.json"), newest.toString(), old + 86_400_000L)
        file(manifests.resolve("expired.json"), "$stale $expiredBundle")
        val protected = listOf(running, installed, newest, recent, untouched, symlink)
        val references = { setOf(running.fileName.toString().removeSuffix(".jar")) }

        val preview = pruneServiceImages(home, 7, 2, false, listOf(supervisor), references)
        assertEquals(KernelRuntimePruneResult(false, 1, 1, 7, 2), preview)
        assertEquals(KernelRuntimePruneResult(false, 2, 1, 10, 1),
            pruneServiceImages(home, 7, 0, false, listOf(supervisor), references))
        assertTrue(Files.exists(stale) && Files.exists(expiredBundle))
        assertFalse(Files.exists(home.resolve("runtime-image.lock")))

        assertEquals(preview.copy(applied = true), pruneServiceImages(home, 7, 2, true, listOf(supervisor), references))
        assertTrue(protected.all(Files::exists))
        assertFalse(Files.exists(stale) || Files.exists(expiredBundle))
        assertFalse(Files.exists(manifests.resolve("expired.json")), "Orphaned expired manifest should be deleted")
        assertTrue(Files.exists(manifests.resolve("recent.json")))
        assertTrue(Files.exists(manifests.resolve("newest-old.json")))
    }

    @Test fun postUpgradeRetentionPrunesOrphanedManifestsAndKeepsCurrentPlusRollback() {
        val image = Files.createDirectories(home.resolve("runtime"))
        val manifests = Files.createDirectories(image.resolve("manifests"))
        val now = System.currentTimeMillis()
        val jars = (1..4).map { index ->
            val hash = index.toString().repeat(64)
            val jar = image.resolve("$hash.jar")
            Files.writeString(jar, "jar-$index")
            Files.setLastModifiedTime(jar, FileTime.fromMillis(now - (5 - index) * 1_000L))
            val manifest = manifests.resolve("manifest-$index.json")
            Files.writeString(manifest, jar.toString())
            Files.setLastModifiedTime(manifest, FileTime.fromMillis(now - (5 - index) * 1_000L))
            jar to manifest
        }

        val result = pruneServiceImages(
            directory = home,
            keepDays = 0,
            keepImages = 2,
            apply = true,
            supervisors = emptyList(),
            runningReferences = { emptySet() },
        )
        assertEquals(KernelRuntimePruneResult(applied = true, jars = 2, bundles = 0, bytes = 10, keptManifests = 2), result)
        assertFalse(Files.exists(jars[0].first) || Files.exists(jars[0].second))
        assertFalse(Files.exists(jars[1].first) || Files.exists(jars[1].second))
        assertTrue(Files.exists(jars[2].first) && Files.exists(jars[2].second))
        assertTrue(Files.exists(jars[3].first) && Files.exists(jars[3].second))
    }

    @Test fun unavailableProcessInventoryStopsPruningBeforeAnyDeletion() {
        val image = Files.createDirectories(home.resolve("runtime"))
        val jar = Files.writeString(image.resolve("a".repeat(64) + ".jar"), "jar")
        Files.setLastModifiedTime(jar, FileTime.fromMillis(1))
        assertFailsWith<IllegalStateException> { pruneServiceImages(home, 7, 0, true, emptyList()) { error("unavailable") } }
        assertTrue(Files.exists(jar))
    }
}
