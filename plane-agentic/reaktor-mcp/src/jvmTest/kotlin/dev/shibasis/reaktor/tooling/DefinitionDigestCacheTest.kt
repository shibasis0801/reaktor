package dev.shibasis.reaktor.tooling

import dev.shibasis.reaktor.tooling.io.deleteTreeSafely

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * The cache behind task sealing, tested for the only thing that matters about a cache: that it
 * cannot answer with a digest for content that is no longer there.
 *
 * Each case below is a way a definition can change. A seal that kept its old digest through any of
 * them would let a reviewed plan execute a definition nobody reviewed, which is the property the
 * seal exists to hold — so these are correctness tests, not performance tests. The one performance
 * assertion is at the end, and it only checks that repeated work is actually avoided.
 */
class DefinitionDigestCacheTest {

    private lateinit var root: File

    @BeforeTest fun setUp() {
        DefinitionDigestCache.invalidate()
        root = Files.createTempDirectory("definition-digest-").toFile()
    }

    @AfterTest fun tearDown() {
        root.deleteTreeSafely(within = java.io.File(System.getProperty("java.io.tmpdir")))
        DefinitionDigestCache.invalidate()
    }

    @Test fun unchangedContentKeepsItsDigest() {
        val file = write("build.sh", "echo one")
        val first = DefinitionDigestCache.digestOf(file)
        assertEquals(first, DefinitionDigestCache.digestOf(file))
        assertTrue(DefinitionDigestCache.statistics().hits >= 1, "The second read must come from the cache")
    }

    @Test fun editedContentIsRehashed() {
        val file = write("build.sh", "echo one")
        val before = DefinitionDigestCache.digestOf(file)
        write("build.sh", "echo two")
        assertNotEquals(before, DefinitionDigestCache.digestOf(file))
    }

    /** The case a size-only check would miss: same length, different bytes. */
    @Test fun anEditThatKeepsTheLengthIsStillRehashed() {
        val file = write("build.sh", "echo one")
        val before = DefinitionDigestCache.digestOf(file)
        write("build.sh", "echo ONE")
        assertEquals(8, file.length())
        assertNotEquals(before, DefinitionDigestCache.digestOf(file))
    }

    /** The case a timestamp-only check would miss: same mtime, different length. */
    @Test fun anEditThatKeepsTheTimestampIsStillRehashed() {
        val file = write("build.sh", "echo one")
        val stamp = Files.getLastModifiedTime(file.toPath())
        val before = DefinitionDigestCache.digestOf(file)
        write("build.sh", "echo one and then some more")
        Files.setLastModifiedTime(file.toPath(), stamp)
        assertEquals(stamp, Files.getLastModifiedTime(file.toPath()))
        assertNotEquals(before, DefinitionDigestCache.digestOf(file))
    }

    @Test fun sealedDirectoriesNoticeAnAddedFile() {
        val directory = File(root, "scripts").apply { mkdirs() }
        write("scripts/one.sh", "echo one")
        val before = seal(directory)
        write("scripts/two.sh", "echo two")
        assertNotEquals(before, seal(directory), "A new file in a sealed directory changes the definition")
    }

    @Test fun sealedDirectoriesNoticeARemovedFile() {
        val directory = File(root, "scripts").apply { mkdirs() }
        write("scripts/one.sh", "echo one")
        write("scripts/two.sh", "echo two")
        val before = seal(directory)
        File(directory, "two.sh").delete()
        assertNotEquals(before, seal(directory))
    }

    /**
     * The case that proves the two layers compose. Editing a file in place leaves every directory's
     * modification time alone, so the listing cache legitimately hits — and the digest still has to
     * move, because file content is the other layer's job.
     */
    @Test fun sealedDirectoriesNoticeAFileEditedInPlace() {
        val directory = File(root, "scripts").apply { mkdirs() }
        write("scripts/one.sh", "echo one")
        val before = seal(directory)
        write("scripts/one.sh", "echo something else entirely")
        assertNotEquals(before, seal(directory))
    }

    @Test fun sealedDirectoriesNoticeAFileAddedDeepInTheTree() {
        val directory = File(root, "scripts").apply { mkdirs() }
        File(directory, "nested/deeper").mkdirs()
        write("scripts/nested/deeper/one.sh", "echo one")
        val before = seal(directory)
        write("scripts/nested/deeper/two.sh", "echo two")
        assertNotEquals(before, seal(directory), "The tree signature must cover every directory, not just the root")
    }

    @Test fun sealedDirectoriesNoticeARenameThatKeepsEveryByte() {
        val directory = File(root, "scripts").apply { mkdirs() }
        write("scripts/one.sh", "echo one")
        val before = seal(directory)
        File(directory, "one.sh").renameTo(File(directory, "renamed.sh"))
        assertNotEquals(before, seal(directory), "A definition names its files; renaming one is a change")
    }

