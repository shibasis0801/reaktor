package dev.shibasis.reaktor.media

import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TemporaryMediaTest {
    @Test
    fun normalizesSafeVideoExtensions() {
        assertEquals("mov", "MOV".temporaryVideoExtension())
        assertEquals("3gp", "3Gp".temporaryVideoExtension())
        assertEquals("a12345678901", "A12345678901".temporaryVideoExtension())
    }

    @Test
    fun usesMp4ForMissingOrInvalidVideoExtensions() {
        for (extension in listOf(null, "", "a123456789012", "../mov", "mp4;v", "móv")) {
            assertEquals("mp4", extension.temporaryVideoExtension())
        }
    }

    @Test
    fun removesTheFileAfterUse() = runTest {
        val directory = Files.createTempDirectory("temporary-media-test")
        try {
            val path = withTemporaryMediaFile(directory.toString(), "pdf") { name ->
                Files.write(Path.of(name), byteArrayOf(1, 2, 3)).also { assertTrue(Files.exists(it)) }
            }
            assertFalse(Files.exists(path))
        } finally {
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test
    fun removesTheFileWhenTheOwnerIsCancelled() = runTest {
        val directory = Files.createTempDirectory("temporary-media-test")
        try {
            val created = CompletableDeferred<Path>()
            val owner = launch {
                withTemporaryMediaFile(directory.toString(), "mp4") { name ->
                    created.complete(Files.write(Path.of(name), byteArrayOf(1, 2, 3)))
                    awaitCancellation()
                }
            }
            val path = created.await()
            assertTrue(Files.exists(path))
            owner.cancelAndJoin()
            assertFalse(Files.exists(path))
        } finally {
            directory.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test
    fun sweepRemovesOnlyRegularFilesInsidePrivateTemporaryMediaDirectory() = runTest {
        val cache = Files.createTempDirectory("temporary-media-sweep-test")
        try {
            val sibling = Files.write(cache.resolve("sibling.dat"), byteArrayOf(7))
            val privateDir = Files.createDirectories(cache.resolve(TemporaryMediaSubdirectory))
            val staleOne = Files.write(privateDir.resolve("stale-1.mp4"), byteArrayOf(1, 2))
            val staleTwo = Files.write(privateDir.resolve("stale-2.jpg"), byteArrayOf(3, 4))
            val nestedDir = Files.createDirectories(privateDir.resolve("nested"))
            val nestedFile = Files.write(nestedDir.resolve("keep.txt"), byteArrayOf(5))

            val removed = sweepTemporaryMediaDirectory(cache.toString())

            assertEquals(2, removed)
            assertFalse(Files.exists(staleOne))
            assertFalse(Files.exists(staleTwo))
            assertTrue(Files.exists(sibling))
            assertTrue(Files.exists(nestedDir))
            assertTrue(Files.exists(nestedFile))
        } finally {
            cache.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }

    @Test
    fun sweepReturnsZeroWhenDirectoryMissingOrBlank() = runTest {
        val cache = Files.createTempDirectory("temporary-media-empty-test")
        try {
            assertEquals(0, sweepTemporaryMediaDirectory(""))
            assertEquals(0, sweepTemporaryMediaDirectory("   "))
            assertEquals(0, sweepTemporaryMediaDirectory(cache.toString()))
        } finally {
            cache.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
