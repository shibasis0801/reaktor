package dev.shibasis.reaktor.io.files

import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DurableFilesTest {
    @Test
    fun replaceCreatesTheParentWritesTheBytesAndLeavesNoTempFile() {
        val root = Files.createTempDirectory("reaktor-durable")
        try {
            val target = root.resolve("nested/deeper/state.json")
            DurableFiles.replace(target, """{"v":1}""", Sync.FileAndDirectory, ownerOnly = true)
            assertEquals("""{"v":1}""", Files.readString(target))

            DurableFiles.replace(target, """{"v":2}""".encodeToByteArray(), Sync.FileAndDirectory)
            assertEquals("""{"v":2}""", Files.readString(target))

            assertEquals(listOf(target), Files.list(target.parent).use { it.toList() })
        } finally {
            root.toFile().deleteTreeSafely(within = root.parent.toFile())
        }
    }

    @Test
    fun everySyncLevelStillReplacesTheContents() {
        val root = Files.createTempDirectory("reaktor-durable-sync")
        try {
            Sync.entries.forEachIndexed { index, level ->
                val target = root.resolve("${level.name}.bin")
                DurableFiles.replace(target, byteArrayOf(index.toByte()), level)
                assertEquals(listOf(index.toByte()), Files.readAllBytes(target).toList(), "level $level")
            }
        } finally {
            root.toFile().deleteTreeSafely(within = root.parent.toFile())
        }
    }

    @Test
    fun ownerOnlyKeepsThePermissionsOffTheGroupAndTheWorld() {
        val root = Files.createTempDirectory("reaktor-durable-perms")
        try {
            val target = root.resolve("secret.token")
            DurableFiles.replace(target, "token", Sync.File, ownerOnly = true)
            val permissions = Files.getPosixFilePermissions(target).map { it.name }
            assertTrue(permissions.none { it.startsWith("GROUP") || it.startsWith("OTHERS") }, "$permissions")
        } finally {
            root.toFile().deleteTreeSafely(within = root.parent.toFile())
        }
    }

    @Test
    fun replaceRefusesAPathWithNoParent() {
        val rootOfFilesystem = Files.createTempDirectory("reaktor-durable-root").root
        assertFailsWith<IllegalArgumentException> {
            DurableFiles.replace(rootOfFilesystem, "nope")
        }
    }

    @Test
    fun replaceStreamAndReplaceInsideEnforceConfinementAndCleanupOnFailure() {
        val root = Files.createTempDirectory("reaktor-durable-stream")
        try {
            val target = DurableFiles.replaceStreamInside(root, "nested/state.json", ownerOnly = true) { out ->
                out.write("""{"v":1}""".encodeToByteArray())
            }
            assertEquals("""{"v":1}""", Files.readString(target))

            assertFailsWith<IllegalStateException> {
                DurableFiles.replaceStream(target) { out ->
                    out.write("partial".encodeToByteArray())
                    error("simulated write failure")
                }
            }
            assertEquals("""{"v":1}""", Files.readString(target))
            assertEquals(listOf(target), Files.list(target.parent).use { it.toList() })

            assertFailsWith<PathEscape> {
                DurableFiles.replaceInside(root, "../escape.json", "bad")
            }
        } finally {
            root.toFile().deleteTreeSafely(within = root.parent.toFile())
        }
    }
}