    @Test fun sharedFilesAreReadOncePerChangeRatherThanOncePerTask() {
        val shared = write("package.json", """{"scripts":{"a":"echo a"}}""")
        DefinitionDigestCache.invalidate()
        repeat(50) { ProcessDefinitionSeal.capture(files = listOf(shared)) }
        val statistics = DefinitionDigestCache.statistics()
        assertEquals(1, statistics.misses, "Fifty seals over one unchanged file must read it once")
        assertEquals(49, statistics.hits)
    }

    @Test fun aSameLengthEditWithItsTimestampRestoredIsRehashed() {
        val file = write("build.sh", "echo one")
        val stamp = Files.getLastModifiedTime(file.toPath())
        val before = DefinitionDigestCache.digestOf(file)
        write("build.sh", "echo two")
        Files.setLastModifiedTime(file.toPath(), stamp)
        assertNotEquals(before, DefinitionDigestCache.digestOf(file))
    }

    @Test fun implicitDirectoriesOmitBinariesAndGitIgnoredFolders() {
        assertTrue(ProcessQuery.read(listOf("git", "init", "--quiet"), root).succeeded)
        write(".gitignore", "ignored/\n")
        write("source.sh", "echo one")
        write("ignored/source.sh", "echo ignored")
        write("artifact.jar", "binary fixture")
        val before = seal(root)
        write("ignored/source.sh", "echo changed ignored")
        write("artifact.jar", "changed binary fixture")
        assertEquals(before, seal(root))
        val explicit = ProcessDefinitionSeal.capture(files = listOf(File(root, "artifact.jar")))
        write("artifact.jar", "explicit binary changed")
        assertNotEquals(explicit.digest, explicit.currentDigest())
        write("source.sh", "echo changed source")
        assertNotEquals(before, seal(root))
    }

    @Test fun oneSealQueriesGitOncePerDirectoryAcrossFileSelectors() {
        git("init", "--quiet")
        write("sources/build.sh", "echo reviewed")
        git("add", "sources/build.sh")
        gitMonitor("echo called >> .git/monitor-calls")
        val directory = File(root, "sources")
        val seal = ProcessDefinitionSeal.capture(directories = listOf(
            ProcessDefinitionDirectory(directory, setOf(".sh")),
            ProcessDefinitionDirectory(directory, setOf(".kts")),
        ))
        val calls = File(root, ".git/monitor-calls")
        assertEquals(1, calls.readLines().size)
        assertEquals(seal.digest, seal.currentDigest())
        assertEquals(2, calls.readLines().size, "A separate verification must query Git again")
    }

    @Test fun aReusedListingRechecksGitRulesAndTrackedEntries() {
        git("init", "--quiet")
        val rules = write("sources/.gitignore", "draft/\n")
        write("sources/reviewed.sh", "echo reviewed")
        git("add", "sources/reviewed.sh")
        write("sources/draft/definition.sh", "echo draft")
        val scopes = listOf(ProcessDefinitionDirectory(File(root, "sources"), setOf(".sh")))
        val seal = ProcessDefinitionSeal.capture(directories = scopes)
        assertEquals(seal.digest, seal.currentDigest())

        val mtime = Files.getLastModifiedTime(rules.toPath())
        rules.writeText("other/\n")
        Files.setLastModifiedTime(rules.toPath(), mtime)
        assertNotEquals(seal.digest, seal.currentDigest())
        rules.writeText("draft/\n")
        assertEquals(seal.digest, seal.currentDigest())

        git("add", "--force", "sources/draft/definition.sh")
        assertNotEquals(seal.digest, seal.currentDigest(), "Git tracks the definition even though it matches an ignore rule")
    }

    @Test fun anIgnoredDirectoryQueryCanFinishAfterTheOldDeadline() {
        git("init", "--quiet")
        write(".gitignore", "ignored/\n")
        write("tracked.sh", "echo reviewed")
        write("ignored/draft.sh", "echo draft")
        git("add", "tracked.sh")
        gitMonitor("sleep 11")
        val started = TimeSource.Monotonic.markNow()
        val files = DefinitionDigestCache.listing(root, setOf(".sh"), setOf(".git"))
        assertTrue(started.elapsedNow().inWholeSeconds >= 11)
        assertEquals(listOf("tracked.sh"), files.map(File::getName))
    }

    private fun gitMonitor(body: String) {
        val hook = write(".git/check-monitor.sh", "#!/bin/sh\n$body\nprintf 'sample\\000'\n")
        assertTrue(hook.setExecutable(true))
        git("config", "core.fsmonitorHookVersion", "2")
        git("config", "core.fsmonitor", hook.absolutePath)
    }

    private fun git(vararg args: String) {
        assertTrue(ProcessQuery.read(listOf("git", *args), root, timeoutMillis = 10_000).succeeded)
    }

    private fun seal(directory: File): String = ProcessDefinitionSeal
        .capture(directories = listOf(ProcessDefinitionDirectory(directory)))
        .digest

    private fun write(path: String, content: String): File =
        File(root, path).apply { parentFile.mkdirs(); writeText(content) }
}
